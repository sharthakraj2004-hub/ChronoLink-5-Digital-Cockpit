#include "ble_nav_service.h"

#include <NimBLEDevice.h>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/task.h>

#include "ble_config.h"
#include "telemetry_scheduler.h"

namespace ble_nav {
namespace {

constexpr size_t kMaxSubscribedPeers = 1;
constexpr size_t kAppCtrlFrameSize = 6;

struct SubPeerList {
    uint16_t handles[kMaxSubscribedPeers]{};
    uint8_t count{0};
};

NimBLEServer* g_server = nullptr;
NimBLECharacteristic* g_navChar = nullptr;
NimBLECharacteristic* g_telemetryChar = nullptr;
NimBLECharacteristic* g_appCtrlChar = nullptr;
NimBLECharacteristic* g_battLevelChar = nullptr;

QueueHandle_t g_navQueue = nullptr;
QueueHandle_t g_appCtrlQueue = nullptr;
QueueHandle_t g_errQueue = nullptr;
QueueHandle_t g_linkQueue = nullptr;
QueueHandle_t g_subQueue = nullptr;

std::atomic<uint32_t> g_rxValidCount{0};
std::atomic<uint32_t> g_rxErrorCount{0};
std::atomic<uint32_t> g_zeroPeerEpoch{0};
uint32_t g_txNotifyCount = 0;
uint32_t g_lastHandledZeroPeerEpoch = 0;

uint8_t g_lastValidNavRaw[nav_proto::kMaxFrameSize]{};
size_t g_lastValidNavLen = 0;

portMUX_TYPE g_subMux = portMUX_INITIALIZER_UNLOCKED;
SubPeerList g_telemetrySubs{};
SubPeerList g_battSubs{};

telemetry_sched::TelemetryScheduler g_scheduler{};

void resetLastValidNavRawToIdle() {
    g_lastValidNavLen =
        nav_proto::encodeIdleFrame(g_lastValidNavRaw, sizeof(g_lastValidNavRaw));
}

void cleanupInitFailure() {
    if (g_navQueue != nullptr) { vQueueDelete(g_navQueue); g_navQueue = nullptr; }
    if (g_appCtrlQueue != nullptr) { vQueueDelete(g_appCtrlQueue); g_appCtrlQueue = nullptr; }
    if (g_errQueue != nullptr) { vQueueDelete(g_errQueue); g_errQueue = nullptr; }
    if (g_linkQueue != nullptr) { vQueueDelete(g_linkQueue); g_linkQueue = nullptr; }
    if (g_subQueue != nullptr) { vQueueDelete(g_subQueue); g_subQueue = nullptr; }
    g_server = nullptr;
    g_navChar = nullptr;
    g_telemetryChar = nullptr;
    g_appCtrlChar = nullptr;
    g_battLevelChar = nullptr;
}

void syncZeroPeerEpoch() {
    const uint32_t epoch = g_zeroPeerEpoch.load(std::memory_order_acquire);
    if (epoch != g_lastHandledZeroPeerEpoch) {
        g_lastHandledZeroPeerEpoch = epoch;
        g_scheduler.onAllPeersDisconnected();
    }
}

void setPeerSubscribedLocked(SubPeerList& list, uint16_t handle, bool enabled) {
    for (uint8_t i = 0; i < list.count; ++i) {
        if (list.handles[i] == handle) {
            if (!enabled) {
                list.handles[i] = list.handles[list.count - 1];
                --list.count;
            }
            return;
        }
    }
    if (enabled && list.count < kMaxSubscribedPeers) {
        list.handles[list.count++] = handle;
    }
}

void removePeerFromAllSubs(uint16_t handle) {
    taskENTER_CRITICAL(&g_subMux);
    setPeerSubscribedLocked(g_telemetrySubs, handle, false);
    setPeerSubscribedLocked(g_battSubs, handle, false);
    taskEXIT_CRITICAL(&g_subMux);
}

void snapshotSubscriptions(SubPeerList& outTel, SubPeerList& outBatt) {
    taskENTER_CRITICAL(&g_subMux);
    outTel = g_telemetrySubs;
    outBatt = g_battSubs;
    taskEXIT_CRITICAL(&g_subMux);
}

void pushLinkEvent(LinkEventType type,
                   const NimBLEConnInfo& connInfo,
                   int reason = 0,
                   uint16_t mtuOverride = 0) {
    if (g_linkQueue == nullptr) return;
    LinkEvent evt{};
    evt.type = type;
    evt.handle = connInfo.getConnHandle();
    evt.mtu = (mtuOverride != 0) ? mtuOverride : connInfo.getMTU();
    evt.conn_interval = connInfo.getConnInterval();
    evt.reason = reason;
    std::snprintf(evt.addr, sizeof(evt.addr), "%s", connInfo.getAddress().toString().c_str());
    xQueueSend(g_linkQueue, &evt, 0);
}

class ClusterServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        (void)pServer;
        pushLinkEvent(LinkEventType::CONNECTED, connInfo);
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        removePeerFromAllSubs(connInfo.getConnHandle());
        const uint8_t remainingPeers = (pServer != nullptr) ? pServer->getConnectedCount() : 0;
        if (remainingPeers == 0) {
            resetLastValidNavRawToIdle();
            if (g_navChar != nullptr) {
                g_navChar->setValue(g_lastValidNavRaw, g_lastValidNavLen);
            }
            if (g_navQueue != nullptr) {
                const nav_proto::NavState idleNav{};
                xQueueOverwrite(g_navQueue, &idleNav);
            }
            if (g_appCtrlQueue != nullptr) {
                const AppControlState defaultCtrl{};
                xQueueOverwrite(g_appCtrlQueue, &defaultCtrl);
            }
            g_zeroPeerEpoch.fetch_add(1, std::memory_order_release);
        }
        pushLinkEvent(LinkEventType::DISCONNECTED, connInfo, reason);
        if (remainingPeers == 0) {
            NimBLEDevice::startAdvertising();
        }
    }

