#include "nav_protocol.h"

#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>

namespace {

void testDecodeValidReferenceVectorAndStreet() {
    const uint8_t ref[] = {
        0x01, 0x01, 0x01, 0x03, 0x00,
        0xC8, 0x00, 0x00, 0x00,
        0x0C, 0x00,
        0x19, 0x00,
        0x00
    };
    nav_proto::NavState state{};
    assert(nav_proto::decode(ref, sizeof(ref), state) == nav_proto::DecodeError::OK);
    assert(state.version == 1);
    assert(state.seq == 1);
    assert(state.status == nav_proto::NavStatus::NAVIGATING);
    assert(state.maneuver == nav_proto::NavManeuver::LEFT);
    assert(state.roundabout_exit == 0);
    assert(state.dist_to_turn_m == 200U);
    assert(state.eta_min == 12U);
    assert(state.rem_dist_100m == 25U);
    assert(state.street_len == 0);
    assert(std::strcmp(state.street, "") == 0);

    uint8_t withStreet[nav_proto::kHeaderSize + 7]{};
    std::memcpy(withStreet, ref, nav_proto::kHeaderSize);
    withStreet[2] = static_cast<uint8_t>(nav_proto::NavStatus::REROUTING);
    withStreet[3] = static_cast<uint8_t>(nav_proto::NavManeuver::ROUNDABOUT);
    withStreet[4] = 2;
    withStreet[13] = 7;
    std::memcpy(withStreet + nav_proto::kHeaderSize, "MG Road", 7);

    assert(nav_proto::decode(withStreet, sizeof(withStreet), state) == nav_proto::DecodeError::OK);
    assert(state.status == nav_proto::NavStatus::REROUTING);
    assert(state.maneuver == nav_proto::NavManeuver::ROUNDABOUT);
    assert(state.roundabout_exit == 2);
    assert(state.street_len == 7);
    assert(std::strcmp(state.street, "MG Road") == 0);
}

void testDecodeRejectsInvalidInputsAndBounds() {
    nav_proto::NavState state{};
    uint8_t buf[nav_proto::kMaxFrameSize + 1]{};
    buf[0] = nav_proto::kProtocolVersion;

    assert(nav_proto::decode(nullptr, nav_proto::kHeaderSize, state) ==
           nav_proto::DecodeError::NULL_BUFFER);
    assert(nav_proto::decode(buf, nav_proto::kHeaderSize - 1, state) ==
           nav_proto::DecodeError::INVALID_LENGTH);
    assert(nav_proto::decode(buf, nav_proto::kMaxFrameSize + 1, state) ==
           nav_proto::DecodeError::INVALID_LENGTH);

    uint8_t badVer[nav_proto::kHeaderSize]{};
    badVer[0] = 2;
    assert(nav_proto::decode(badVer, sizeof(badVer), state) ==
           nav_proto::DecodeError::UNSUPPORTED_VERSION);

    uint8_t badStatus[nav_proto::kHeaderSize]{};
    badStatus[0] = 1;
    badStatus[2] = 4;
    assert(nav_proto::decode(badStatus, sizeof(badStatus), state) ==
           nav_proto::DecodeError::INVALID_STATUS);

    uint8_t badManeuver[nav_proto::kHeaderSize]{};
    badManeuver[0] = 1;
    badManeuver[3] = 17;
    assert(nav_proto::decode(badManeuver, sizeof(badManeuver), state) ==
           nav_proto::DecodeError::INVALID_MANEUVER);

    uint8_t badStreetLen[nav_proto::kHeaderSize + 3]{};
    badStreetLen[0] = 1;
    badStreetLen[13] = 2;
    assert(nav_proto::decode(badStreetLen, sizeof(badStreetLen), state) ==
           nav_proto::DecodeError::STREET_LENGTH_MISMATCH);
}

void testDecodeSanitizesControlCharsAndUtf8() {
    uint8_t frame[nav_proto::kMaxFrameSize]{};
    assert(nav_proto::encodeIdleFrame(frame, sizeof(frame)) == nav_proto::kHeaderSize);

    // Street: "A\nB\x7FC" + C1 U+0085 (0xC2 0x85) + valid "é" (0xC3 0xA9) +
    //         overlong E0 80 AF + surrogate ED A0 80 + truncated F0 9F + "Z"
    const uint8_t streetBytes[] = {
        'A', '\n', 'B', 0x7F, 'C',
        0xC2, 0x85,
        0xC3, 0xA9,
        0xE0, 0x80, 0xAF,
        0xED, 0xA0, 0x80,
        0xF0, 0x9F,
        'Z'
    };
    frame[13] = static_cast<uint8_t>(sizeof(streetBytes));
    std::memcpy(frame + nav_proto::kHeaderSize, streetBytes, sizeof(streetBytes));

    nav_proto::NavState state{};
    const auto err =
        nav_proto::decode(frame, nav_proto::kHeaderSize + sizeof(streetBytes), state);
    assert(err == nav_proto::DecodeError::OK);

    // Expected: "A B C \xC3\xA9????????Z" (8 '?' for the 8 malformed bytes)
    const char expected[] = "A B C \xC3\xA9????????Z";
    assert(state.street_len == std::strlen(expected));
    assert(std::strcmp(state.street, expected) == 0);

    // Valid 3-byte (€) and 4-byte (🚗) UTF-8 preserved at max 60-byte boundary.
    const uint8_t validUtf8[] = {
        0xE2, 0x82, 0xAC, // €
        0xF0, 0x9F, 0x9A, 0x97 // 🚗
    };
    frame[13] = sizeof(validUtf8);
    std::memcpy(frame + nav_proto::kHeaderSize, validUtf8, sizeof(validUtf8));
    assert(nav_proto::decode(frame, nav_proto::kHeaderSize + sizeof(validUtf8), state) ==
           nav_proto::DecodeError::OK);
    assert(state.street_len == sizeof(validUtf8));
    assert(std::memcmp(state.street, validUtf8, sizeof(validUtf8)) == 0);
}

} // namespace

int main() {
    testDecodeValidReferenceVectorAndStreet();
    testDecodeRejectsInvalidInputsAndBounds();
    testDecodeSanitizesControlCharsAndUtf8();

    std::printf("All nav_protocol host tests passed (3/3).\n");
    return 0;
}
