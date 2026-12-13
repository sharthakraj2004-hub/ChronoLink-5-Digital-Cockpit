#include "telemetry_scheduler.h"

namespace telemetry_sched {

TelemetryScheduler::TelemetryScheduler(uint32_t minNotifyIntervalMs)
    : minNotifyIntervalMs_(minNotifyIntervalMs) {
    reset(telemetry_proto::TelemetryState{});
}

telemetry_proto::TelemetryState TelemetryScheduler::normalize(
    const telemetry_proto::TelemetryState& state) {
    telemetry_proto::TelemetryState normalized = state;
    normalized.batt_pct = telemetry_proto::clampPercent(normalized.batt_pct);
    normalized.fuel_pct = telemetry_proto::clampPercent(normalized.fuel_pct);
    normalized.rsv = 0;
    return normalized;
}

void TelemetryScheduler::reset(const telemetry_proto::TelemetryState& initialTelemetry) {
    current_ = normalize(initialTelemetry);
    lastAcceptedTel_ = current_;
    lastAcceptedBattPct_ = current_.batt_pct;
    lastAttemptMs_ = 0;
    hasAttempted_ = false;
}

ValueChange TelemetryScheduler::setTelemetry(const telemetry_proto::TelemetryState& next) {
    const telemetry_proto::TelemetryState normalized = normalize(next);
    ValueChange change{};
    if (normalized != current_) {
        change.value_changed = true;
        change.batt_pct_changed = (normalized.batt_pct != current_.batt_pct);
        current_ = normalized;
    }
    return change;
}

bool TelemetryScheduler::hasDeliverablePending(uint8_t telemetrySubCount,
                                               uint8_t batterySubCount) const {
    return (hasPendingTelemetry() && telemetrySubCount > 0) ||
           (hasPendingBattery() && batterySubCount > 0);
}

void TelemetryScheduler::onAllPeersDisconnected() {
    lastAcceptedTel_ = current_;
    lastAcceptedBattPct_ = current_.batt_pct;
    hasAttempted_ = false;
    lastAttemptMs_ = 0;
}

DispatchStatus TelemetryScheduler::dispatch(uint32_t nowMs,
                                            uint8_t connectedCount,
                                            uint8_t telemetrySubCount,
                                            uint8_t batterySubCount,
                                            const NotifyCallbacks& callbacks) {
    DispatchStatus status{};
    if (connectedCount == 0) {
        onAllPeersDisconnected();
        return status;
    }

    if (!hasPending()) {
        return status;
    }

    const bool wantTel = hasPendingTelemetry() && (telemetrySubCount > 0);
    const bool wantBatt = hasPendingBattery() && (batterySubCount > 0);
    if (!wantTel && !wantBatt) {
        return status;
    }

    if (hasAttempted_ &&
        static_cast<uint32_t>(nowMs - lastAttemptMs_) < minNotifyIntervalMs_) {
        status.deferred = true;
        return status;
    }

    bool attempted = false;
    if (wantTel && callbacks.send_telemetry != nullptr) {
        attempted = true;
        if (callbacks.send_telemetry(current_, callbacks.ctx)) {
            lastAcceptedTel_ = current_;
            status.notified_telemetry = true;
        }
    }

    if (wantBatt && callbacks.send_battery != nullptr) {
        attempted = true;
        if (callbacks.send_battery(current_.batt_pct, callbacks.ctx)) {
            lastAcceptedBattPct_ = current_.batt_pct;
            status.notified_battery = true;
        }
    }

    if (attempted) {
        hasAttempted_ = true;
        lastAttemptMs_ = nowMs;
    }

    status.deferred = hasDeliverablePending(telemetrySubCount, batterySubCount);

    return status;
}

} // namespace telemetry_sched