    void onMTUChange(uint16_t MTU, NimBLEConnInfo& connInfo) override {
        pushLinkEvent(LinkEventType::MTU_UPDATED, connInfo, 0, MTU);
    }
};

class NavFrameCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override {
        (void)connInfo;
        const NimBLEAttValue val = pCharacteristic->getValue();
        nav_proto::NavState frame{};
        const nav_proto::DecodeError err = nav_proto::decode(val.data(), val.size(), frame);

        if (err == nav_proto::DecodeError::OK) {
            if (val.size() <= sizeof(g_lastValidNavRaw)) {
                std::memcpy(g_lastValidNavRaw, val.data(), val.size());
                g_lastValidNavLen = val.size();
            }
            g_rxValidCount.fetch_add(1, std::memory_order_relaxed);
            if (g_navQueue != nullptr) {
                xQueueOverwrite(g_navQueue, &frame);
            }
            return;
        }

        pCharacteristic->setValue(g_lastValidNavRaw, g_lastValidNavLen);
        g_rxErrorCount.fetch_add(1, std::memory_order_relaxed);
        if (g_errQueue != nullptr) {
            NavErrorEvent errEvt{};
            errEvt.error = err;
            errEvt.len = static_cast<uint16_t>(val.size());
            xQueueOverwrite(g_errQueue, &errEvt);
        }
    }
};

class AppControlCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override {
        (void)connInfo;
        const NimBLEAttValue val = pCharacteristic->getValue();
        if (val.size() < kAppCtrlFrameSize || val[0] != 1U) {
            g_rxErrorCount.fetch_add(1, std::memory_order_relaxed);
            return;
        }

        AppControlState ctrl{};
        ctrl.version = val[0];
        const uint8_t flags = val[1];
        ctrl.abs_active      = (flags & (1U << 0)) != 0U;
        ctrl.highbeam_active = (flags & (1U << 1)) != 0U;
        ctrl.theme_auto_mode = (flags & (1U << 2)) != 0U;
        ctrl.dark_mode       = (flags & (1U << 3)) != 0U;
        ctrl.call_ringing    = (flags & (1U << 4)) != 0U;

        // Wire turn encoding: 0=Off, 1=Left(-1), 2=Right(1), 3=Hazard(2)
        switch (val[2]) {
            case 1U:  ctrl.turn_dir = -1; break;
            case 2U:  ctrl.turn_dir =  1; break;
            case 3U:  ctrl.turn_dir =  2; break;
            default:  ctrl.turn_dir =  0; break;
        }

