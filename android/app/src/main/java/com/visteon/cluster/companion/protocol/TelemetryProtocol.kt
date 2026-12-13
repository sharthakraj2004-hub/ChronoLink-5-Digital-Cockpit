package com.visteon.cluster.companion.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class ClusterTelemetry(
    val battMv: Int,
    val battPct: Int,
    val fuelMv: Int,
    val fuelPct: Int,
    val flags: Int,
    val reserved: Int = 0
) {
    val isLowBattery: Boolean get() = (flags and TelemetryProtocol.FLAG_LOW_BATTERY) != 0
    val isLowFuel: Boolean get() = (flags and TelemetryProtocol.FLAG_LOW_FUEL) != 0
    val isSimulated: Boolean get() = (flags and TelemetryProtocol.FLAG_SIMULATED) != 0

    fun formatFlags(): String {
        val parts = buildList {
            if (isLowBattery) add("LOW_BATT")
            if (isLowFuel) add("LOW_FUEL")
            if (isSimulated) add("SIM")
            val knownMask = TelemetryProtocol.FLAG_LOW_BATTERY or
                TelemetryProtocol.FLAG_LOW_FUEL or
                TelemetryProtocol.FLAG_SIMULATED
            val unknown = flags and knownMask.inv() and 0xFF
            if (unknown != 0) {
                add(String.format(Locale.US, "0x%02X", unknown))
            }
        }
        return if (parts.isEmpty()) "NONE" else parts.joinToString("|")
    }
}

object TelemetryProtocol {
    const val FRAME_SIZE = 8

    const val FLAG_LOW_BATTERY = 1 shl 0
    const val FLAG_LOW_FUEL = 1 shl 1
    const val FLAG_SIMULATED = 1 shl 2

    fun decodeClusterTelemetry(bytes: ByteArray): ClusterTelemetry? {
        if (bytes.size != FRAME_SIZE) {
            return null
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val battMv = buffer.short.toInt() and 0xFFFF
        val battPct = (buffer.get().toInt() and 0xFF).coerceIn(0, 100)
        val fuelMv = buffer.short.toInt() and 0xFFFF
        val fuelPct = (buffer.get().toInt() and 0xFF).coerceIn(0, 100)
        val flags = buffer.get().toInt() and 0xFF
        val reserved = buffer.get().toInt() and 0xFF

        return ClusterTelemetry(
            battMv = battMv,
            battPct = battPct,
            fuelMv = fuelMv,
            fuelPct = fuelPct,
            flags = flags,
            reserved = reserved
        )
    }

    fun decodeBatteryLevelPct(bytes: ByteArray): Int? {
        if (bytes.size != 1) {
            return null
        }
        return (bytes[0].toInt() and 0xFF).coerceIn(0, 100)
    }
}
