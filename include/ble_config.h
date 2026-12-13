#pragma once

#include <cstdint>

namespace ble_cfg {

constexpr const char* kDeviceName = "Cluster-BLE";
constexpr uint16_t kPreferredMtu = 256;
constexpr uint32_t kHeartbeatIntervalMs = 5000;

// Custom 128-bit Cluster Navigation & Telemetry Service (UUIDv4 base).
constexpr const char* kClusterServiceUuid = "9f1c0001-6b3e-4d7a-9c21-8e5a7c000001";
constexpr const char* kNavFrameCharUuid   = "9f1c0001-6b3e-4d7a-9c21-8e5a7c000002";
constexpr const char* kTelemetryCharUuid  = "9f1c0001-6b3e-4d7a-9c21-8e5a7c000003";
constexpr const char* kAppControlCharUuid = "9f1c0001-6b3e-4d7a-9c21-8e5a7c000004";

// Standard Bluetooth SIG Battery Service (BAS).
constexpr uint16_t kBatteryServiceUuid16 = 0x180F;
constexpr uint16_t kBatteryLevelCharUuid16 = 0x2A19;

constexpr uint32_t kTelemetryMinNotifyIntervalMs = 1000;

} // namespace ble_cfg
