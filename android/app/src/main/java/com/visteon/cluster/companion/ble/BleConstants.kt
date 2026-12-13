package com.visteon.cluster.companion.ble

import java.util.UUID

object BleConstants {
    const val DEVICE_NAME = "Cluster-BLE"
    const val PREFERRED_MTU = 256
    const val SCAN_TIMEOUT_MS = 12_000L
    const val CONNECT_TIMEOUT_MS = 10_000L
    const val MTU_TIMEOUT_MS = 3_500L
    const val DISCOVER_TIMEOUT_MS = 8_000L
    const val GATT_OP_TIMEOUT_MS = 4_000L

    val CLUSTER_SERVICE_UUID: UUID = UUID.fromString("9f1c0001-6b3e-4d7a-9c21-8e5a7c000001")
    val NAV_FRAME_CHAR_UUID: UUID = UUID.fromString("9f1c0001-6b3e-4d7a-9c21-8e5a7c000002")
    val TELEMETRY_CHAR_UUID: UUID = UUID.fromString("9f1c0001-6b3e-4d7a-9c21-8e5a7c000003")

    val APP_CONTROL_CHAR_UUID: UUID = UUID.fromString("9f1c0001-6b3e-4d7a-9c21-8e5a7c000004")
    val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val BATTERY_LEVEL_CHAR_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}
