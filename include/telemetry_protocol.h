#pragma once

#include <cstddef>
#include <cstdint>

namespace telemetry_proto {

constexpr size_t kFrameSize = 8;

constexpr uint8_t kFlagLowBattery = 1U << 0;
constexpr uint8_t kFlagLowFuel    = 1U << 1;
constexpr uint8_t kFlagSimulated  = 1U << 2;

constexpr uint8_t kLowBatteryThresholdPct = 20;
constexpr uint8_t kLowFuelThresholdPct    = 15;

// Bench scaling ranges (mapped cleanly until real ADS1115 calibration is integrated).
constexpr uint16_t kBatteryEmptyMv = 11000;
constexpr uint16_t kBatteryFullMv  = 12800;
constexpr uint16_t kFuelEmptyMv    = 500;
constexpr uint16_t kFuelFullMv     = 4500;

/**
 * @brief Bidirectional Cluster Telemetry snapshot sent over BLE (8 bytes packed LE).
 *
 * Kept strictly POD so it can be shared safely across tasks/producers.
 */
struct TelemetryState {
    uint16_t batt_mv{12530};
    uint8_t  batt_pct{85};
    uint16_t fuel_mv{3380};
    uint8_t  fuel_pct{72};
    uint8_t  flags{kFlagSimulated};
    uint8_t  rsv{0};

    bool operator==(const TelemetryState& other) const {
        return batt_mv == other.batt_mv &&
               batt_pct == other.batt_pct &&
               fuel_mv == other.fuel_mv &&
               fuel_pct == other.fuel_pct &&
               flags == other.flags &&
               rsv == other.rsv;
    }

    bool operator!=(const TelemetryState& other) const {
        return !(*this == other);
    }
};

uint8_t clampPercent(uint16_t pct);

void setBatteryPercent(TelemetryState& state, uint16_t pct, bool simulated);
void setFuelPercent(TelemetryState& state, uint16_t pct, bool simulated);
void setBatteryMillivolts(TelemetryState& state, uint16_t mv, bool simulated);
void setFuelMillivolts(TelemetryState& state, uint16_t mv, bool simulated);

/**
 * @brief Refresh warning and source flags from current battery/fuel percentages.
 */
void recomputeFlags(TelemetryState& state, bool simulated);

/**
 * @brief Encode TelemetryState into an 8-byte packed little-endian BLE payload.
 * @return Number of bytes written (kFrameSize), or 0 if buf is null/too small.
 */
size_t encode(const TelemetryState& state, uint8_t* buf, size_t bufLen);

/**
 * @brief Format active telemetry flags into a readable buffer (e.g. "LOW_FUEL|SIM").
 */
void formatFlags(uint8_t flags, char* out, size_t outLen);

} // namespace telemetry_proto
