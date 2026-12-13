package com.visteon.cluster.companion.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryProtocolTest {

    @Test
    fun `decodes exact Step 3 OTA verified preset full payload`() {
        // Verified on nRF Connect: 00-32-64-94-11-64-04-00
        val bytes = byteArrayOf(
            0x00, 0x32, 0x64,
            0x94.toByte(), 0x11, 0x64,
            0x04, 0x00
        )

        val telemetry = TelemetryProtocol.decodeClusterTelemetry(bytes)
        assertNotNull(telemetry)
        assertEquals(12800, telemetry!!.battMv)
        assertEquals(100, telemetry.battPct)
        assertEquals(4500, telemetry.fuelMv)
        assertEquals(100, telemetry.fuelPct)
        assertEquals(0x04, telemetry.flags)
        assertFalse(telemetry.isLowBattery)
        assertFalse(telemetry.isLowFuel)
        assertTrue(telemetry.isSimulated)
        assertEquals("SIM", telemetry.formatFlags())
    }

    @Test
    fun `decodes low battery and low fuel warning flags`() {
        // batt=11324mV (0x2C3C), 18%, fuel=1060mV (0x0424), 14%, flags=0x07
        val bytes = byteArrayOf(
            0x3C, 0x2C, 18,
            0x24, 0x04, 14,
            0x07, 0x00
        )

        val telemetry = TelemetryProtocol.decodeClusterTelemetry(bytes)!!
        assertEquals(11324, telemetry.battMv)
        assertEquals(18, telemetry.battPct)
        assertEquals(1060, telemetry.fuelMv)
        assertEquals(14, telemetry.fuelPct)
        assertTrue(telemetry.isLowBattery)
        assertTrue(telemetry.isLowFuel)
        assertTrue(telemetry.isSimulated)
        assertEquals("LOW_BATT|LOW_FUEL|SIM", telemetry.formatFlags())
    }

    @Test
    fun `decodes standard 0x2A19 battery level`() {
        assertEquals(85, TelemetryProtocol.decodeBatteryLevelPct(byteArrayOf(85)))
        assertEquals(100, TelemetryProtocol.decodeBatteryLevelPct(byteArrayOf(150.toByte())))
        assertNull(TelemetryProtocol.decodeBatteryLevelPct(ByteArray(0)))
        assertNull(TelemetryProtocol.decodeBatteryLevelPct(byteArrayOf(50, 0)))
        assertNull(TelemetryProtocol.decodeClusterTelemetry(ByteArray(7)))
        assertNull(TelemetryProtocol.decodeClusterTelemetry(ByteArray(9)))
    }

    @Test
    fun `formats unknown flag bits as hex alongside known flags`() {
        val unknownOnly = ClusterTelemetry(12500, 80, 3000, 60, flags = 0x80)
        assertEquals("0x80", unknownOnly.formatFlags())

        val combined = ClusterTelemetry(11200, 10, 3000, 60, flags = 0x81)
        assertEquals("LOW_BATT|0x80", combined.formatFlags())
    }

    @Test
    fun `clamps high percentages preserves unsigned uint16 and formats zero flags as NONE`() {
        // batt=40000mV (0x9C40), 250% -> clamped 100%, fuel=35000mV (0x88B8), 120% -> clamped 100%, flags=0
        val bytes = byteArrayOf(
            0x40, 0x9C.toByte(), 250.toByte(),
            0xB8.toByte(), 0x88.toByte(), 120,
            0x00, 0x00
        )

        val telemetry = TelemetryProtocol.decodeClusterTelemetry(bytes)
        assertNotNull(telemetry)
        assertEquals(40000, telemetry!!.battMv)
        assertEquals(100, telemetry.battPct)
        assertEquals(35000, telemetry.fuelMv)
        assertEquals(100, telemetry.fuelPct)
        assertFalse(telemetry.isLowBattery)
        assertFalse(telemetry.isLowFuel)
        assertFalse(telemetry.isSimulated)
        assertEquals("NONE", telemetry.formatFlags())
    }
}
