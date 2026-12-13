#pragma once

#include <cstdint>

#include "nav_protocol.h"
#include "telemetry_protocol.h"

namespace cluster_display {

struct ViewState {
    // Existing BLE & system state used by main.cpp
    bool ble_ready{false};
    bool ble_connected{false};
    bool advertising{false};
    char device_name[24]{};
    char mac_addr[24]{};
    nav_proto::NavState nav{};
    telemetry_proto::TelemetryState tel{};
    uint32_t rx_ok{0};
    uint32_t tx_ntf{0};

    // Turn & hazard indicator state (-1 = Left, 0 = Off, 1 = Right, 2 = Hazard)
    int8_t turn_dir{0};

    // Motorcycle cluster fields (0..180 km/h speed, >120 km/h critical alert, gear N/1..6)
    uint16_t speed_kmh{80};
    bool overspeed_alert{false};
    int8_t gear{0};              // 0 = 'N', 1..6 = Gears 1..6
    uint16_t rpm{1500};          // 0..9500 RPM (auto-derived if left at 0)
    uint8_t drive_mode{0};       // 0 = ECO, 1 = NORMAL, 2 = SPORT

    // 40.0 L fuel tank & 12.6 V ratio-scaled battery
    float tank_capacity_l{20.0f};
    float fuel_liters{0.0f};     // If <= 0 and fuel_pct > 0, derived from fuel_pct & tank_capacity_l
    float battery_v_12_6{0.0f};  // If <= 0 and batt_pct > 0, scaled proportionally to 12.6 V max
    float fuel_economy_kmpl{0.0f};
    uint16_t est_range_km{0};

    // App-triggered tell-tales (ABS and High Beam only)
    bool abs_active{true};
    bool highbeam_active{true};

    // Phone call & message counts + incoming call ringing alert
    bool call_ringing{false};
    uint16_t call_count{0};
    uint16_t message_count{0};

    // Phone-style neutral Light/Dark mode (AUTO via LDR vs MANUAL via push button)
    bool theme_auto_mode{true};
    bool dark_mode{true};
};

bool init();
bool isReady();
void render(const ViewState& state, bool force = false);

} // namespace cluster_display
