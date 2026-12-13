package com.visteon.cluster.companion.protocol

enum class ClusterTurnSignal(val wireCode: Byte) {
    OFF(0),
    LEFT(1),
    RIGHT(2),
    HAZARD(3)
}

data class AppControlFrame(
    val absActive: Boolean = false,
    val highBeamActive: Boolean = false,
    val themeAutoMode: Boolean = true,
    val darkMode: Boolean = true,
    val callRinging: Boolean = false,
    val turnSignal: ClusterTurnSignal = ClusterTurnSignal.OFF,
    val driveMode: Int = 0xFF, // 0 = ECO, 1 = NORM, 2 = SPRT, 0xFF = unchanged
    val callCount: Int = 0,
    val messageCount: Int = 0
)

object AppControlProtocol {
    fun encode(frame: AppControlFrame): ByteArray {
        var flags = 0
        if (frame.absActive) flags = flags or (1 shl 0)
        if (frame.highBeamActive) flags = flags or (1 shl 1)
        if (frame.themeAutoMode) flags = flags or (1 shl 2)
        if (frame.darkMode) flags = flags or (1 shl 3)
        if (frame.callRinging) flags = flags or (1 shl 4)

        return byteArrayOf(
            1, // version
            flags.toByte(),
            frame.turnSignal.wireCode,
            frame.driveMode.coerceIn(0, 255).toByte(),
            frame.callCount.coerceIn(0, 255).toByte(),
            frame.messageCount.coerceIn(0, 255).toByte()
        )
    }
}
