#include "hardware_inputs.h"

#include <Arduino.h>
#include "driver/i2c.h"

namespace hw_inputs {
namespace {

constexpr i2c_port_t kI2cPort = I2C_NUM_0;
constexpr TickType_t kI2cTimeoutTicks = pdMS_TO_TICKS(25);

constexpr uint8_t kRegConversion = 0x00;
constexpr uint8_t kRegConfig     = 0x01;
constexpr int32_t kAdcMaxCounts  = 26350;

constexpr uint32_t kAdcPollIntervalMs = 45;
constexpr uint32_t kBtnDebounceMs     = 35;

bool s_adsReady = false;
bool s_pcfReady = false;

uint32_t s_lastAdcPollMs    = 0;
uint8_t  s_cachedThrottle   = 0;
uint16_t s_cachedSpeed      = 0;
uint8_t  s_cachedFuelPct    = 0;
uint8_t  s_cachedBattPct    = 0;
uint16_t s_cachedLdrRaw     = 3500;

uint8_t  s_lastStablePins = 0xFF;
uint8_t  s_lastRawPins    = 0xFF;
uint32_t s_lastChangeMs   = 0;

bool probeLegacyDevice(uint8_t addr) {
    i2c_cmd_handle_t cmd = i2c_cmd_link_create();
    i2c_master_start(cmd);
    i2c_master_write_byte(cmd, static_cast<uint8_t>((addr << 1) | I2C_MASTER_WRITE), true);
    i2c_master_stop(cmd);
    const esp_err_t err = i2c_master_cmd_begin(kI2cPort, cmd, kI2cTimeoutTicks);
    i2c_cmd_link_delete(cmd);
    return (err == ESP_OK);
}

int16_t readAdsChannel(uint8_t channel) {
    if (!s_adsReady || channel > 3U) {
        return 0;
    }

    const uint16_t mux = static_cast<uint16_t>(0x04U + channel) << 12;
    const uint16_t cfg = 0x8000U | mux | 0x0200U | 0x0100U | 0x0083U;
    const uint8_t txBuf[3] = {
        kRegConfig,
        static_cast<uint8_t>((cfg >> 8) & 0xFFU),
        static_cast<uint8_t>(cfg & 0xFFU)
    };

    if (i2c_master_write_to_device(kI2cPort, kAds1115Addr, txBuf, sizeof(txBuf), kI2cTimeoutTicks) != ESP_OK) {
        return 0;
    }
    delay(9);

    const uint8_t reg = kRegConversion;
    uint8_t rxBuf[2] = {0, 0};
    if (i2c_master_write_read_device(kI2cPort, kAds1115Addr, &reg, 1, rxBuf, 2, kI2cTimeoutTicks) != ESP_OK) {
        return 0;
    }

    const int16_t raw = static_cast<int16_t>((static_cast<uint16_t>(rxBuf[0]) << 8) | rxBuf[1]);
    return (raw < 0) ? 0 : raw;
}

uint8_t mapCountsToPercent(int16_t counts) {
    int32_t pct = (static_cast<int32_t>(counts) * 100L + (kAdcMaxCounts / 2)) / kAdcMaxCounts;
    if (pct < 0) pct = 0;
    if (pct > 100) pct = 100;
    return static_cast<uint8_t>(pct);
}

uint8_t mapCountsToThrottle(int16_t counts) {
    const uint8_t pct = mapCountsToPercent(counts);
    return (pct < 2U) ? 0U : pct;
}

uint16_t mapCountsToSpeed(int16_t counts) {
    int32_t kmh = (static_cast<int32_t>(counts) * 180L + (kAdcMaxCounts / 2)) / kAdcMaxCounts;
    if (kmh < 0) kmh = 0;
    if (kmh > 180) kmh = 180;
    return (kmh < 2) ? 0U : static_cast<uint16_t>(kmh);
}

}  // namespace

bool init() {
    s_adsReady = probeLegacyDevice(kAds1115Addr);
    s_pcfReady = probeLegacyDevice(kPcf8574Addr);

    if (s_pcfReady) {
        const uint8_t allHigh = 0xFF;
        i2c_master_write_to_device(kI2cPort, kPcf8574Addr, &allHigh, 1, kI2cTimeoutTicks);
        if (i2c_master_read_from_device(kI2cPort, kPcf8574Addr, &s_lastStablePins, 1, kI2cTimeoutTicks) == ESP_OK) {
            s_lastRawPins = s_lastStablePins;
        }
    }

    return s_adsReady || s_pcfReady;
}

void poll(SensorSnapshot& out) {
    out.ads_ready = s_adsReady;
    out.pcf_ready = s_pcfReady;
    out.edges = ButtonEdges{};

    const uint32_t now = millis();

    if (s_adsReady && (now - s_lastAdcPollMs >= kAdcPollIntervalMs)) {
        s_lastAdcPollMs = now;
        const int16_t rawThrottle = readAdsChannel(0);
        const int16_t rawFuel     = readAdsChannel(1);
        const int16_t rawBatt     = readAdsChannel(2);
        const int16_t rawLdr      = readAdsChannel(3);

        s_cachedThrottle = mapCountsToThrottle(rawThrottle);
        s_cachedSpeed    = mapCountsToSpeed(rawThrottle);
        s_cachedFuelPct  = mapCountsToPercent(rawFuel);
        s_cachedBattPct  = mapCountsToPercent(rawBatt);
        s_cachedLdrRaw   = static_cast<uint16_t>(rawLdr);
    }

    out.throttle_pct = s_cachedThrottle;
    out.speed_kmh    = s_cachedSpeed;
    out.fuel_pct     = s_cachedFuelPct;
    out.batt_pct     = s_cachedBattPct;
    out.ldr_raw      = s_cachedLdrRaw;

    if (s_pcfReady) {
        uint8_t rawPins = 0xFF;
        if (i2c_master_read_from_device(kI2cPort, kPcf8574Addr, &rawPins, 1, kI2cTimeoutTicks) == ESP_OK) {
            if (rawPins != s_lastRawPins) {
                s_lastRawPins = rawPins;
                s_lastChangeMs = now;
            } else if ((now - s_lastChangeMs) >= kBtnDebounceMs && rawPins != s_lastStablePins) {
                const uint8_t pressedMask = static_cast<uint8_t>(s_lastStablePins & (~rawPins));
                s_lastStablePins = rawPins;

                out.edges.gear_up      = ((pressedMask & (1U << 0)) != 0U);
                out.edges.gear_down    = ((pressedMask & (1U << 1)) != 0U);
                out.edges.turn_left    = ((pressedMask & (1U << 2)) != 0U);
                out.edges.turn_right   = ((pressedMask & (1U << 3)) != 0U);
                out.edges.hazard       = ((pressedMask & (1U << 4)) != 0U);
                out.edges.drive_mode   = ((pressedMask & (1U << 5)) != 0U);
                out.edges.manual_theme = ((pressedMask & (1U << 7)) != 0U);  // P7 button
            }
            out.pcf_raw = s_lastStablePins;
            out.spdt_manual_mode = ((s_lastStablePins & (1U << 6)) == 0U);
        }
    }
}

}  // namespace hw_inputs