        ctrl.drive_mode    = val[3];
        ctrl.call_count    = val[4];
        ctrl.message_count = val[5];

        g_rxValidCount.fetch_add(1, std::memory_order_relaxed);
        if (g_appCtrlQueue != nullptr) {
            xQueueOverwrite(g_appCtrlQueue, &ctrl);
        }
    }
};

class TelemetryCharCallbacks : public NimBLECharacteristicCallbacks {
    void onSubscribe(NimBLECharacteristic* pCharacteristic,
                     NimBLEConnInfo& connInfo,
                     uint16_t subValue) override {
        const bool notifyEnabled = (subValue & 0x01U) != 0;
        const bool isBattery = (pCharacteristic == g_battLevelChar);
        taskENTER_CRITICAL(&g_subMux);
        setPeerSubscribedLocked(isBattery ? g_battSubs : g_telemetrySubs,
                                connInfo.getConnHandle(),
                                notifyEnabled);
        taskEXIT_CRITICAL(&g_subMux);

        if (g_subQueue == nullptr) return;
        SubscribeEvent evt{};
        evt.target = isBattery ? TelemetryCharId::BATTERY_LEVEL
                               : TelemetryCharId::CLUSTER_TELEMETRY;
        evt.handle = connInfo.getConnHandle();
        evt.sub_value = subValue;
        xQueueSend(g_subQueue, &evt, 0);
    }
};

ClusterServerCallbacks g_serverCallbacks;
NavFrameCallbacks g_navCharCallbacks;
AppControlCallbacks g_appCtrlCallbacks;
TelemetryCharCallbacks g_telemetryCharCallbacks;

void writeTelemetryAttributes(const telemetry_proto::TelemetryState& state, bool updateBattery) {
    if (g_telemetryChar != nullptr) {
        uint8_t frame[telemetry_proto::kFrameSize]{};
        const size_t len = telemetry_proto::encode(state, frame, sizeof(frame));
        g_telemetryChar->setValue(frame, len);
    }
    if (updateBattery && g_battLevelChar != nullptr) {
        const uint8_t battPct = telemetry_proto::clampPercent(state.batt_pct);
        g_battLevelChar->setValue(&battPct, 1);
    }
}

struct NimbleNotifyContext {
    const SubPeerList& telSubs;
    const SubPeerList& battSubs;
};

bool notifyTelemetryCallback(const telemetry_proto::TelemetryState& state, void* ctx) {
    auto* notifyCtx = static_cast<NimbleNotifyContext*>(ctx);
    if (notifyCtx == nullptr || g_telemetryChar == nullptr || notifyCtx->telSubs.count == 0) {
        return false;
    }

    uint8_t frame[telemetry_proto::kFrameSize]{};
    const size_t len = telemetry_proto::encode(state, frame, sizeof(frame));
    bool anyAccepted = false;
    for (uint8_t i = 0; i < notifyCtx->telSubs.count; ++i) {
        if (g_telemetryChar->notify(frame, len, notifyCtx->telSubs.handles[i])) {
            anyAccepted = true;
            ++g_txNotifyCount;
        }
    }
    return anyAccepted;
}

bool notifyBatteryCallback(uint8_t battPct, void* ctx) {
    auto* notifyCtx = static_cast<NimbleNotifyContext*>(ctx);
    if (notifyCtx == nullptr || g_battLevelChar == nullptr || notifyCtx->battSubs.count == 0) {
        return false;
    }

    const uint8_t clamped = telemetry_proto::clampPercent(battPct);
    bool anyAccepted = false;
    for (uint8_t i = 0; i < notifyCtx->battSubs.count; ++i) {
        if (g_battLevelChar->notify(&clamped, 1, notifyCtx->battSubs.handles[i])) {
            anyAccepted = true;
            ++g_txNotifyCount;
        }
    }
    return anyAccepted;
}

