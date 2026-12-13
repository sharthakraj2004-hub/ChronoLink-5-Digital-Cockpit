#pragma once

#include <cstddef>
#include <cstdint>

namespace nav_proto {

constexpr uint8_t kProtocolVersion = 1;
constexpr size_t kHeaderSize = 14;
constexpr size_t kMaxStreetLen = 60;
constexpr size_t kMaxFrameSize = kHeaderSize + kMaxStreetLen; // 74 bytes

enum class NavStatus : uint8_t {
    IDLE = 0,
    NAVIGATING = 1,
    REROUTING = 2,
    ARRIVED = 3
};

enum class NavManeuver : uint8_t {
    NONE = 0,
    STRAIGHT = 1,
    SLIGHT_LEFT = 2,
    LEFT = 3,
    SHARP_LEFT = 4,
    SLIGHT_RIGHT = 5,
    RIGHT = 6,
    SHARP_RIGHT = 7,
    UTURN_LEFT = 8,
    UTURN_RIGHT = 9,
    ROUNDABOUT = 10,
    MERGE = 11,
    KEEP_LEFT = 12,
    KEEP_RIGHT = 13,
    EXIT_LEFT = 14,
    EXIT_RIGHT = 15,
    ARRIVE = 16
};

enum class DecodeError : uint8_t {
    OK = 0,
    NULL_BUFFER,
    INVALID_LENGTH,
    UNSUPPORTED_VERSION,
    INVALID_STATUS,
    INVALID_MANEUVER,
    STREET_LENGTH_MISMATCH
};

/**
 * @brief Decoded Turn-by-Turn navigation snapshot consumed by display/serial tasks.
 *
 * Kept strictly POD (trivially copyable) for safe lock-free FreeRTOS queue handoff
 * between the NimBLE Core 0 task and the application/LVGL Core 1 loop.
 */
struct NavState {
    uint8_t version{kProtocolVersion};
    uint8_t seq{0};
    NavStatus status{NavStatus::IDLE};
    NavManeuver maneuver{NavManeuver::NONE};
    uint8_t roundabout_exit{0};
    uint32_t dist_to_turn_m{0};
    uint16_t eta_min{0};
    uint16_t rem_dist_100m{0}; // Remaining distance in 0.1 km units (e.g. 25 = 2.5 km)
    uint8_t street_len{0};
    char street[kMaxStreetLen + 1]{};
};

/**
 * @brief Validate and decode a packed little-endian Nav Frame payload (14..74 bytes).
 */
DecodeError decode(const uint8_t* data, size_t len, NavState& out);

/**
 * @brief Write the default 14-byte IDLE Nav Frame into buf (must be >= kHeaderSize bytes).
 * @return Number of bytes written (kHeaderSize), or 0 if buf is null/too small.
 */
size_t encodeIdleFrame(uint8_t* buf, size_t bufLen);

const char* statusName(NavStatus status);
const char* maneuverName(NavManeuver maneuver);
const char* errorName(DecodeError err);

} // namespace nav_proto
