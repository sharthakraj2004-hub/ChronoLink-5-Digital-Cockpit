package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.protocol.ClusterTelemetry
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ClusterBleManagerTest {

    private class FakeBleLink : BleLink {
        lateinit var onEvent: (BleLinkEvent) -> Unit
        var bluetoothEnabled = false
        var starts = 0
        val stops = mutableListOf<String>()
        var refreshes = 0
        var sendAnswer = true
        val sentFrames = mutableListOf<NavFrame>()

        override fun isBluetoothEnabled(): Boolean = bluetoothEnabled

        override fun start() {
            starts += 1
        }

        override fun stop(statusMessage: String) {
            stops += statusMessage
        }

        override fun refreshTelemetry() {
            refreshes += 1
        }

        override fun sendNav(frame: NavFrame): Boolean {
            sentFrames += frame
            return sendAnswer
        }
    }

    private class Harness {
        lateinit var link: FakeBleLink
        val manager = ClusterBleManager(
            linkFactory = { onEvent ->
                FakeBleLink().also {
                    it.onEvent = onEvent
                    link = it
                }
            },
            nowMs = { NOW_MS }
        )
    }

    private companion object {
        const val NOW_MS = 1_000_000L

        /** Cluster Telemetry wire bytes: battery 1000 mV at 80%, fuel 2000 mV at 60%, low-battery flag set. */
        val TELEMETRY_BYTES = byteArrayOf(0xE8.toByte(), 0x03, 80, 0xD0.toByte(), 0x07, 60, 0x01, 0x00)
        const val ADDRESS = "1C:DB:D4:44:58:15"
    }

    private fun navFrame(seq: Int): NavFrame = NavFrame(
        seq = seq,
        status = NavStatus.NAVIGATING,
        maneuver = NavManeuver.RIGHT,
        distToTurnM = 250L,
        etaMin = 6,
        remDist100m = 18,
        street = "MG Road"
    )

    @Test
    fun `public commands are passed to the link`() {
        val h = Harness()

        h.manager.startScanAndConnect()
        h.manager.requestTelemetryRefresh()
        assertEquals(1, h.link.starts)
        assertEquals(1, h.link.refreshes)

        h.manager.disconnect()
        h.manager.shutdown()
        assertEquals(listOf("Disconnected by user", "Service stopped"), h.link.stops)

        val frame = navFrame(seq = 1)
        assertTrue(h.manager.sendNavFrame(frame))
        assertEquals(listOf(frame), h.link.sentFrames)

        h.link.sendAnswer = false
        assertFalse(h.manager.sendNavFrame(navFrame(seq = 2)))

        assertFalse(h.manager.isBluetoothEnabled())
        h.link.bluetoothEnabled = true
        assertTrue(h.manager.isBluetoothEnabled())
    }

    @Test
    fun `only an acknowledged nav write updates lastSentNav and txNavAckCount`() {
        val h = Harness()
        val acknowledged = navFrame(seq = 2)

        h.link.onEvent(BleLinkEvent.NavWriteFailed("status=133"))
        assertNull(h.manager.state.value.lastSentNav)
        assertEquals(0, h.manager.state.value.txNavAckCount)

        h.link.onEvent(BleLinkEvent.NavWriteAcknowledged(acknowledged))
        assertEquals(acknowledged, h.manager.state.value.lastSentNav)
        assertEquals(1, h.manager.state.value.txNavAckCount)
        assertTrue(h.manager.state.value.logs.any { it.contains("TX Nav seq=2 NAVIGATING/RIGHT 250m \"MG Road\"") })
        assertTrue(h.manager.state.value.logs.any { it.contains("Nav write failed (status=133)") })
    }

    @Test
    fun `telemetry and battery values are decoded from reads and notifications`() {
        val h = Harness()

        h.link.onEvent(
            BleLinkEvent.ValueReceived(BleConstants.TELEMETRY_CHAR_UUID, TELEMETRY_BYTES, isNotification = false)
        )
        h.link.onEvent(
            BleLinkEvent.ValueReceived(BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(77), isNotification = true)
        )

        val state = h.manager.state.value
        assertEquals(ClusterTelemetry(battMv = 1000, battPct = 80, fuelMv = 2000, fuelPct = 60, flags = 0x01), state.telemetry)
        assertEquals(77, state.batteryServicePct)
        assertEquals(1, state.rxTelemetryCount)
        assertEquals(NOW_MS, state.lastTelemetryAtMs)
        assertTrue(state.logs.any { it.contains("RD Tel: batt=80% (1000mV) fuel=60% (2000mV)") })
        assertTrue(state.logs.any { it.contains("NTF BAS 0x2A19: 77%") })
    }

    @Test
    fun `values with the wrong length are logged and dropped`() {
        val h = Harness()

        h.link.onEvent(
            BleLinkEvent.ValueReceived(BleConstants.TELEMETRY_CHAR_UUID, ByteArray(3), isNotification = true)
        )
        h.link.onEvent(
            BleLinkEvent.ValueReceived(BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(50, 1), isNotification = false)
        )

        val state = h.manager.state.value
        assertNull(state.telemetry)
        assertNull(state.batteryServicePct)
        assertEquals(0, state.rxTelemetryCount)
        assertTrue(state.logs.any { it.contains("NTF Telemetry invalid length (3 B)") })
        assertTrue(state.logs.any { it.contains("RD BAS 0x2A19 invalid length (2 B)") })
    }

    @Test
    fun `connection events set the connection state device details and MTU`() {
        val h = Harness()

        h.link.onEvent(BleLinkEvent.Scanning)
        assertEquals(ConnectionState.SCANNING, h.manager.state.value.connectionState)

        h.link.onEvent(BleLinkEvent.Connecting(deviceName = "Cluster-BLE", deviceAddress = ADDRESS, rssiDbm = -55))
        val connecting = h.manager.state.value
        assertEquals(ConnectionState.CONNECTING, connecting.connectionState)
        assertEquals("Cluster-BLE", connecting.deviceName)
        assertEquals(ADDRESS, connecting.deviceAddress)
        assertEquals(-55, connecting.rssiDbm)
        assertEquals("Connecting to Cluster-BLE ($ADDRESS)...", connecting.statusMessage)

        h.link.onEvent(BleLinkEvent.NegotiatingMtu)
        assertEquals(ConnectionState.DISCOVERING, h.manager.state.value.connectionState)

        h.link.onEvent(BleLinkEvent.MtuChanged(mtu = 256))
        assertEquals(256, h.manager.state.value.negotiatedMtu)

        h.link.onEvent(BleLinkEvent.Ready(mtu = 256))
        assertEquals(ConnectionState.READY, h.manager.state.value.connectionState)
        assertEquals("Ready (MTU 256)", h.manager.state.value.statusMessage)
    }

    @Test
    fun `disconnect and a new scan clear received values but keep the counters`() {
        val h = Harness()
        h.link.onEvent(BleLinkEvent.Ready(mtu = 256))
        h.link.onEvent(BleLinkEvent.NavWriteAcknowledged(navFrame(seq = 1)))
        h.link.onEvent(
            BleLinkEvent.ValueReceived(BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(77), isNotification = true)
        )

        h.link.onEvent(BleLinkEvent.Disconnected("Disconnected from Cluster-BLE"))

        val disconnected = h.manager.state.value
        assertEquals(ConnectionState.DISCONNECTED, disconnected.connectionState)
        assertEquals("Disconnected from Cluster-BLE", disconnected.statusMessage)
        assertEquals(23, disconnected.negotiatedMtu)
        assertNull(disconnected.batteryServicePct)
        assertNull(disconnected.lastTelemetryAtMs)
        assertNull(disconnected.lastSentNav)
        assertEquals(1, disconnected.txNavAckCount)

        h.link.onEvent(BleLinkEvent.Ready(mtu = 256))
        h.link.onEvent(BleLinkEvent.NavWriteAcknowledged(navFrame(seq = 2)))
        h.link.onEvent(BleLinkEvent.Scanning)
        assertEquals(ConnectionState.SCANNING, h.manager.state.value.connectionState)
        assertNull(h.manager.state.value.lastSentNav)
        assertEquals(2, h.manager.state.value.txNavAckCount)
    }

    @Test
    fun `degraded notifications are shown in the status only while connected`() {
        val h = Harness()

        h.link.onEvent(BleLinkEvent.NotificationsDegraded)
        assertEquals("Tap Scan & Connect to find Cluster-BLE", h.manager.state.value.statusMessage)

        h.link.onEvent(BleLinkEvent.Ready(mtu = 185))
        h.link.onEvent(BleLinkEvent.NotificationsDegraded)
        assertEquals("Ready (MTU 185, notifications degraded)", h.manager.state.value.statusMessage)

        h.link.onEvent(BleLinkEvent.Disconnected("Disconnected from Cluster-BLE"))
        assertEquals("Disconnected from Cluster-BLE", h.manager.state.value.statusMessage)
    }

    @Test
    fun `link logs are time-stamped and only the newest 24 are kept`() {
        val h = Harness()

        repeat(30) { n -> h.link.onEvent(BleLinkEvent.Log("line $n")) }

        val logs = h.manager.state.value.logs
        assertEquals(24, logs.size)
        assertTrue(logs.first().endsWith("  line 29"))
        assertTrue(logs.last().endsWith("  line 6"))
    }

    @Test
    fun `uuids that are not telemetry or battery are ignored`() {
        val h = Harness()
        val other = UUID.fromString("0000aaaa-0000-1000-8000-00805f9b34fb")

        h.link.onEvent(BleLinkEvent.ValueReceived(other, TELEMETRY_BYTES, isNotification = true))

        assertNull(h.manager.state.value.telemetry)
        assertEquals(0, h.manager.state.value.rxTelemetryCount)
    }
}