TelemetryNotifyStatus dispatchTelemetry(uint32_t nowMs) {
    TelemetryNotifyStatus status{};
    const uint8_t peers = connectedCount();
    SubPeerList telSubs{};
    SubPeerList battSubs{};
    if (peers > 0) {
        snapshotSubscriptions(telSubs, battSubs);
    }

    NimbleNotifyContext ctx{telSubs, battSubs};
    const telemetry_sched::NotifyCallbacks callbacks{
        &notifyTelemetryCallback,
        &notifyBatteryCallback,
        &ctx,
    };
    const telemetry_sched::DispatchStatus dStatus =
        g_scheduler.dispatch(nowMs, peers, telSubs.count, battSubs.count, callbacks);
    status.notified_telemetry = dStatus.notified_telemetry;
    status.notified_battery = dStatus.notified_battery;
    status.deferred = dStatus.deferred;
    return status;
}

} // namespace

bool init(const telemetry_proto::TelemetryState& initialTelemetry) {
    g_zeroPeerEpoch.store(0, std::memory_order_relaxed);
    g_lastHandledZeroPeerEpoch = 0;

    g_navQueue = xQueueCreate(1, sizeof(nav_proto::NavState));
    g_appCtrlQueue = xQueueCreate(1, sizeof(AppControlState));
    g_errQueue = xQueueCreate(1, sizeof(NavErrorEvent));
    g_linkQueue = xQueueCreate(8, sizeof(LinkEvent));
    g_subQueue = xQueueCreate(8, sizeof(SubscribeEvent));
    if (g_navQueue == nullptr || g_appCtrlQueue == nullptr || g_errQueue == nullptr ||
        g_linkQueue == nullptr || g_subQueue == nullptr) {
        cleanupInitFailure();
        return false;
    }

    if (!NimBLEDevice::init(ble_cfg::kDeviceName)) {
        cleanupInitFailure();
        return false;
    }
    NimBLEDevice::setMTU(ble_cfg::kPreferredMtu);

    g_server = NimBLEDevice::createServer();
    if (g_server == nullptr) {
        cleanupInitFailure();
        return false;
    }
    g_server->advertiseOnDisconnect(false);
    g_server->setCallbacks(&g_serverCallbacks, false);

    // 1. Custom Cluster Navigation, Telemetry & App Control Service
    NimBLEService* pClusterService = g_server->createService(ble_cfg::kClusterServiceUuid);
    if (pClusterService == nullptr) {
        cleanupInitFailure();
        return false;
    }

    g_navChar = pClusterService->createCharacteristic(
        ble_cfg::kNavFrameCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR,
        nav_proto::kMaxFrameSize);
    if (g_navChar == nullptr) {
        cleanupInitFailure();
        return false;
    }

    NimBLEDescriptor* pNavDesc = g_navChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pNavDesc != nullptr) pNavDesc->setValue("Nav Frame");

    resetLastValidNavRawToIdle();
    g_navChar->setValue(g_lastValidNavRaw, g_lastValidNavLen);
    g_navChar->setCallbacks(&g_navCharCallbacks);

    g_telemetryChar = pClusterService->createCharacteristic(
        ble_cfg::kTelemetryCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        telemetry_proto::kFrameSize);
    if (g_telemetryChar == nullptr) {
        cleanupInitFailure();
        return false;
    }

    NimBLEDescriptor* pTelDesc = g_telemetryChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pTelDesc != nullptr) pTelDesc->setValue("Cluster Telemetry");
    g_telemetryChar->setCallbacks(&g_telemetryCharCallbacks);

    // App Control & Phone Alerts characteristic (...0004)
    g_appCtrlChar = pClusterService->createCharacteristic(
        ble_cfg::kAppControlCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR,
        kAppCtrlFrameSize);
    if (g_appCtrlChar == nullptr) {
        cleanupInitFailure();
        return false;
    }

    NimBLEDescriptor* pCtrlDesc = g_appCtrlChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pCtrlDesc != nullptr) pCtrlDesc->setValue("App Control");
    const uint8_t defaultCtrlRaw[kAppCtrlFrameSize]{1, 0x0C, 0, 0xFF, 0, 0};
    g_appCtrlChar->setValue(defaultCtrlRaw, sizeof(defaultCtrlRaw));
    g_appCtrlChar->setCallbacks(&g_appCtrlCallbacks);

    // 2. Standard Bluetooth SIG Battery Service (0x180F / 0x2A19)
    NimBLEService* pBattService = g_server->createService(NimBLEUUID(ble_cfg::kBatteryServiceUuid16));
    if (pBattService == nullptr) {
        cleanupInitFailure();
        return false;
    }

    g_battLevelChar = pBattService->createCharacteristic(
        NimBLEUUID(ble_cfg::kBatteryLevelCharUuid16),
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        1);
    if (g_battLevelChar == nullptr) {
        cleanupInitFailure();
        return false;
    }

    NimBLE2904* pBatt2904 = g_battLevelChar->create2904();
    if (pBatt2904 != nullptr) {
        pBatt2904->setFormat(NimBLE2904::FORMAT_UINT8);
        pBatt2904->setUnit(0x27AD);
    }
    g_battLevelChar->setCallbacks(&g_telemetryCharCallbacks);

    g_scheduler.reset(initialTelemetry);
    writeTelemetryAttributes(g_scheduler.current(), true);

    if (!g_server->start()) {
        cleanupInitFailure();
        return false;
    }

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    if (pAdvertising == nullptr) {
        cleanupInitFailure();
        return false;
    }
    pAdvertising->enableScanResponse(true);
    if (!pAdvertising->addServiceUUID(ble_cfg::kClusterServiceUuid)) {
        cleanupInitFailure();
        return false;
    }
    if (!pAdvertising->addServiceUUID(NimBLEUUID(ble_cfg::kBatteryServiceUuid16))) {
        cleanupInitFailure();
        return false;
    }
    if (!pAdvertising->setName(ble_cfg::kDeviceName)) {
        cleanupInitFailure();
        return false;
    }
    if (!pAdvertising->start()) {
        cleanupInitFailure();
        return false;
    }
    return true;
}

