#pragma once

#include <cstdint>
#include "nav_protocol.h"
#include "telemetry_protocol.h"

namespace ble_nav {

enum class LinkEventType : uint8_t {
    CONNECTED = 0,
    DISCONNECTED,
    MTU_UPDATED
};

enum class TelemetryCharId : uint8_t {
    CLUSTER_TELEMETRY = 0,
    BATTERY_LEVEL
};

struct LinkEvent {
    LinkEventType type{LinkEventType::CONNECTED};
    uint16_t handle{0};
    uint16_t mtu{23};
    uint16_t conn_interval{0};
    int reason{0};
    char addr[18]{};
};

struct NavErrorEvent {
    nav_proto::DecodeError error{nav_proto::DecodeError::OK};
    uint16_t len{0};
};

struct SubscribeEvent {
    TelemetryCharId target{TelemetryCharId::CLUSTER_TELEMETRY};
    uint16_t handle{0};
    uint16_t sub_value{0};
};

struct TelemetryNotifyStatus {
    bool value_changed{false};
    bool notified_telemetry{false};
    bool notified_battery{false};
    bool deferred{false};
};

// 6-byte App Control & Phone Alert state written by Android companion app
struct AppControlState {
    uint8_t version{1};
    bool abs_active{false};
    bool highbeam_active{false};
    bool theme_auto_mode{true};
    bool dark_mode{true};
    bool call_ringing{false};
    int8_t turn_dir{0};       // -1 = Left, 0 = Off, 1 = Right, 2 = Hazard
    uint8_t drive_mode{0xFF}; // 0 = ECO, 1 = NORM, 2 = SPRT, 0xFF = unchanged
    uint16_t call_count{0};
    uint16_t message_count{0};
};

bool init(const telemetry_proto::TelemetryState& initialTelemetry = telemetry_proto::TelemetryState{});
bool pollNavUpdate(nav_proto::NavState& out);
bool pollAppControlUpdate(AppControlState& out);
bool pollLinkEvent(LinkEvent& out);
bool pollNavError(NavErrorEvent& out);
bool pollSubscribeEvent(SubscribeEvent& out);

TelemetryNotifyStatus updateTelemetry(const telemetry_proto::TelemetryState& next, uint32_t nowMs);
TelemetryNotifyStatus tickTelemetry(uint32_t nowMs);

const telemetry_proto::TelemetryState& currentTelemetry();
uint8_t connectedCount();
bool isAdvertising();
uint32_t rxValidCount();
uint32_t rxErrorCount();
uint32_t txNotifyCount();

} // namespace ble_nav
