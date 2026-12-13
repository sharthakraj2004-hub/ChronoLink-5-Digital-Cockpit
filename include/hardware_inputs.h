#pragma once

#include <cstdint>

namespace hw_inputs {

struct ButtonEdges {
    bool gear_up{false};       // P0 (momentary button)
    bool gear_down{false};     // P1 (momentary button)
    bool turn_left{false};     // P2 (momentary button)
    bool turn_right{false};    // P3 (momentary button)
    bool hazard{false};        // P4 (momentary button)
    bool drive_mode{false};    // P5 (momentary button)
    bool manual_theme{false};  // P7 (momentary Dark/Light toggle, active only in MANUAL mode)
};

struct SensorSnapshot {
    bool ads_ready{false};
    bool pcf_ready{false};

    uint8_t throttle_pct{0};   // A0 potentiometer: 0..100% throttle
    uint16_t speed_kmh{0};     // Raw un-geared speed reference (0..180)
    uint8_t fuel_pct{0};       // A1 potentiometer: 0..100% fuel level
    uint8_t batt_pct{0};       // A2 potentiometer: 0..100% battery level
    uint16_t ldr_raw{0};       // A3 LDR raw counts

    uint8_t pcf_raw{0xFF};
    bool spdt_manual_mode{false};  // P6 SPDT level: true when P6 is LOW (0xBF), false when HIGH (AUTO)
    ButtonEdges edges{};
};

constexpr uint8_t kAds1115Addr = 0x48;
constexpr uint8_t kPcf8574Addr = 0x20;

bool init();
void poll(SensorSnapshot& out);

}  // namespace hw_inputs