bool pollNavUpdate(nav_proto::NavState& out) {
    return g_navQueue != nullptr && xQueueReceive(g_navQueue, &out, 0) == pdTRUE;
}

bool pollAppControlUpdate(AppControlState& out) {
    return g_appCtrlQueue != nullptr && xQueueReceive(g_appCtrlQueue, &out, 0) == pdTRUE;
}

bool pollLinkEvent(LinkEvent& out) {
    return g_linkQueue != nullptr && xQueueReceive(g_linkQueue, &out, 0) == pdTRUE;
}

bool pollNavError(NavErrorEvent& out) {
    return g_errQueue != nullptr && xQueueReceive(g_errQueue, &out, 0) == pdTRUE;
}

bool pollSubscribeEvent(SubscribeEvent& out) {
    return g_subQueue != nullptr && xQueueReceive(g_subQueue, &out, 0) == pdTRUE;
}

TelemetryNotifyStatus updateTelemetry(const telemetry_proto::TelemetryState& next, uint32_t nowMs) {
    syncZeroPeerEpoch();
    const telemetry_sched::ValueChange change = g_scheduler.setTelemetry(next);
    if (change.value_changed) {
        writeTelemetryAttributes(g_scheduler.current(), change.batt_pct_changed);
    }

    TelemetryNotifyStatus status = dispatchTelemetry(nowMs);
    status.value_changed = change.value_changed;
    return status;
}

TelemetryNotifyStatus tickTelemetry(uint32_t nowMs) {
    syncZeroPeerEpoch();
    if (!g_scheduler.hasPending() && !(connectedCount() == 0 && g_scheduler.hasAttempted())) {
        return TelemetryNotifyStatus{};
    }
    return dispatchTelemetry(nowMs);
}

const telemetry_proto::TelemetryState& currentTelemetry() {
    return g_scheduler.current();
}

uint8_t connectedCount() {
    return g_server != nullptr ? g_server->getConnectedCount() : 0;
}

bool isAdvertising() {
    NimBLEAdvertising* pAdv = NimBLEDevice::getAdvertising();
    return pAdv != nullptr && pAdv->isAdvertising();
}

uint32_t rxValidCount() {
    return g_rxValidCount.load(std::memory_order_relaxed);
}

uint32_t rxErrorCount() {
    return g_rxErrorCount.load(std::memory_order_relaxed);
}

uint32_t txNotifyCount() {
    return g_txNotifyCount;
}

} // namespace ble_nav
