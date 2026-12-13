#include <Arduino.h>
#include <NimBLEDevice.h>
#include <algorithm>
#include <cctype>
#include <cerrno>
#include <cmath>
#include <cstdlib>
#include <cstring>

#include "ble_config.h"
#include "ble_nav_service.h"
#include "cluster_display.h"
#include "hardware_inputs.h"
#include "nav_protocol.h"
#include "telemetry_protocol.h"

namespace {

constexpr size_t kSerialCmdBufSize = 64;
constexpr float kTankCapacityL      = 20.0f;
constexpr float kBatteryDisplayMaxV = 12.6f;

constexpr uint8_t kLowWarnEnterPct  = 10U;
constexpr uint8_t kLowWarnExitPct   = 13U;

// LDR hysteresis thresholds calibrated to your sensor (dark: 30..575, bright: ~5441)
constexpr uint16_t kLdrEnterDarkRaw  = 1800U;
constexpr uint16_t kLdrExitDarkRaw   = 2800U;

// Drivetrain constants
constexpr uint16_t kIdleRpm          = 1300U;
constexpr uint16_t kMaxRpm           = 9500U;
constexpr uint16_t kOverspeedKmh     = 120U;

struct ClusterRuntimeState {
    uint8_t throttle_pct{0};     // 0..100% from A0 or serial override
    uint16_t speed_kmh{0};
    uint16_t rpm{kIdleRpm};
    int8_t gear{0};              // 0 = N, 1..6 (ECO caps at 5)
    uint8_t drive_mode{1};       // 0 = ECO, 1 = NORM, 2 = SPRT
    int8_t turn_dir{0};          // -1 = Left, 0 = Off, 1 = Right, 2 = Hazard

    bool abs_active{false};
    bool highbeam_active{false};
    bool call_ringing{false};
    uint16_t call_count{0};
    uint16_t message_count{0};

    bool theme_auto_mode{true};
    bool dark_mode{true};

