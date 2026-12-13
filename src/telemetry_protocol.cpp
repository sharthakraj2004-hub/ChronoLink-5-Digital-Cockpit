#include "telemetry_protocol.h"

#include <cstdio>

namespace telemetry_proto {
namespace {

struct RangeSpec {
    uint16_t emptyMv;
    uint16_t fullMv;
};

constexpr RangeSpec kBatteryRange{kBatteryEmptyMv, kBatteryFullMv};
constexpr RangeSpec kFuelRange{kFuelEmptyMv, kFuelFullMv};

uint16_t percentToMillivolts(uint8_t pct, RangeSpec range) {
    const uint32_t span = range.fullMv - range.emptyMv;
    return static_cast<uint16_t>(range.emptyMv + ((span * pct) + 50U) / 100U);
}

uint8_t millivoltsToPercent(uint16_t mv, RangeSpec range) {
    if (mv <= range.emptyMv) {
        return 0;
    }
    if (mv >= range.fullMv) {
        return 100;
    }
    const uint32_t span = range.fullMv - range.emptyMv;
    const uint32_t delta = mv - range.emptyMv;
    return static_cast<uint8_t>(((delta * 100U) + (span / 2U)) / span);
}

} // namespace

uint8_t clampPercent(uint16_t pct) {
    return pct > 100U ? 100U : static_cast<uint8_t>(pct);
}

void setBatteryPercent(TelemetryState& state, uint16_t pct, bool simulated) {
    state.batt_pct = clampPercent(pct);
    state.batt_mv = percentToMillivolts(state.batt_pct, kBatteryRange);
    recomputeFlags(state, simulated);
}

void setFuelPercent(TelemetryState& state, uint16_t pct, bool simulated) {
    state.fuel_pct = clampPercent(pct);
    state.fuel_mv = percentToMillivolts(state.fuel_pct, kFuelRange);
    recomputeFlags(state, simulated);
}

void setBatteryMillivolts(TelemetryState& state, uint16_t mv, bool simulated) {
    state.batt_mv = mv;
    state.batt_pct = millivoltsToPercent(mv, kBatteryRange);
    recomputeFlags(state, simulated);
}

void setFuelMillivolts(TelemetryState& state, uint16_t mv, bool simulated) {
    state.fuel_mv = mv;
    state.fuel_pct = millivoltsToPercent(mv, kFuelRange);
    recomputeFlags(state, simulated);
}

void recomputeFlags(TelemetryState& state, bool simulated) {
    state.batt_pct = clampPercent(state.batt_pct);
    state.fuel_pct = clampPercent(state.fuel_pct);

    uint8_t flags = 0;
    if (state.batt_pct <= kLowBatteryThresholdPct) {
        flags |= kFlagLowBattery;
    }
    if (state.fuel_pct <= kLowFuelThresholdPct) {
        flags |= kFlagLowFuel;
    }
    if (simulated) {
        flags |= kFlagSimulated;
    }
    state.flags = flags;
    state.rsv = 0;
}

size_t encode(const TelemetryState& state, uint8_t* buf, size_t bufLen) {
    if (buf == nullptr || bufLen < kFrameSize) {
        return 0;
    }

    const uint8_t battPct = clampPercent(state.batt_pct);
    const uint8_t fuelPct = clampPercent(state.fuel_pct);

    buf[0] = static_cast<uint8_t>(state.batt_mv & 0xFFU);
    buf[1] = static_cast<uint8_t>((state.batt_mv >> 8) & 0xFFU);
    buf[2] = battPct;
    buf[3] = static_cast<uint8_t>(state.fuel_mv & 0xFFU);
    buf[4] = static_cast<uint8_t>((state.fuel_mv >> 8) & 0xFFU);
    buf[5] = fuelPct;
    buf[6] = state.flags;
    buf[7] = 0;
    return kFrameSize;
}

void formatFlags(uint8_t flags, char* out, size_t outLen) {
    if (out == nullptr || outLen == 0) {
        return;
    }

    size_t pos = 0;
    auto appendToken = [&](const char* token) {
        if (token == nullptr || *token == '\0') {
            return;
        }
        if (pos > 0) {
            if (pos + 2 >= outLen) {
                return;
            }
            out[pos++] = '|';
        }
        const int written = std::snprintf(out + pos, outLen - pos, "%s", token);
        if (written > 0) {
            const size_t adv = static_cast<size_t>(written);
            pos = (pos + adv < outLen) ? (pos + adv) : (outLen - 1);
        }
    };

    if ((flags & kFlagLowBattery) != 0) {
        appendToken("LOW_BATT");
    }
    if ((flags & kFlagLowFuel) != 0) {
        appendToken("LOW_FUEL");
    }
    if ((flags & kFlagSimulated) != 0) {
        appendToken("SIM");
    }

    const uint8_t unknown =
        static_cast<uint8_t>(flags & ~(kFlagLowBattery | kFlagLowFuel | kFlagSimulated));
    if (unknown != 0) {
        char hexBuf[8]{};
        std::snprintf(hexBuf, sizeof(hexBuf), "0x%02X", unknown);
        appendToken(hexBuf);
    }

    if (pos == 0) {
        if (flags != 0) {
            std::snprintf(out, outLen, "0x%02X", flags);
        } else {
            std::snprintf(out, outLen, "NONE");
        }
    } else {
        out[pos] = '\0';
    }
}

} // namespace telemetry_proto
