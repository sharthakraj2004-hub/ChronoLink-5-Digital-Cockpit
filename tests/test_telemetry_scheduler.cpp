#include "telemetry_scheduler.h"

#include <cassert>
#include <cstdint>
#include <cstdio>
#include <vector>

namespace {

struct FakeBleSink {
    bool nextTelResult{true};
    bool nextBattResult{true};
    int telCalls{0};
    int battCalls{0};
    std::vector<telemetry_proto::TelemetryState> telSent{};
    std::vector<uint8_t> battSent{};

    telemetry_sched::NotifyCallbacks callbacks() {
        return telemetry_sched::NotifyCallbacks{
            &onTelemetry,
            &onBattery,
            this,
        };
    }

    static bool onTelemetry(const telemetry_proto::TelemetryState& state, void* ctx) {
        auto* self = static_cast<FakeBleSink*>(ctx);
        ++self->telCalls;
        self->telSent.push_back(state);
        return self->nextTelResult;
    }

    static bool onBattery(uint8_t battPct, void* ctx) {
        auto* self = static_cast<FakeBleSink*>(ctx);
        ++self->battCalls;
        self->battSent.push_back(battPct);
        return self->nextBattResult;
    }
};

telemetry_proto::TelemetryState makeState(uint16_t battPct, uint16_t fuelPct) {
    telemetry_proto::TelemetryState state{};
    telemetry_proto::setBatteryPercent(state, battPct, true);
    telemetry_proto::setFuelPercent(state, fuelPct, true);
    return state;
}

void testResetAndNormalization() {
    telemetry_sched::TelemetryScheduler sched;
    telemetry_proto::TelemetryState raw{};
    raw.batt_mv = 12900;
    raw.batt_pct = 150;
    raw.fuel_mv = 4600;
    raw.fuel_pct = 120;
    raw.flags = telemetry_proto::kFlagSimulated;
    raw.rsv = 0xAA;

    sched.reset(raw);
    assert(sched.current().batt_pct == 100);
    assert(sched.current().fuel_pct == 100);
    assert(sched.current().rsv == 0);
    assert(sched.lastAcceptedTelemetry() == sched.current());
    assert(sched.lastAcceptedBatteryPct() == 100);
    assert(!sched.hasAttempted());
    assert(!sched.hasPending());

    const auto noChange = sched.setTelemetry(sched.current());
    assert(!noChange.value_changed);
    assert(!noChange.batt_pct_changed);
}

void testRejectedNotifyRetriesWithRateLimit() {
    telemetry_sched::TelemetryScheduler sched;
    const auto initial = makeState(85, 72);
    sched.reset(initial);

    const auto lowBatt = makeState(15, 72);
    const auto change = sched.setTelemetry(lowBatt);
    assert(change.value_changed);
    assert(change.batt_pct_changed);
    assert(sched.current() == lowBatt);
    assert(sched.hasPendingTelemetry());
    assert(sched.hasPendingBattery());

    FakeBleSink sink;
    sink.nextTelResult = false;
    sink.nextBattResult = false;

    // Attempt 1 at t=100 fails for both characteristics.
    const auto first = sched.dispatch(100, 1, 1, 1, sink.callbacks());
    assert(!first.notified_telemetry);
    assert(!first.notified_battery);
    assert(first.deferred);
    assert(sink.telCalls == 1);
    assert(sink.battCalls == 1);
    assert(sched.hasAttempted());
    assert(sched.lastAttemptMs() == 100);
    // Regression: last accepted state MUST NOT advance when notify() returns false.
    assert(sched.lastAcceptedTelemetry() == initial);
    assert(sched.lastAcceptedBatteryPct() == 85);
    assert(sched.hasPending());

    // Steady reading held before 1000 ms must not retry.
    const auto steadyChange = sched.setTelemetry(lowBatt);
    assert(!steadyChange.value_changed);
    for (uint32_t t : {115U, 500U, 1099U}) {
        const auto d = sched.dispatch(t, 1, 1, 1, sink.callbacks());
        assert(!d.notified_telemetry);
        assert(!d.notified_battery);
        assert(d.deferred);
        assert(sink.telCalls == 1);
        assert(sink.battCalls == 1);
        assert(sched.lastAttemptMs() == 100);
        assert(sched.hasPending());
    }

    // Call at exactly +1000 ms (t=1100) retries and still rejects.
    const auto retryFail = sched.dispatch(1100, 1, 1, 1, sink.callbacks());
    assert(!retryFail.notified_telemetry);
    assert(!retryFail.notified_battery);
    assert(retryFail.deferred);
    assert(sink.telCalls == 2);
    assert(sink.battCalls == 2);
    assert(sched.lastAttemptMs() == 1100);
    assert(sched.lastAcceptedTelemetry() == initial);
    assert(sched.lastAcceptedBatteryPct() == 85);
    assert(sched.hasPending());

    // Calls before next 1000 ms window (t=2099) do not retry.
    const auto beforeSecondRetry = sched.dispatch(2099, 1, 1, 1, sink.callbacks());
    assert(beforeSecondRetry.deferred);
    assert(sink.telCalls == 2);
    assert(sink.battCalls == 2);

    // Later attempt at t=2100 succeeds.
    sink.nextTelResult = true;
    sink.nextBattResult = true;
    const auto accepted = sched.dispatch(2100, 1, 1, 1, sink.callbacks());
    assert(accepted.notified_telemetry);
    assert(accepted.notified_battery);
    assert(!accepted.deferred);
    assert(sink.telCalls == 3);
    assert(sink.battCalls == 3);
    assert(sched.lastAttemptMs() == 2100);
    assert(sched.lastAcceptedTelemetry() == lowBatt);
    assert(sched.lastAcceptedBatteryPct() == 15);
    assert(!sched.hasPending());

    // Subsequent ticks do nothing.
    const auto idle = sched.dispatch(3500, 1, 1, 1, sink.callbacks());
    assert(!idle.notified_telemetry);
    assert(!idle.notified_battery);
    assert(!idle.deferred);
    assert(sink.telCalls == 3);
    assert(sink.battCalls == 3);
}

void testPartialCharacteristicAcceptance() {
    telemetry_sched::TelemetryScheduler sched;
    const auto initial = makeState(85, 72);
    sched.reset(initial);

    const auto next = makeState(30, 40);
    sched.setTelemetry(next);

    FakeBleSink sink;
    sink.nextTelResult = true;
    sink.nextBattResult = false;

    // Telemetry accepted, Battery rejected -> deferred remains true for remaining battery retry.
    const auto first = sched.dispatch(50, 1, 1, 1, sink.callbacks());
    assert(first.notified_telemetry);
    assert(!first.notified_battery);
    assert(first.deferred);
    assert(sched.lastAcceptedTelemetry() == next);
    assert(sched.lastAcceptedBatteryPct() == 85);
    assert(!sched.hasPendingTelemetry());
    assert(sched.hasPendingBattery());
    assert(sched.hasPending());

    // Rate-limited before 1050.
    const auto waitStatus = sched.dispatch(1049, 1, 1, 1, sink.callbacks());
    assert(waitStatus.deferred);
    assert(sink.telCalls == 1);
    assert(sink.battCalls == 1);

    // At 1050, ONLY battery is retried.
    sink.nextBattResult = true;
    const auto retryBatt = sched.dispatch(1050, 1, 1, 1, sink.callbacks());
    assert(!retryBatt.notified_telemetry);
    assert(retryBatt.notified_battery);
    assert(!retryBatt.deferred);
    assert(sink.telCalls == 1);
    assert(sink.battCalls == 2);
    assert(sched.lastAcceptedBatteryPct() == 30);
    assert(!sched.hasPending());
}

void testBattOnlySubscriberUnchangedBattDoesNotMarkTelemetryNotified() {
    telemetry_sched::TelemetryScheduler sched;
    const auto initial = makeState(85, 72);
    sched.reset(initial);

    // Only fuel changes; batt_pct remains 85%.
    const auto fuelDrop = makeState(85, 50);
    const auto change = sched.setTelemetry(fuelDrop);
    assert(change.value_changed);
    assert(!change.batt_pct_changed);

    FakeBleSink sink;
    // Peer is subscribed ONLY to Battery Level (telSubs=0, battSubs=1).
    const auto d1 = sched.dispatch(100, 1, 0, 1, sink.callbacks());
    assert(!d1.notified_telemetry);
    assert(!d1.notified_battery);
    assert(!d1.deferred);
    assert(sink.telCalls == 0);
    assert(sink.battCalls == 0);
    assert(!sched.hasAttempted());
    // Must NOT mark Cluster Telemetry as notified.
    assert(sched.lastAcceptedTelemetry() == initial);
    assert(sched.hasPendingTelemetry());
    assert(!sched.hasPendingBattery());
    assert(!sched.hasDeliverablePending(0, 1));

    // A battery change 100 ms later must not be blocked by the non-attempt above.
    const auto battDrop = makeState(84, 50);
    sched.setTelemetry(battDrop);
    const auto d2 = sched.dispatch(200, 1, 0, 1, sink.callbacks());
    assert(!d2.notified_telemetry);
    assert(d2.notified_battery);
    assert(sink.telCalls == 0);
    assert(sink.battCalls == 1);
    assert(sched.lastAcceptedBatteryPct() == 84);
    assert(sched.lastAcceptedTelemetry() == initial);
    assert(sched.hasPendingTelemetry());

    // When a peer later subscribes to Cluster Telemetry, it receives the pending update.
    assert(sched.hasDeliverablePending(1, 1));
    const auto d3 = sched.dispatch(1200, 1, 1, 1, sink.callbacks());
    assert(d3.notified_telemetry);
    assert(!d3.notified_battery);
    assert(sink.telCalls == 1);
    assert(sink.telSent.back() == battDrop);
    assert(sched.lastAcceptedTelemetry() == battDrop);
    assert(!sched.hasPending());
}

void testNoSubscriberAndDisconnectHandling() {
    telemetry_sched::TelemetryScheduler sched;
    const auto initial = makeState(85, 72);
    sched.reset(initial);

    const auto next = makeState(40, 35);
    sched.setTelemetry(next);

    FakeBleSink sink;
    // Connected peer with 0 subscribers: keeps pending, does not consume rate limit.
    const auto noSub = sched.dispatch(100, 1, 0, 0, sink.callbacks());
    assert(!noSub.notified_telemetry);
    assert(!noSub.notified_battery);
    assert(!noSub.deferred);
    assert(sink.telCalls == 0);
    assert(sink.battCalls == 0);
    assert(!sched.hasAttempted());
    assert(sched.hasPending());

    // Peer subscribes at t=150 -> sends immediately without waiting 1000 ms.
    sink.nextTelResult = false;
    sink.nextBattResult = false;
    const auto subAttempt = sched.dispatch(150, 1, 1, 1, sink.callbacks());
    assert(subAttempt.deferred);
    assert(sink.telCalls == 1);
    assert(sink.battCalls == 1);
    assert(sched.hasPending());

    // Peer disconnects -> clears pending and syncs baseline to current.
    const auto disconn = sched.dispatch(200, 0, 0, 0, sink.callbacks());
    assert(!disconn.notified_telemetry);
    assert(!disconn.notified_battery);
    assert(!disconn.deferred);
    assert(!sched.hasPending());
    assert(!sched.hasAttempted());
    assert(sched.lastAcceptedTelemetry() == next);
    assert(sched.lastAcceptedBatteryPct() == 40);
}

void testCoalescingAndRevertWhilePending() {
    telemetry_sched::TelemetryScheduler sched;
    const auto initial = makeState(85, 72);
    sched.reset(initial);

    FakeBleSink sink;
    // t=0 succeeds.
    sched.setTelemetry(makeState(80, 72));
    const auto d0 = sched.dispatch(0, 1, 1, 1, sink.callbacks());
    assert(d0.notified_telemetry);
    assert(d0.notified_battery);
    assert(sched.lastAttemptMs() == 0);

    // Rate-limited updates at t=200 and t=500 coalesce to latest value (75%).
    sched.setTelemetry(makeState(78, 72));
    assert(sched.dispatch(200, 1, 1, 1, sink.callbacks()).deferred);
    assert(sched.lastAttemptMs() == 0);

    const auto latest = makeState(75, 72);
    sched.setTelemetry(latest);
    assert(sched.dispatch(500, 1, 1, 1, sink.callbacks()).deferred);
    assert(sched.lastAttemptMs() == 0);

    const auto d1000 = sched.dispatch(1000, 1, 1, 1, sink.callbacks());
    assert(d1000.notified_telemetry);
    assert(d1000.notified_battery);
    assert(sink.telCalls == 2);
    assert(sink.telSent.back() == latest);
    assert(sink.battSent.back() == 75);

    // Reject at t=2000, then revert back to last accepted (75%) at t=2200 -> pending clears.
    sched.setTelemetry(makeState(70, 72));
    sink.nextTelResult = false;
    sink.nextBattResult = false;
    assert(sched.dispatch(2000, 1, 1, 1, sink.callbacks()).deferred);
    assert(sched.hasPending());

    sched.setTelemetry(latest);
    const auto reverted = sched.dispatch(2200, 1, 1, 1, sink.callbacks());
    assert(!reverted.deferred);
    assert(!sched.hasPending());
    assert(sched.dispatch(3000, 1, 1, 1, sink.callbacks()).deferred == false);
    assert(sink.telCalls == 3);
}

void testMillisWrapAround() {
    telemetry_sched::TelemetryScheduler sched;
    sched.reset(makeState(85, 72));

    sched.setTelemetry(makeState(20, 72));
    FakeBleSink sink;
    sink.nextTelResult = false;
    sink.nextBattResult = false;

    assert(sched.dispatch(0xFFFFFF00U, 1, 1, 1, sink.callbacks()).deferred);
    assert(sink.telCalls == 1);

    assert(sched.dispatch(0xFFFFFFF0U, 1, 1, 1, sink.callbacks()).deferred);
    assert(sink.telCalls == 1);

    assert(sched.dispatch(0x000002E7U, 1, 1, 1, sink.callbacks()).deferred);
    assert(sink.telCalls == 1);

    sink.nextTelResult = true;
    sink.nextBattResult = true;
    const auto wrappedOk = sched.dispatch(0x000002E8U, 1, 1, 1, sink.callbacks());
    assert(wrappedOk.notified_telemetry);
    assert(wrappedOk.notified_battery);
    assert(sink.telCalls == 2);
    assert(!sched.hasPending());
}

void testDisconnectWithoutPendingClearsRateLimit() {
    telemetry_sched::TelemetryScheduler sched;
    sched.reset(makeState(85, 72));

    FakeBleSink sink;
    sched.setTelemetry(makeState(80, 72));
    const auto first = sched.dispatch(1000, 1, 1, 1, sink.callbacks());
    assert(first.notified_telemetry);
    assert(first.notified_battery);
    assert(!sched.hasPending());
    assert(sched.hasAttempted());

    // Disconnect when there is NO pending telemetry must still clear rate-limit state.
    const auto disconn = sched.dispatch(1200, 0, 0, 0, sink.callbacks());
    assert(!disconn.notified_telemetry);
    assert(!disconn.notified_battery);
    assert(!disconn.deferred);
    assert(!sched.hasAttempted());
    assert(sched.lastAttemptMs() == 0);

    // Quick reconnect within 1000 ms notifies immediately on new change.
    sched.setTelemetry(makeState(79, 72));
    const auto reconn = sched.dispatch(1300, 1, 1, 1, sink.callbacks());
    assert(reconn.notified_telemetry);
    assert(reconn.notified_battery);
    assert(!reconn.deferred);
    assert(sink.telCalls == 2);
}

} // namespace

int main() {
    testResetAndNormalization();
    testRejectedNotifyRetriesWithRateLimit();
    testPartialCharacteristicAcceptance();
    testBattOnlySubscriberUnchangedBattDoesNotMarkTelemetryNotified();
    testNoSubscriberAndDisconnectHandling();
    testCoalescingAndRevertWhilePending();
    testMillisWrapAround();
    testDisconnectWithoutPendingClearsRateLimit();

    std::printf("All telemetry_scheduler host tests passed (8/8).\n");
    return 0;
}