    float fuel_liters{14.4f};
    float battery_v_12_6{10.7f};
    float fuel_economy_kmpl{0.0f};
    uint16_t est_range_km{0};
    bool low_fuel_latched{false};
    bool low_batt_latched{false};
};

ClusterRuntimeState g_cluster{};
nav_proto::NavState g_latestNav{};
hw_inputs::SensorSnapshot g_hw{};

uint32_t g_lastHeartbeatMs = 0;
char g_cmdBuf[kSerialCmdBufSize]{};
size_t g_cmdLen = 0;
bool g_cmdOverflow = false;
bool g_bleReady = false;
char g_bleMacStr[24]{};

// Track last ADC values so serial overrides still work until a pot is moved
uint8_t g_lastAdcThrottle = 0xFF;
uint8_t g_lastAdcFuel     = 0xFF;
uint8_t g_lastAdcBatt     = 0xFF;

int8_t maxGearForMode(uint8_t mode) {
    // ECO locks out Gear 6 (max Gear 5); NORM & SPRT unlock Gear 6
    return (mode == 0U) ? 5 : 6;
}

float maxSpeedForGearAndMode(int8_t gear, uint8_t mode) {
    if (gear <= 0) {
        return 0.0f;
    }
    // Per-mode, per-gear speed caps (index 0..6 = N, 1st..6th)
    // ECO:  Gear 6 disabled (capped at Gear 5 = 142 km/h)
    // NORM: Gear 6 unlocked up to 167 km/h
    // SPRT: Gear 6 unlocked up to 180 km/h
    static constexpr float kGearCapTable[3][7] = {
        {0.0f, 32.0f, 56.0f,  84.0f, 114.0f, 142.0f, 142.0f},  // 0 = ECO
        {0.0f, 35.0f, 62.0f,  92.0f, 124.0f, 148.0f, 167.0f},  // 1 = NORM
        {0.0f, 38.0f, 68.0f, 100.0f, 134.0f, 160.0f, 180.0f},  // 2 = SPRT
    };
    const uint8_t m = (mode <= 2U) ? mode : 1U;
    const int8_t g = std::min<int8_t>(std::max<int8_t>(gear, 0), maxGearForMode(m));
    return kGearCapTable[m][g];
}

void updateDrivetrainAndEconomy(bool overrideSpeedDirectly = false, uint16_t explicitSpeed = 0) {
    const uint8_t mode = (g_cluster.drive_mode <= 2U) ? g_cluster.drive_mode : 1U;
    g_cluster.drive_mode = mode;

    // Enforce mode gear ceiling
    const int8_t gearCeiling = maxGearForMode(mode);
    if (g_cluster.gear < 0) {
        g_cluster.gear = 0;
    } else if (g_cluster.gear > gearCeiling) {
        g_cluster.gear = gearCeiling;
    }

    const int8_t gear = g_cluster.gear;
    const float rawFrac = static_cast<float>(std::min<uint8_t>(g_cluster.throttle_pct, 100U)) / 100.0f;

    // Throttle curve shaping per driving mode
    float effThrottle = rawFrac;
    if (mode == 0U) {
        effThrottle = std::pow(rawFrac, 1.15f);  // Smooth progressive ramp in ECO
    } else if (mode == 2U) {
        effThrottle = std::sqrt(rawFrac);        // Steep punchy response in SPORT
    }

    // 1. Neutral: speed is strictly 0 km/h, engine free-revs steeply, no distance economy
    if (gear == 0) {
        g_cluster.speed_kmh = 0U;
        const float revRpm = static_cast<float>(kIdleRpm) + effThrottle * 7200.0f;
        g_cluster.rpm = static_cast<uint16_t>(
            std::min<float>(static_cast<float>(kMaxRpm), std::lround(revRpm)));
        g_cluster.fuel_economy_kmpl = 0.0f;
        g_cluster.est_range_km = 0U;
        return;
    }

    // 2. Gears 1..6: speed capped by selected gear & driving mode
    const float gearTopSpeed = maxSpeedForGearAndMode(gear, mode);
    float spd = overrideSpeedDirectly
                    ? std::min<float>(static_cast<float>(explicitSpeed), gearTopSpeed)
                    : (effThrottle * gearTopSpeed);

    g_cluster.speed_kmh = static_cast<uint16_t>(std::lround(spd));

    // 3. Steep gear-linked RPM curve from idle (1300) to redline (9500) at gear's speed cap
    const float speedRatioInGear = (gearTopSpeed > 0.1f) ? (spd / gearTopSpeed) : 0.0f;
    const float modeRpmScale = (mode == 2U) ? 1.03f : ((mode == 0U) ? 0.96f : 1.00f);
    const float rawRpm = static_cast<float>(kIdleRpm) +
                         speedRatioInGear * static_cast<float>(kMaxRpm - kIdleRpm) * modeRpmScale;
    g_cluster.rpm = static_cast<uint16_t>(
        std::min<float>(static_cast<float>(kMaxRpm), std::max<float>(static_cast<float>(kIdleRpm), std::lround(rawRpm))));

    // 4. Live Fuel Economy (km/L) & Estimated Range (km) dependent on speed, gear, RPM, and mode
    if (g_cluster.speed_kmh == 0U) {
        g_cluster.fuel_economy_kmpl = 0.0f;
        g_cluster.est_range_km = 0U;
        return;
    }

    // Ideal cruising speed & base efficiency per gear (higher gears cruise more efficiently)
    static constexpr float kBaseKmpl[7]   = {0.0f, 16.5f, 22.5f, 27.5f, 31.5f, 34.5f, 36.5f};
    static constexpr float kCruiseKmh[7]  = {0.0f, 20.0f, 38.0f, 58.0f, 78.0f, 98.0f, 112.0f};

    float kmpl = kBaseKmpl[gear];
    const float speedDelta = static_cast<float>(g_cluster.speed_kmh) - kCruiseKmh[gear];
    float penalty = (speedDelta * speedDelta) * 0.0013f;

    // High-speed aerodynamic drag & high-RPM enrichment penalties
    if (g_cluster.speed_kmh > kOverspeedKmh) {
        penalty += static_cast<float>(g_cluster.speed_kmh - kOverspeedKmh) * 0.09f;
    }
    if (g_cluster.rpm > 6500U) {
        penalty += static_cast<float>(g_cluster.rpm - 6500U) * 0.0020f;
    }

    const float modeEconMult = (mode == 0U) ? 1.10f : ((mode == 2U) ? 0.88f : 1.00f);
    kmpl = std::min<float>(45.0f, std::max<float>(6.0f, (kmpl - penalty) * modeEconMult));

    g_cluster.fuel_economy_kmpl = kmpl;
    const float rawRangeKm = std::max<float>(0.0f, g_cluster.fuel_liters) * kmpl;
    g_cluster.est_range_km = static_cast<uint16_t>(std::lround(std::min<float>(999.0f, rawRangeKm)));
}

bool trySetDriveMode(uint8_t newMode) {
    if (newMode > 2U || newMode == g_cluster.drive_mode) {
        return false;
    }
    // Safety interlock: driving mode can only be changed in Neutral (gear == 0, speed == 0)
    if (g_cluster.gear != 0 || g_cluster.speed_kmh != 0U) {
        Serial.printf("[MODE] Locked: shift to Neutral (N) before changing mode (gear=%d, spd=%u)\n",
                      g_cluster.gear, g_cluster.speed_kmh);
        return false;
    }
    g_cluster.drive_mode = newMode;
    updateDrivetrainAndEconomy();
    return true;
}

void updateLowWarningLatch(uint8_t pct, bool& latched) {
    if (pct <= kLowWarnEnterPct) {
        latched = true;
    } else if (pct >= kLowWarnExitPct) {
        latched = false;
    }
}

void applyHardwareInputs() {
    hw_inputs::poll(g_hw);

    bool drivetrainChanged = false;

    // 1. P6 SPDT Switch controls AUTO vs MANUAL mode directly by level
    if (g_hw.pcf_ready) {
        g_cluster.theme_auto_mode = !g_hw.spdt_manual_mode;
    }

    // 2. ADS1115 Analog Channels (A0: Throttle, A1: Fuel, A2: Battery, A3: LDR)
    if (g_hw.ads_ready) {
        if (g_hw.throttle_pct != g_lastAdcThrottle) {
            g_lastAdcThrottle = g_hw.throttle_pct;
            g_cluster.throttle_pct = g_hw.throttle_pct;
            drivetrainChanged = true;
        }

        bool telChanged = false;
        telemetry_proto::TelemetryState nextTel = ble_nav::currentTelemetry();

        if (g_hw.fuel_pct != g_lastAdcFuel) {
            g_lastAdcFuel = g_hw.fuel_pct;
            g_cluster.fuel_liters = (static_cast<float>(g_hw.fuel_pct) / 100.0f) * kTankCapacityL;
            telemetry_proto::setFuelPercent(nextTel, g_hw.fuel_pct, false);
            telChanged = true;
            drivetrainChanged = true;  // Recompute EST RANGE when fuel tank level changes
        }

        if (g_hw.batt_pct != g_lastAdcBatt) {
            g_lastAdcBatt = g_hw.batt_pct;
            g_cluster.battery_v_12_6 = (static_cast<float>(g_hw.batt_pct) / 100.0f) * kBatteryDisplayMaxV;
            telemetry_proto::setBatteryPercent(nextTel, g_hw.batt_pct, false);
            telChanged = true;
        }

        if (telChanged && g_bleReady) {
            ble_nav::updateTelemetry(nextTel, millis());
        }

        // Automatic LDR Dark/Light switching (active ONLY when SPDT P6 is in AUTO)
        if (g_cluster.theme_auto_mode) {
            if (!g_cluster.dark_mode && g_hw.ldr_raw <= kLdrEnterDarkRaw) {
                g_cluster.dark_mode = true;
            } else if (g_cluster.dark_mode && g_hw.ldr_raw >= kLdrExitDarkRaw) {
                g_cluster.dark_mode = false;
            }
        }
    }

    // 3. PCF8574T Debounced Button Edges (P0..P5 + P7)
    if (g_hw.pcf_ready) {
        if (g_hw.edges.gear_up) {
            const int8_t maxGear = maxGearForMode(g_cluster.drive_mode);
            if (g_cluster.gear < maxGear) {
                ++g_cluster.gear;
                drivetrainChanged = true;
            }
        }
        if (g_hw.edges.gear_down && g_cluster.gear > 0) {
            --g_cluster.gear;
            drivetrainChanged = true;
        }
        if (g_hw.edges.turn_left) {
            g_cluster.turn_dir = (g_cluster.turn_dir == -1) ? 0 : -1;
        }
        if (g_hw.edges.turn_right) {
            g_cluster.turn_dir = (g_cluster.turn_dir == 1) ? 0 : 1;
        }
        if (g_hw.edges.hazard) {
            g_cluster.turn_dir = (g_cluster.turn_dir == 2) ? 0 : 2;
        }
        if (g_hw.edges.drive_mode) {
            const uint8_t nextMode = static_cast<uint8_t>((g_cluster.drive_mode + 1U) % 3U);
            trySetDriveMode(nextMode);
        }
        // P7 push button toggles Dark/Light ONLY when SPDT P6 is in MANUAL mode
        if (!g_cluster.theme_auto_mode && g_hw.edges.manual_theme) {
            g_cluster.dark_mode = !g_cluster.dark_mode;
        }
    }

    if (drivetrainChanged) {
        updateDrivetrainAndEconomy();
    }
}

void syncDisplay(bool force = false) {
    if (!cluster_display::isReady()) {
        return;
    }

    const telemetry_proto::TelemetryState tel =
        g_bleReady ? ble_nav::currentTelemetry() : telemetry_proto::TelemetryState{};

    updateLowWarningLatch(tel.fuel_pct, g_cluster.low_fuel_latched);
    updateLowWarningLatch(tel.batt_pct, g_cluster.low_batt_latched);

    cluster_display::ViewState view{};
    view.ble_ready = g_bleReady;
    view.ble_connected = g_bleReady && (ble_nav::connectedCount() > 0);
    view.advertising = g_bleReady && ble_nav::isAdvertising();
    std::snprintf(view.device_name, sizeof(view.device_name), "%s", ble_cfg::kDeviceName);
    std::snprintf(view.mac_addr, sizeof(view.mac_addr), "%s", g_bleMacStr);
    view.nav = g_latestNav;
    view.tel = tel;
    if (g_cluster.low_fuel_latched) {
        view.tel.flags |= telemetry_proto::kFlagLowFuel;
    } else {
        view.tel.flags &= static_cast<uint8_t>(~telemetry_proto::kFlagLowFuel);
    }
    if (g_cluster.low_batt_latched) {
        view.tel.flags |= telemetry_proto::kFlagLowBattery;
    } else {
        view.tel.flags &= static_cast<uint8_t>(~telemetry_proto::kFlagLowBattery);
    }

    view.rx_ok = g_bleReady ? ble_nav::rxValidCount() : 0U;
    view.tx_ntf = g_bleReady ? ble_nav::txNotifyCount() : 0U;

    view.turn_dir = g_cluster.turn_dir;
    view.speed_kmh = g_cluster.speed_kmh;
    view.overspeed_alert = (g_cluster.speed_kmh > kOverspeedKmh);
    view.gear = g_cluster.gear;
    view.rpm = g_cluster.rpm;
    view.drive_mode = g_cluster.drive_mode;

    view.tank_capacity_l = kTankCapacityL;
    view.fuel_liters = g_cluster.fuel_liters;
    view.battery_v_12_6 = g_cluster.battery_v_12_6;
    view.fuel_economy_kmpl = g_cluster.fuel_economy_kmpl;
    view.est_range_km = g_cluster.est_range_km;

    view.abs_active = g_cluster.abs_active;
    view.highbeam_active = g_cluster.highbeam_active;
    view.call_ringing = g_cluster.call_ringing;
    view.call_count = g_cluster.call_count;
    view.message_count = g_cluster.message_count;

    view.theme_auto_mode = g_cluster.theme_auto_mode;
    view.dark_mode = g_cluster.dark_mode;

    cluster_display::render(view, force);
}

void applyAppControl(const ble_nav::AppControlState& ctrl) {
    // App-exclusive tell-tales and phone alerts always sync directly
    g_cluster.abs_active = ctrl.abs_active;
    g_cluster.highbeam_active = ctrl.highbeam_active;
    g_cluster.call_ringing = ctrl.call_ringing;
    g_cluster.call_count = ctrl.call_count;
    g_cluster.message_count = ctrl.message_count;

    // Shared controls (Turn Signal, Drive Mode, Manual Dark/Light Theme):
    // Only apply a field if it changed in the incoming BLE packet so physical
    // PCF8574T button changes are not overwritten when unrelated app events fire.
    static bool s_hasPrevCtrl = false;
    static ble_nav::AppControlState s_prevCtrl{};

    if (!s_hasPrevCtrl) {
        s_hasPrevCtrl = true;
        s_prevCtrl = ctrl;
        return;
    }

    if (ctrl.turn_dir != s_prevCtrl.turn_dir) {
        g_cluster.turn_dir = ctrl.turn_dir;
    }

    if (ctrl.drive_mode <= 2U && ctrl.drive_mode != s_prevCtrl.drive_mode) {
        trySetDriveMode(ctrl.drive_mode);
    }

    if (ctrl.dark_mode != s_prevCtrl.dark_mode) {
        if (!g_cluster.theme_auto_mode) {
            g_cluster.dark_mode = ctrl.dark_mode;
        }
    }

    s_prevCtrl = ctrl;
}

void logLinkEvent(const ble_nav::LinkEvent& evt) {
    switch (evt.type) {
        case ble_nav::LinkEventType::CONNECTED:
            Serial.printf("[BLE] Client connected: %s (handle=%u, mtu=%u)\n",
                          evt.addr, evt.handle, evt.mtu);
            break;
        case ble_nav::LinkEventType::DISCONNECTED:
            Serial.printf("[BLE] Client disconnected: %s (reason=0x%X)\n",
                          evt.addr, evt.reason);
            break;
        case ble_nav::LinkEventType::MTU_UPDATED:
            Serial.printf("[BLE] MTU updated: %u bytes\n", evt.mtu);
            break;
    }
}

void logSubscribeEvent(const ble_nav::SubscribeEvent& evt) {
    const char* targetName = (evt.target == ble_nav::TelemetryCharId::BATTERY_LEVEL)
                                 ? "Battery Level (0x2A19)"
                                 : "Cluster Telemetry";
    Serial.printf("[BLE] Subscribed: %s -> %u\n", targetName, evt.sub_value);
}

void logNavFrame(const nav_proto::NavState& nav) {
    Serial.printf("[NAV] seq=%u | status=%s | maneuver=%s | dist=%lu m | eta=%u min | street=\"%s\"\n",
                  nav.seq,
                  nav_proto::statusName(nav.status),
                  nav_proto::maneuverName(nav.maneuver),
                  static_cast<unsigned long>(nav.dist_to_turn_m),
                  nav.eta_min,
                  nav.street);
}

void printHelp() {
    Serial.println("[CMD] Commands: batt <0..100> | fuel <0..100> | speed <0..180> | thr <0..100> | gear <0..6>");
    Serial.println("      mode <0..2> | turn <-1|0|1|2> | theme <auto|dark|light> | abs <0|1> | hb <0|1> | ring <0|1> | alerts <calls> <msgs>");
}

bool parseUint32Strict(const char* token, uint32_t maxVal, uint32_t& out) {
    if (token == nullptr || *token == '\0') return false;
    for (const char* p = token; *p != '\0'; ++p) {
        if (!std::isdigit(static_cast<unsigned char>(*p))) return false;
    }
    errno = 0;
    char* endPtr = nullptr;
    const unsigned long val = std::strtoul(token, &endPtr, 10);
    if (errno == ERANGE || endPtr == token || *endPtr != '\0' || val > maxVal) return false;
    out = static_cast<uint32_t>(val);
    return true;
}

void handleSerialCommand(char* line) {
    char* savePtr = nullptr;
    const char* cmd = strtok_r(line, " \t", &savePtr);
    if (cmd == nullptr) return;
    for (char* p = const_cast<char*>(cmd); *p != '\0'; ++p) {
        *p = static_cast<char>(std::tolower(static_cast<unsigned char>(*p)));
    }
    const char* arg1 = strtok_r(nullptr, " \t", &savePtr);
    const char* arg2 = strtok_r(nullptr, " \t", &savePtr);

    if (std::strcmp(cmd, "help") == 0) {
        printHelp();
        return;
    }

    telemetry_proto::TelemetryState next = ble_nav::currentTelemetry();
    uint32_t v1 = 0, v2 = 0;

    if (std::strcmp(cmd, "batt") == 0 && parseUint32Strict(arg1, 100, v1)) {
        telemetry_proto::setBatteryPercent(next, static_cast<uint16_t>(v1), true);
        g_cluster.battery_v_12_6 = (static_cast<float>(v1) / 100.0f) * kBatteryDisplayMaxV;
        ble_nav::updateTelemetry(next, millis());
    } else if (std::strcmp(cmd, "fuel") == 0 && parseUint32Strict(arg1, 100, v1)) {
        telemetry_proto::setFuelPercent(next, static_cast<uint16_t>(v1), true);
        g_cluster.fuel_liters = (static_cast<float>(v1) / 100.0f) * kTankCapacityL;
        ble_nav::updateTelemetry(next, millis());
        updateDrivetrainAndEconomy();
    } else if (std::strcmp(cmd, "speed") == 0 && parseUint32Strict(arg1, 180, v1)) {
        updateDrivetrainAndEconomy(true, static_cast<uint16_t>(v1));
    } else if (std::strcmp(cmd, "thr") == 0 && parseUint32Strict(arg1, 100, v1)) {
        g_cluster.throttle_pct = static_cast<uint8_t>(v1);
        updateDrivetrainAndEconomy();
    } else if (std::strcmp(cmd, "gear") == 0 && parseUint32Strict(arg1, 6, v1)) {
        g_cluster.gear = static_cast<int8_t>(v1);
        updateDrivetrainAndEconomy();
    } else if (std::strcmp(cmd, "mode") == 0 && parseUint32Strict(arg1, 2, v1)) {
        trySetDriveMode(static_cast<uint8_t>(v1));
    } else if (std::strcmp(cmd, "turn") == 0 && arg1 != nullptr) {
        const int t = std::atoi(arg1);
        if (t >= -1 && t <= 2) {
            g_cluster.turn_dir = static_cast<int8_t>(t);
        }
    } else if (std::strcmp(cmd, "theme") == 0 && arg1 != nullptr) {
        if (std::strcmp(arg1, "auto") == 0) {
            g_cluster.theme_auto_mode = true;
        } else if (std::strcmp(arg1, "dark") == 0) {
            g_cluster.theme_auto_mode = false;
            g_cluster.dark_mode = true;
        } else if (std::strcmp(arg1, "light") == 0) {
            g_cluster.theme_auto_mode = false;
            g_cluster.dark_mode = false;
        }
    } else if (std::strcmp(cmd, "abs") == 0 && parseUint32Strict(arg1, 1, v1)) {
        g_cluster.abs_active = (v1 != 0);
    } else if (std::strcmp(cmd, "hb") == 0 && parseUint32Strict(arg1, 1, v1)) {
        g_cluster.highbeam_active = (v1 != 0);
    } else if (std::strcmp(cmd, "ring") == 0 && parseUint32Strict(arg1, 1, v1)) {
        g_cluster.call_ringing = (v1 != 0);
    } else if (std::strcmp(cmd, "alerts") == 0 && parseUint32Strict(arg1, 255, v1) && parseUint32Strict(arg2, 255, v2)) {
        g_cluster.call_count = static_cast<uint16_t>(v1);
        g_cluster.message_count = static_cast<uint16_t>(v2);
    }
}

void pollSerialCommands() {
    while (Serial.available() > 0) {
        const int raw = Serial.read();
        if (raw < 0) break;
        const unsigned char uc = static_cast<unsigned char>(raw);
        if (uc == '\r' || uc == '\n') {
            if (!g_cmdOverflow && g_cmdLen > 0) {
                g_cmdBuf[g_cmdLen] = '\0';
                handleSerialCommand(g_cmdBuf);
            }
            g_cmdLen = 0;
            g_cmdOverflow = false;
            continue;
        }
        if (uc >= 0x20U && uc < 0x7FU) {
            if (g_cmdLen < (kSerialCmdBufSize - 1)) {
                g_cmdBuf[g_cmdLen++] = static_cast<char>(uc);
            } else {
                g_cmdOverflow = true;
            }
        }
    }
}

}  // namespace

