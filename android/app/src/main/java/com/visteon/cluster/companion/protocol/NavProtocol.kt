package com.visteon.cluster.companion.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class NavStatus(val wireValue: Int, val label: String) {
    IDLE(0, "IDLE"),
    NAVIGATING(1, "NAVIGATING"),
    REROUTING(2, "REROUTING"),
    ARRIVED(3, "ARRIVED");

    companion object {
        fun fromWire(value: Int): NavStatus? = entries.firstOrNull { it.wireValue == value }
    }
}

enum class NavManeuver(val wireValue: Int, val label: String) {
    NONE(0, "NONE"),
    STRAIGHT(1, "STRAIGHT"),
    SLIGHT_LEFT(2, "SLIGHT LEFT"),
    LEFT(3, "LEFT"),
    SHARP_LEFT(4, "SHARP LEFT"),
    SLIGHT_RIGHT(5, "SLIGHT RIGHT"),
    RIGHT(6, "RIGHT"),
    SHARP_RIGHT(7, "SHARP RIGHT"),
    UTURN_LEFT(8, "U-TURN LEFT"),
    UTURN_RIGHT(9, "U-TURN RIGHT"),
    ROUNDABOUT(10, "ROUNDABOUT"),
    MERGE(11, "MERGE"),
    KEEP_LEFT(12, "KEEP LEFT"),
    KEEP_RIGHT(13, "KEEP RIGHT"),
    EXIT_LEFT(14, "EXIT LEFT"),
    EXIT_RIGHT(15, "EXIT RIGHT"),
    ARRIVE(16, "ARRIVE");

    companion object {
        fun fromWire(value: Int): NavManeuver? = entries.firstOrNull { it.wireValue == value }
    }
}

data class NavFrame(
    val version: Int = NavProtocol.PROTOCOL_VERSION,
    val seq: Int = 0,
    val status: NavStatus = NavStatus.IDLE,
    val maneuver: NavManeuver = NavManeuver.NONE,
    val roundaboutExit: Int = 0,
    val distToTurnM: Long = 0L,
    val etaMin: Int = 0,
    val remDist100m: Int = 0,
    val street: String = ""
)

object NavProtocol {
    const val PROTOCOL_VERSION = 1
    const val HEADER_SIZE = 14
    const val MAX_STREET_LEN = 60
    const val MAX_FRAME_SIZE = HEADER_SIZE + MAX_STREET_LEN

    fun encode(frame: NavFrame, maxAttPayloadBytes: Int = MAX_FRAME_SIZE): ByteArray {
        val maxFrameBytes = minOf(MAX_FRAME_SIZE, maxOf(HEADER_SIZE, maxAttPayloadBytes))
        val maxStreetBytes = (maxFrameBytes - HEADER_SIZE).coerceIn(0, MAX_STREET_LEN)
        val streetBytes = sanitizeAndTruncateUtf8(frame.street, maxStreetBytes)

        val buffer = ByteBuffer
            .allocate(HEADER_SIZE + streetBytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)

        buffer.put(PROTOCOL_VERSION.toByte())
        buffer.put((frame.seq and 0xFF).toByte())
        buffer.put(frame.status.wireValue.toByte())
        buffer.put(frame.maneuver.wireValue.toByte())
        buffer.put(frame.roundaboutExit.coerceIn(0, 255).toByte())
        buffer.putInt(frame.distToTurnM.coerceIn(0L, 0xFFFF_FFFFL).toInt())
        buffer.putShort(frame.etaMin.coerceIn(0, 0xFFFF).toShort())
        buffer.putShort(frame.remDist100m.coerceIn(0, 0xFFFF).toShort())
        buffer.put(streetBytes.size.toByte())
        buffer.put(streetBytes)
        return buffer.array()
    }

    fun decode(bytes: ByteArray): NavFrame? {
        if (bytes.size < HEADER_SIZE || bytes.size > MAX_FRAME_SIZE) {
            return null
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val version = buffer.get().toInt() and 0xFF
        if (version != PROTOCOL_VERSION) {
            return null
        }

        val seq = buffer.get().toInt() and 0xFF
        val status = NavStatus.fromWire(buffer.get().toInt() and 0xFF) ?: return null
        val maneuver = NavManeuver.fromWire(buffer.get().toInt() and 0xFF) ?: return null
        val roundaboutExit = buffer.get().toInt() and 0xFF
        val distToTurnM = buffer.int.toLong() and 0xFFFF_FFFFL
        val etaMin = buffer.short.toInt() and 0xFFFF
        val remDist100m = buffer.short.toInt() and 0xFFFF
        val streetLen = buffer.get().toInt() and 0xFF

        if (streetLen > MAX_STREET_LEN || HEADER_SIZE + streetLen != bytes.size) {
            return null
        }

        val streetBytes = ByteArray(streetLen)
        buffer.get(streetBytes)
        val street = sanitizeControlChars(String(streetBytes, Charsets.UTF_8))

        return NavFrame(
            version = version,
            seq = seq,
            status = status,
            maneuver = maneuver,
            roundaboutExit = roundaboutExit,
            distToTurnM = distToTurnM,
            etaMin = etaMin,
            remDist100m = remDist100m,
            street = street
        )
    }

    internal fun sanitizeAndTruncateUtf8(input: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0 || input.isEmpty()) {
            return ByteArray(0)
        }

        val cleaned = sanitizeControlChars(input)
        val out = ByteArray(maxBytes)
        var outLen = 0
        var i = 0
        while (i < cleaned.length) {
            val codePoint = cleaned.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val chunk = cleaned.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
            if (outLen + chunk.size > maxBytes) {
                break
            }
            System.arraycopy(chunk, 0, out, outLen, chunk.size)
            outLen += chunk.size
            i += charCount
        }
        return out.copyOf(outLen)
    }

    internal fun sanitizeControlChars(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val code = ch.code
            sb.append(if (code < 0x20 || code == 0x7F || code in 0x80..0x9F) ' ' else ch)
        }
        return sb.toString()
    }
}
