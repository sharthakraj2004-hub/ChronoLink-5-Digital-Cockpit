#include "nav_protocol.h"

#include <cstring>

namespace nav_proto {

DecodeError decode(const uint8_t* data, size_t len, NavState& out) {
    if (data == nullptr) {
        return DecodeError::NULL_BUFFER;
    }
    if (len < kHeaderSize || len > kMaxFrameSize) {
        return DecodeError::INVALID_LENGTH;
    }
    if (data[0] != kProtocolVersion) {
        return DecodeError::UNSUPPORTED_VERSION;
    }
    if (data[2] > static_cast<uint8_t>(NavStatus::ARRIVED)) {
        return DecodeError::INVALID_STATUS;
    }
    if (data[3] > static_cast<uint8_t>(NavManeuver::ARRIVE)) {
        return DecodeError::INVALID_MANEUVER;
    }

    const uint8_t streetLen = data[13];
    if (streetLen > kMaxStreetLen || (kHeaderSize + static_cast<size_t>(streetLen)) != len) {
        return DecodeError::STREET_LENGTH_MISMATCH;
    }

    out.version = data[0];
    out.seq = data[1];
    out.status = static_cast<NavStatus>(data[2]);
    out.maneuver = static_cast<NavManeuver>(data[3]);
    out.roundabout_exit = data[4];
    out.dist_to_turn_m = static_cast<uint32_t>(data[5]) |
                         (static_cast<uint32_t>(data[6]) << 8) |
                         (static_cast<uint32_t>(data[7]) << 16) |
                         (static_cast<uint32_t>(data[8]) << 24);
    out.eta_min = static_cast<uint16_t>(data[9]) |
                  (static_cast<uint16_t>(data[10]) << 8);
    out.rem_dist_100m = static_cast<uint16_t>(data[11]) |
                        (static_cast<uint16_t>(data[12]) << 8);
    std::memset(out.street, 0, sizeof(out.street));

    // Sanitize C0/C1 control bytes and replace malformed UTF-8 sequences so UI tasks get clean UTF-8.
    uint8_t i = 0;
    uint8_t outLen = 0;
    while (i < streetLen) {
        const uint8_t b0 = data[kHeaderSize + i];
        if (b0 < 0x80U) {
            out.street[outLen++] = (b0 < 0x20U || b0 == 0x7FU) ? ' ' : static_cast<char>(b0);
            ++i;
            continue;
        }

        auto isCont = [](uint8_t b) { return (b & 0xC0U) == 0x80U; };
        uint8_t seqLen = 0;
        bool isC1Control = false;
        if (b0 >= 0xC2U && b0 <= 0xDFU && i + 1 < streetLen) {
            const uint8_t b1 = data[kHeaderSize + i + 1];
            if (isCont(b1)) {
                seqLen = 2;
                isC1Control = (b0 == 0xC2U && b1 >= 0x80U && b1 <= 0x9FU);
            }
        } else if (b0 >= 0xE0U && b0 <= 0xEFU && i + 2 < streetLen) {
            const uint8_t b1 = data[kHeaderSize + i + 1];
            const uint8_t b2 = data[kHeaderSize + i + 2];
            const bool validE0 = (b0 != 0xE0U) || (b1 >= 0xA0U);
            const bool validED = (b0 != 0xEDU) || (b1 <= 0x9FU);
            if (isCont(b1) && isCont(b2) && validE0 && validED) {
                seqLen = 3;
            }
        } else if (b0 >= 0xF0U && b0 <= 0xF4U && i + 3 < streetLen) {
            const uint8_t b1 = data[kHeaderSize + i + 1];
            const uint8_t b2 = data[kHeaderSize + i + 2];
            const uint8_t b3 = data[kHeaderSize + i + 3];
            const bool validF0 = (b0 != 0xF0U) || (b1 >= 0x90U);
            const bool validF4 = (b0 != 0xF4U) || (b1 <= 0x8FU);
            if (isCont(b1) && isCont(b2) && isCont(b3) && validF0 && validF4) {
                seqLen = 4;
            }
        }

        if (isC1Control) {
            out.street[outLen++] = ' ';
            i = static_cast<uint8_t>(i + seqLen);
        } else if (seqLen > 0) {
            for (uint8_t k = 0; k < seqLen; ++k) {
                out.street[outLen + k] = static_cast<char>(data[kHeaderSize + i + k]);
            }
            outLen = static_cast<uint8_t>(outLen + seqLen);
            i = static_cast<uint8_t>(i + seqLen);
        } else {
            out.street[outLen++] = '?';
            ++i;
        }
    }
    out.street_len = outLen;
    out.street[outLen] = '\0';
    return DecodeError::OK;
}

size_t encodeIdleFrame(uint8_t* buf, size_t bufLen) {
    if (buf == nullptr || bufLen < kHeaderSize) {
        return 0;
    }
    std::memset(buf, 0, kHeaderSize);
    buf[0] = kProtocolVersion;
    return kHeaderSize;
}

const char* statusName(NavStatus status) {
    switch (status) {
        case NavStatus::IDLE:       return "IDLE";
        case NavStatus::NAVIGATING: return "NAVIGATING";
        case NavStatus::REROUTING:  return "REROUTING";
        case NavStatus::ARRIVED:    return "ARRIVED";
        default:                    return "UNKNOWN";
    }
}

const char* maneuverName(NavManeuver maneuver) {
    switch (maneuver) {
        case NavManeuver::NONE:         return "NONE";
        case NavManeuver::STRAIGHT:     return "STRAIGHT";
        case NavManeuver::SLIGHT_LEFT:  return "SLIGHT_LEFT";
        case NavManeuver::LEFT:         return "LEFT";
        case NavManeuver::SHARP_LEFT:   return "SHARP_LEFT";
        case NavManeuver::SLIGHT_RIGHT: return "SLIGHT_RIGHT";
        case NavManeuver::RIGHT:        return "RIGHT";
        case NavManeuver::SHARP_RIGHT:  return "SHARP_RIGHT";
        case NavManeuver::UTURN_LEFT:   return "UTURN_LEFT";
        case NavManeuver::UTURN_RIGHT:  return "UTURN_RIGHT";
        case NavManeuver::ROUNDABOUT:   return "ROUNDABOUT";
        case NavManeuver::MERGE:        return "MERGE";
        case NavManeuver::KEEP_LEFT:    return "KEEP_LEFT";
        case NavManeuver::KEEP_RIGHT:   return "KEEP_RIGHT";
        case NavManeuver::EXIT_LEFT:    return "EXIT_LEFT";
        case NavManeuver::EXIT_RIGHT:   return "EXIT_RIGHT";
        case NavManeuver::ARRIVE:       return "ARRIVE";
        default:                        return "UNKNOWN";
    }
}

const char* errorName(DecodeError err) {
    switch (err) {
        case DecodeError::OK:                     return "OK";
        case DecodeError::NULL_BUFFER:            return "NULL_BUFFER";
        case DecodeError::INVALID_LENGTH:         return "INVALID_LENGTH";
        case DecodeError::UNSUPPORTED_VERSION:    return "UNSUPPORTED_VERSION";
        case DecodeError::INVALID_STATUS:         return "INVALID_STATUS";
        case DecodeError::INVALID_MANEUVER:       return "INVALID_MANEUVER";
        case DecodeError::STREET_LENGTH_MISMATCH: return "STREET_LENGTH_MISMATCH";
        default:                                  return "UNKNOWN";
    }
}

} // namespace nav_proto
