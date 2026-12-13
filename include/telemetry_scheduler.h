#pragma once

#include <cstdint>

#include "ble_config.h"
#include "telemetry_protocol.h"

namespace telemetry_sched {

struct ValueChange {
    bool value_changed{false};
    bool batt_pct_changed{false};
};

struct DispatchStatus {
    bool notified_telemetry{false};
    bool notified_battery{false};
    bool deferred{false};
};

struct NotifyCallbacks {
    using TelemetryFn = bool (*)(const telemetry_proto::TelemetryState& state, void* ctx);
    using BatteryFn = bool (*)(uint8_t battPct, void* ctx);

    TelemetryFn send_telemetry{nullptr};
    BatteryFn send_battery{nullptr};
    void* ctx{nullptr};
};

/**
 * @brief Pure C++ state machine for telemetry notification pending, retry, and rate limiting.
 *
 * Separates the latest target state (written to GATT attributes immediately for READ)
 * from the last accepted state (updated only when a notify attempt returns true) and
 * the last attempt timestamp (used to enforce the 1 Hz rate limit between attempts).
 */
class TelemetryScheduler {
public:
    explicit TelemetryScheduler(
        uint32_t minNotifyIntervalMs = ble_cfg::kTelemetryMinNotifyIntervalMs);

    void reset(const telemetry_proto::TelemetryState& initialTelemetry =
                   telemetry_proto::TelemetryState{});
    void onAllPeersDisconnected();

    ValueChange setTelemetry(const telemetry_proto::TelemetryState& next);

    DispatchStatus dispatch(uint32_t nowMs,
                            uint8_t connectedCount,
                            uint8_t telemetrySubCount,
                            uint8_t batterySubCount,
                            const NotifyCallbacks& callbacks);

    const telemetry_proto::TelemetryState& current() const { return current_; }
    const telemetry_proto::TelemetryState& lastAcceptedTelemetry() const {
        return lastAcceptedTel_;
    }
    uint8_t lastAcceptedBatteryPct() const { return lastAcceptedBattPct_; }

    bool hasAttempted() const { return hasAttempted_; }
    uint32_t lastAttemptMs() const { return lastAttemptMs_; }

    bool hasPendingTelemetry() const { return current_ != lastAcceptedTel_; }
    bool hasPendingBattery() const { return current_.batt_pct != lastAcceptedBattPct_; }
    bool hasPending() const { return hasPendingTelemetry() || hasPendingBattery(); }
    bool hasDeliverablePending(uint8_t telemetrySubCount, uint8_t batterySubCount) const;

    uint32_t minNotifyIntervalMs() const { return minNotifyIntervalMs_; }

private:
    static telemetry_proto::TelemetryState normalize(const telemetry_proto::TelemetryState& state);

    uint32_t minNotifyIntervalMs_;
    telemetry_proto::TelemetryState current_{};
    telemetry_proto::TelemetryState lastAcceptedTel_{};
    uint8_t lastAcceptedBattPct_{0};
    uint32_t lastAttemptMs_{0};
    bool hasAttempted_{false};
};

} // namespace telemetry_sched
