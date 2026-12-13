package com.visteon.cluster.companion.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavProtocolTest {

    @Test
    fun `encodes exact Step 2 reference vector`() {
        val frame = NavFrame(
            seq = 1,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.LEFT,
            roundaboutExit = 0,
            distToTurnM = 200L,
            etaMin = 12,
            remDist100m = 25,
            street = ""
        )

        val encoded = NavProtocol.encode(frame)
        val expected = byteArrayOf(
            0x01, 0x01, 0x01, 0x03, 0x00,
            0xC8.toByte(), 0x00, 0x00, 0x00,
            0x0C, 0x00,
            0x19, 0x00,
            0x00
        )
        assertArrayEquals(expected, encoded)

        val decoded = NavProtocol.decode(encoded)
        assertEquals(frame, decoded)
    }

    @Test
    fun `round trips street name and roundabout exit`() {
        val frame = NavFrame(
            seq = 255,
            status = NavStatus.REROUTING,
            maneuver = NavManeuver.ROUNDABOUT,
            roundaboutExit = 3,
            distToTurnM = 1_250L,
            etaMin = 45,
            remDist100m = 312,
            street = "Ring Rd (Exit 3)"
        )

        val encoded = NavProtocol.encode(frame)
        assertEquals(14 + "Ring Rd (Exit 3)".toByteArray(Charsets.UTF_8).size, encoded.size)
        val decoded = NavProtocol.decode(encoded)
        assertEquals(frame, decoded)
    }

    @Test
    fun `truncates UTF-8 street safely on codepoint boundary and caps to negotiated MTU`() {
        // 4-byte emoji repeated 20 times = 80 bytes; max 60 bytes -> 15 emojis (60 bytes)
        val emojis = "\uD83D\uDE97".repeat(20)
        val frame = NavFrame(
            seq = 7,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.STRAIGHT,
            street = emojis
        )

        val fullEncoded = NavProtocol.encode(frame, maxAttPayloadBytes = 253)
        assertEquals(74, fullEncoded.size)
        assertEquals(60, fullEncoded[13].toInt() and 0xFF)
        val decodedFull = NavProtocol.decode(fullEncoded)
        assertNotNull(decodedFull)
        assertEquals(15, decodedFull!!.street.codePointCount(0, decodedFull.street.length))

        // Fallback 23-byte ATT MTU -> 20-byte ATT payload -> 6-byte street max (only 1 4-byte emoji fits)
        val smallMtuEncoded = NavProtocol.encode(frame, maxAttPayloadBytes = 20)
        assertEquals(18, smallMtuEncoded.size)
        assertEquals(4, smallMtuEncoded[13].toInt() and 0xFF)
        assertTrue(smallMtuEncoded.size <= 20)
    }

    @Test
    fun `sanitizes C0 and C1 control characters in street text`() {
        val frame = NavFrame(
            seq = 2,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.MERGE,
            street = "Main\nSt\tEast\u0085Ave\u009F"
        )
        val decoded = NavProtocol.decode(NavProtocol.encode(frame))
        assertNotNull(decoded)
        assertEquals("Main St East Ave ", decoded!!.street)
    }

    @Test
    fun `rejects malformed lengths and versions`() {
        assertNull(NavProtocol.decode(ByteArray(13)))
        assertNull(NavProtocol.decode(ByteArray(75)))
        val badVer = NavProtocol.encode(NavFrame()).apply { this[0] = 2 }
        assertNull(NavProtocol.decode(badVer))
    }

    @Test
    fun `rejects invalid status maneuver and street length mismatch`() {
        val badStatus = NavProtocol.encode(NavFrame()).apply { this[2] = 4 }
        assertNull(NavProtocol.decode(badStatus))

        val badManeuver = NavProtocol.encode(NavFrame()).apply { this[3] = 17 }
        assertNull(NavProtocol.decode(badManeuver))

        val badStreetLen = NavProtocol.encode(NavFrame(street = "Main")).apply { this[13] = 2 }
        assertNull(NavProtocol.decode(badStreetLen))
    }

    @Test
    fun `preserves unsigned uint32 uint16 upper bounds and sanitizes DEL`() {
        val frame = NavFrame(
            seq = 255,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.EXIT_RIGHT,
            roundaboutExit = 255,
            distToTurnM = 0xFFFF_FFFFL,
            etaMin = 65535,
            remDist100m = 65535,
            street = "Exit\u007FRd"
        )
        val decoded = NavProtocol.decode(NavProtocol.encode(frame))
        assertNotNull(decoded)
        assertEquals(255, decoded!!.seq)
        assertEquals(255, decoded.roundaboutExit)
        assertEquals(0xFFFF_FFFFL, decoded.distToTurnM)
        assertEquals(65535, decoded.etaMin)
        assertEquals(65535, decoded.remDist100m)
        assertEquals("Exit Rd", decoded.street)
    }
}
