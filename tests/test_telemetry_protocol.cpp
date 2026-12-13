#include "telemetry_protocol.h"

#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>

namespace {

void testScalingAndSimulatedFlagExplicit() {
    telemetry_proto::TelemetryState sim{};
    telemetry_proto::setBatteryPercent(sim, 100, true);
    telemetry_proto::setFuelPercent(sim, 100, true);
    assert(sim.batt_mv == 12800);
    assert(sim.batt_pct == 100);
    assert(sim.fuel_mv == 4500);
    assert(sim.fuel_pct == 100);
    assert(sim.flags == telemetry_proto::kFlagSimulated);

    telemetry_proto::TelemetryState adc{};
    telemetry_proto::setBatteryPercent(adc, 20, false);
    telemetry_proto::setFuelPercent(adc, 15, false);
    assert(adc.batt_mv == 11360);
    assert(adc.fuel_mv == 1100);
    assert(adc.flags == (telemetry_proto::kFlagLowBattery | telemetry_proto::kFlagLowFuel));

    telemetry_proto::setBatteryMillivolts(adc, 11540, false);
    telemetry_proto::setFuelMillivolts(adc, 4100, false);
    assert(adc.batt_pct == 30);
    assert(adc.fuel_pct == 90);
    assert(adc.flags == 0);

    telemetry_proto::setBatteryMillivolts(adc, 9000, false);
    telemetry_proto::setFuelMillivolts(adc, 5000, false);
    assert(adc.batt_pct == 0);
    assert(adc.fuel_pct == 100);
    assert(adc.flags == telemetry_proto::kFlagLowBattery);
}

void testEncodeNormalizesReservedByteAndClamps() {
    telemetry_proto::TelemetryState state{};
    state.batt_mv = 12800;
    state.batt_pct = 150;
    state.fuel_mv = 4500;
    state.fuel_pct = 120;
    state.flags = telemetry_proto::kFlagSimulated;
    state.rsv = 0xAA;

    uint8_t smallBuf[telemetry_proto::kFrameSize - 1]{};
    assert(telemetry_proto::encode(state, smallBuf, sizeof(smallBuf)) == 0);
    assert(telemetry_proto::encode(state, nullptr, telemetry_proto::kFrameSize) == 0);

    uint8_t buf[telemetry_proto::kFrameSize]{};
    assert(telemetry_proto::encode(state, buf, sizeof(buf)) == telemetry_proto::kFrameSize);
    assert(buf[0] == 0x00 && buf[1] == 0x32);
    assert(buf[2] == 100);
    assert(buf[3] == 0x94 && buf[4] == 0x11);
    assert(buf[5] == 100);
    assert(buf[6] == telemetry_proto::kFlagSimulated);
    assert(buf[7] == 0x00);
}

void testFormatFlagsKnownUnknownAndTightBuffers() {
    char buf[32]{};

    telemetry_proto::formatFlags(0x00, buf, sizeof(buf));
    assert(std::strcmp(buf, "NONE") == 0);

    telemetry_proto::formatFlags(0x80, buf, sizeof(buf));
    assert(std::strcmp(buf, "0x80") == 0);

    telemetry_proto::formatFlags(0x81, buf, sizeof(buf));
    assert(std::strcmp(buf, "LOW_BATT|0x80") == 0);

    telemetry_proto::formatFlags(0xFF, buf, sizeof(buf));
    assert(std::strcmp(buf, "LOW_BATT|LOW_FUEL|SIM|0xF8") == 0);

    char buf1[1]{'X'};
    telemetry_proto::formatFlags(telemetry_proto::kFlagLowBattery, buf1, sizeof(buf1));
    assert(buf1[0] == '\0');

    char buf9[9]{};
    telemetry_proto::formatFlags(
        telemetry_proto::kFlagLowBattery | telemetry_proto::kFlagSimulated, buf9, sizeof(buf9));
    assert(std::strcmp(buf9, "LOW_BATT") == 0);

    // 10-byte buffer: "LOW_BATT" (8 chars) leaves only room for '\0' + 1 char, NOT '|' + token.
    char buf10[10]{};
    telemetry_proto::formatFlags(
        telemetry_proto::kFlagLowBattery | telemetry_proto::kFlagSimulated, buf10, sizeof(buf10));
    assert(std::strcmp(buf10, "LOW_BATT") == 0);
    assert(buf10[std::strlen(buf10) - 1] != '|');

    // 11-byte buffer: "LOW_BATT|" + "S" + '\0' fits cleanly without trailing '|'.
    char buf11[11]{};
    telemetry_proto::formatFlags(
        telemetry_proto::kFlagLowBattery | telemetry_proto::kFlagSimulated, buf11, sizeof(buf11));
    assert(std::strcmp(buf11, "LOW_BATT|S") == 0);
}

} // namespace

int main() {
    testScalingAndSimulatedFlagExplicit();
    testEncodeNormalizesReservedByteAndClamps();
    testFormatFlagsKnownUnknownAndTightBuffers();

    std::printf("All telemetry_protocol host tests passed (3/3).\n");
    return 0;
}