void setup() {
    Serial.begin(115200);
    const uint32_t startMs = millis();
    while (!Serial && (millis() - startMs) < 1500) {
        delay(10);
    }

    Serial.println("========================================");
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    Serial.println("Instrument Cluster - BLE + LCD + HW Target");
#else
    Serial.println("Instrument Cluster - BLE Subsystem");
#endif
    Serial.println("========================================");

    if (!cluster_display::init()) {
        Serial.println("[LCD] WARNING: Display initialization failed.");
    }

    if (hw_inputs::init()) {
        hw_inputs::poll(g_hw);
        Serial.printf("[HW] I2C inputs ready: ADS1115(0x%02X)=%s | PCF8574T(0x%02X)=%s\n",
                      hw_inputs::kAds1115Addr, g_hw.ads_ready ? "OK" : "MISSING",
                      hw_inputs::kPcf8574Addr, g_hw.pcf_ready ? "OK" : "MISSING");
    } else {
        Serial.println("[HW] WARNING: Neither ADS1115 nor PCF8574T detected on I2C_NUM_0.");
    }

    telemetry_proto::TelemetryState initialTel{};
    const uint8_t initBatt = g_hw.ads_ready ? g_hw.batt_pct : 85U;
    const uint8_t initFuel = g_hw.ads_ready ? g_hw.fuel_pct : 72U;
    telemetry_proto::setBatteryPercent(initialTel, initBatt, !g_hw.ads_ready);
    telemetry_proto::setFuelPercent(initialTel, initFuel, !g_hw.ads_ready);

    g_bleReady = ble_nav::init(initialTel);
    if (!g_bleReady) {
        Serial.println("[BLE] ERROR: Failed to initialize BLE service!");
        syncDisplay(true);
        return;
    }

    if (g_hw.ads_ready) {
        applyHardwareInputs();
    } else {
        updateDrivetrainAndEconomy();
    }

    std::snprintf(g_bleMacStr, sizeof(g_bleMacStr), "%s", NimBLEDevice::getAddress().toString().c_str());
    Serial.printf("[BLE] Advertising '%s' (%s)\n", ble_cfg::kDeviceName, g_bleMacStr);
    printHelp();

    syncDisplay(true);
    g_lastHeartbeatMs = millis();
}

void loop() {
    if (!g_bleReady) {
        delay(250);
        return;
    }

    applyHardwareInputs();

    ble_nav::LinkEvent linkEvt{};
    while (ble_nav::pollLinkEvent(linkEvt)) {
        logLinkEvent(linkEvt);
    }

    ble_nav::SubscribeEvent subEvt{};
    while (ble_nav::pollSubscribeEvent(subEvt)) {
        logSubscribeEvent(subEvt);
    }

    nav_proto::NavState nav{};
    if (ble_nav::pollNavUpdate(nav)) {
        g_latestNav = nav;
        logNavFrame(g_latestNav);
    }

    ble_nav::AppControlState appCtrl{};
    if (ble_nav::pollAppControlUpdate(appCtrl)) {
        applyAppControl(appCtrl);
    }

    ble_nav::NavErrorEvent errEvt{};
    if (ble_nav::pollNavError(errEvt)) {
        Serial.printf("[NAV] ERROR: rejected write (len=%u, reason=%s)\n",
                      errEvt.len, nav_proto::errorName(errEvt.error));
    }

    pollSerialCommands();

    const uint32_t now = millis();
    ble_nav::tickTelemetry(now);

    if (now - g_lastHeartbeatMs >= ble_cfg::kHeartbeatIntervalMs) {
        g_lastHeartbeatMs = now;
        Serial.printf("[STATUS] peers=%u | thr=%u%% | spd=%u | rpm=%u | gear=%d | mode=%u | econ=%.1f | rng=%u | ldr=%u | pcf=0x%02X\n",
                      ble_nav::connectedCount(),
                      g_cluster.throttle_pct,
                      g_cluster.speed_kmh,
                      g_cluster.rpm,
                      g_cluster.gear,
                      g_cluster.drive_mode,
                      static_cast<double>(g_cluster.fuel_economy_kmpl),
                      g_cluster.est_range_km,
                      g_hw.ldr_raw,
                      g_hw.pcf_raw);
    }

    syncDisplay();
    delay(15);
}
