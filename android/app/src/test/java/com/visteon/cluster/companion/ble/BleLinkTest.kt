package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Tests the link module through its two plug-in points: a fake Bluetooth
 * transport that the test drives by hand, and a fake clock that the test
 * moves forward.
 */
class BleLinkTest {

    private class FakeClock : BleClock {
        private class Timer(val dueMs: Long, val order: Long, val task: Runnable)

        var nowMs = 1_000_000L
            private set

        private var onMain = true
        private val offMainBlocks = ArrayDeque<() -> Unit>()
        private val timers = mutableListOf<Timer>()
        private var nextOrder = 0L

        override fun nowMs(): Long = nowMs

        override fun isOnMain(): Boolean = onMain

        override fun runOnMain(block: () -> Unit) {
            if (onMain) block() else offMainBlocks.addLast(block)
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            timers += Timer(nowMs + delayMs, nextOrder++, task)
        }

        override fun removeCallbacks(task: Runnable) {
            timers.removeAll { it.task === task }
        }

        /** Runs every timer that comes due within [ms], in the order it comes due. */
        fun advance(ms: Long) {
            val target = nowMs + ms
            while (true) {
                val next = timers.filter { it.dueMs <= target }
                    .minWithOrNull(compareBy<Timer> { it.dueMs }.thenBy { it.order })
                    ?: break
                timers.remove(next)
                nowMs = next.dueMs
                next.task.run()
            }
            nowMs = target
        }

        /** Runs [block] as if the caller were on a background thread. */
        fun runOffMain(block: () -> Unit) {
            onMain = false
            try {
                block()
            } finally {
                onMain = true
            }
        }

        /** Runs the work that background callers queued for the main thread. */
        fun runQueuedMainBlocks() {
            while (offMainBlocks.isNotEmpty()) {
                offMainBlocks.removeFirst().invoke()
            }
        }
    }

    private class FakeBleDevice(override val address: String = ADDRESS) : BleDevice

    private class FakeLink(
        var hasNav: Boolean = true,
        var hasTelemetry: Boolean = false,
        var hasBattery: Boolean = false
    ) : TransportLink {
        lateinit var onEvent: (TransportLink, TransportEvent) -> Unit

        val dispatched = mutableListOf<BleGattQueue.Operation>()
        var closed = false
        var requestMtuCalls = 0
        var discoverServicesCalls = 0

        fun emit(event: TransportEvent) = onEvent(this, event)

        override val address: String = ADDRESS

        override fun dispatch(op: BleGattQueue.Operation): BleGattQueue.DispatchOutcome {
            dispatched += op
            return BleGattQueue.DispatchOutcome.Started
        }

        override fun requestMtu(mtu: Int): Boolean {
            requestMtuCalls += 1
            return true
        }

        override fun discoverServices(): Boolean {
            discoverServicesCalls += 1
            return true
        }

        override fun setupServices() = DiscoveredServices(hasNav = hasNav, hasTelemetry = hasTelemetry, hasBattery = hasBattery)

        override fun prepareEnableNotifications(charUuid: UUID, label: String) = NotificationPrepResult.Ready(
            BleGattQueue.Operation.WriteDescriptor(targetUuid = charUuid, payload = byteArrayOf(0x01, 0x00), label = label)
        )

        override fun close() {
            closed = true
        }
    }

    private class FakeBleTransport : BleTransport {
        var bluetoothSupported = true
        var bluetoothEnabled = true
        var scanPermission = true
        var connectPermission = true
        var scanStartResult: ScanStartResult = ScanStartResult.Started
        var nextLink: (() -> FakeLink?) = { FakeLink() }

        /** Callbacks of the scan that is running now. Kept by a test to fire them late. */
        var scanOnFound: ((BleDevice, String?, Int) -> Unit)? = null
        var scanOnFailed: ((Int) -> Unit)? = null
        val links = mutableListOf<FakeLink>()
        var scanStopped = false

        override fun isBluetoothSupported() = bluetoothSupported

        override fun isBluetoothEnabled() = bluetoothEnabled

        override fun hasScanPermission() = scanPermission

        override fun hasConnectPermission() = connectPermission

        override fun startScan(
            onFound: (BleDevice, String?, Int) -> Unit,
            onFailed: (Int) -> Unit
        ): ScanStartResult {
            if (scanStartResult == ScanStartResult.Started) {
                scanOnFound = onFound
                scanOnFailed = onFailed
                scanStopped = false
            }
            return scanStartResult
        }

        override fun stopScan() {
            scanStopped = true
        }

        override fun connect(device: BleDevice, onEvent: (TransportLink, TransportEvent) -> Unit): TransportLink? {
            val link = nextLink() ?: return null
            link.onEvent = onEvent
            links += link
            return link
        }
    }

    private class Harness {
        val clock = FakeClock()
        val transport = FakeBleTransport()
        val events = mutableListOf<BleLinkEvent>()
        val link = BleLinkController(transport = transport, clock = clock, onEvent = { events += it })

        /** The last event that says whether the link is scanning, connecting, ready or disconnected. */
        fun status(): BleLinkEvent? = events.lastOrNull {
            it is BleLinkEvent.Scanning || it is BleLinkEvent.Connecting || it is BleLinkEvent.NegotiatingMtu ||
                it is BleLinkEvent.Ready || it is BleLinkEvent.Disconnected
        }

        fun logs() = events.filterIsInstance<BleLinkEvent.Log>().map { it.message }

        fun acknowledgedFrames() = events.filterIsInstance<BleLinkEvent.NavWriteAcknowledged>().map { it.frame }

        /** Reports one scan result and drives the new connection up to Ready with [mtu]. */
        fun sentFrames(link: FakeLink) =
            link.dispatched.map { (it as BleGattQueue.Operation.WriteCharacteristic).tag }

        /** Reports one scan result and drives the new connection up to Ready. */
        fun connectToReady(
            mtu: Int = BleConstants.PREFERRED_MTU,
            hasTelemetry: Boolean = false,
            hasBattery: Boolean = false
        ): FakeLink {
            transport.nextLink = { FakeLink(hasTelemetry = hasTelemetry, hasBattery = hasBattery) }
            transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
            val link = transport.links.last()
            link.emit(TransportEvent.Connected)
            link.emit(TransportEvent.MtuChanged(mtu, BleGattQueue.STATUS_SUCCESS))
            link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
            assertEquals(BleLinkEvent.Ready(mtu), status())
            return link
        }
    }

    private companion object {
        const val ADDRESS = "1C:DB:D4:44:58:15"

        /** BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT: write with response. */
        const val WRITE_WITH_RESPONSE = 2

        fun navFrame(seq: Int, street: String = "MG Road"): NavFrame = NavFrame(
            seq = seq,
            status = NavStatus.NAVIGATING,
            maneuver = NavManeuver.RIGHT,
            distToTurnM = 250L,
            etaMin = 6,
            remDist100m = 18,
            street = street
        )
    }

    @Test
    fun `a write that gets no answer closes the link scans again and never acknowledges a late answer`() {
        val h = Harness()
        h.link.start()
        val link1 = h.connectToReady()
        val frameA = navFrame(seq = 1, street = "First Ave")
        val frameB = navFrame(seq = 2, street = "Second Ave")
        assertTrue(h.link.sendNav(frameA))
        assertTrue(h.link.sendNav(frameB))

        // Frame A is in flight; Frame B waits and is never sent on a link that stopped answering.
        assertEquals(listOf(frameA), h.sentFrames(link1))

        h.clock.advance(BleConstants.GATT_OP_TIMEOUT_MS)

        assertTrue(link1.closed)
        assertEquals(BleLinkEvent.Scanning, h.status())
        assertTrue(h.logs().any { it.contains("Recovering from GATT timeout") })

        // The late answer for Frame A must not count.
        link1.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertTrue(h.acknowledgedFrames().isEmpty())

        val link2 = h.connectToReady()
        assertTrue(h.link.sendNav(frameB))
        assertEquals(1, link2.dispatched.size)
        link1.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertTrue(h.acknowledgedFrames().isEmpty())

        link2.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertEquals(listOf(frameB), h.acknowledgedFrames())
    }

    @Test
    fun `only the newest waiting navigation frame is sent and it is sent with response`() {
        val h = Harness()
        h.link.start()
        val link = h.connectToReady()
        val b = navFrame(seq = 2)
        val c = navFrame(seq = 3)
        val d = navFrame(seq = 4)

        assertTrue(h.link.sendNav(b))
        assertTrue(h.link.sendNav(c))
        assertTrue(h.link.sendNav(d))
        assertEquals(listOf(b), h.sentFrames(link))

        link.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))

        val sent = link.dispatched.map { it as BleGattQueue.Operation.WriteCharacteristic }
        assertEquals(listOf(b, d), sent.map { it.tag })
        assertTrue(sent.all { it.writeType == WRITE_WITH_RESPONSE })
        assertEquals(listOf(b), h.acknowledgedFrames())
    }

    @Test
    fun `unmatched and failed write answers are never reported as acknowledged`() {
        val h = Harness()
        h.link.start()
        val link = h.connectToReady(hasTelemetry = true)
        val failed = navFrame(seq = 1, street = "Fail St")
        val confirmed = navFrame(seq = 2, street = "Ack St")

        // A read and a subscribe are in progress; a write answer that does not match them is ignored.
        link.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertTrue(h.acknowledgedFrames().isEmpty())

        link.emit(TransportEvent.CharacteristicRead(BleConstants.TELEMETRY_CHAR_UUID, ByteArray(8), BleGattQueue.STATUS_SUCCESS))
        link.emit(TransportEvent.DescriptorWrite(BleConstants.TELEMETRY_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))

        // Nothing is in flight: an answer out of nowhere is ignored.
        link.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertTrue(h.acknowledgedFrames().isEmpty())

        assertTrue(h.link.sendNav(failed))
        link.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, 133))
        assertTrue(h.acknowledgedFrames().isEmpty())
        assertEquals(listOf(BleLinkEvent.NavWriteFailed("status=133")), h.events.filterIsInstance<BleLinkEvent.NavWriteFailed>())

        assertTrue(h.link.sendNav(confirmed))
        link.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertEquals(listOf(confirmed), h.acknowledgedFrames())
    }

    @Test
    fun `repeated timeouts stop after three recoveries in a row until the user starts again`() {
        val h = Harness()
        h.link.start()
        repeat(3) { attempt ->
            val link = h.connectToReady()
            assertTrue(h.link.sendNav(navFrame(seq = attempt)))
            h.clock.advance(BleConstants.GATT_OP_TIMEOUT_MS)
            assertTrue(link.closed)
            assertEquals(BleLinkEvent.Scanning, h.status())
        }

        val lastLink = h.connectToReady()
        assertTrue(h.link.sendNav(navFrame(seq = 99)))
        h.clock.advance(BleConstants.GATT_OP_TIMEOUT_MS)
        assertTrue(lastLink.closed)
        assertEquals(
            BleLinkEvent.Disconnected("GATT timeout recovery paused after 3 attempts"),
            h.status()
        )
        assertFalse(h.link.sendNav(navFrame(seq = 100)))
        assertTrue(h.logs().none { it.contains("attempt 4/3") })

        // A successful answer resets the count: one more full set of recoveries is allowed.
        h.link.start()
        val fresh = h.connectToReady()
        assertTrue(h.link.sendNav(navFrame(seq = 1)))
        fresh.emit(TransportEvent.CharacteristicWrite(BleConstants.NAV_FRAME_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        repeat(3) { n ->
            val link = h.connectToReady()
            assertTrue(h.link.sendNav(navFrame(seq = 10 + n)))
            h.clock.advance(BleConstants.GATT_OP_TIMEOUT_MS)
            assertTrue(link.closed)
        }
        assertEquals(BleLinkEvent.Scanning, h.status())
    }

    @Test
    fun `a timeout while Bluetooth is off ends in Disconnected instead of a new scan`() {
        val h = Harness()
        h.link.start()
        val link = h.connectToReady()
        assertTrue(h.link.sendNav(navFrame(seq = 1)))
        h.transport.bluetoothEnabled = false

        h.clock.advance(BleConstants.GATT_OP_TIMEOUT_MS)

        assertTrue(link.closed)
        assertEquals(BleLinkEvent.Disconnected("Turn on Bluetooth to connect"), h.status())
        assertTrue(h.logs().any { it.contains("Recovering from GATT timeout") })
    }

    @Test
    fun `the scan stops after 12 seconds without a result`() {
        val h = Harness()
        h.link.start()
        assertEquals(BleLinkEvent.Scanning, h.status())

        h.clock.advance(BleConstants.SCAN_TIMEOUT_MS)

        assertEquals(BleLinkEvent.Disconnected("Cluster-BLE not found (12s scan timeout)"), h.status())
        assertTrue(h.transport.scanStopped)
        assertTrue(h.logs().any { it.contains("Scan timed out") })
    }

    @Test
    fun `a connection that never opens is closed after 10 seconds and the scan starts again`() {
        val h = Harness()
        h.link.start()
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -60)
        val wedgedLink = h.transport.links.last()
        assertTrue(h.status() is BleLinkEvent.Connecting)

        h.clock.advance(BleConstants.CONNECT_TIMEOUT_MS)

        assertTrue(wedgedLink.closed)
        assertEquals(BleLinkEvent.Scanning, h.status())
        assertTrue(h.logs().any { it.contains("GATT connect timeout") })
    }

    @Test
    fun `an unanswered MTU request falls back to MTU 23 and service discovery still finishes`() {
        val h = Harness()
        h.link.start()
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = h.transport.links.last()
        link.emit(TransportEvent.Connected)
        assertEquals(1, link.requestMtuCalls)
        assertEquals(0, link.discoverServicesCalls)

        h.clock.advance(BleConstants.MTU_TIMEOUT_MS)

        assertEquals(1, link.discoverServicesCalls)
        assertTrue(h.logs().any { it.contains("MTU request timed out") })
        link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
        assertEquals(BleLinkEvent.Ready(mtu = 23), h.status())

        // A late MTU answer must not start discovery a second time.
        link.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))
        assertEquals(1, link.discoverServicesCalls)
    }

    @Test
    fun `service discovery that never finishes is closed after 8 seconds and recovery pauses after three`() {
        val h = Harness()
        h.link.start()
        repeat(3) {
            h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -52)
            val link = h.transport.links.last()
            link.emit(TransportEvent.Connected)
            link.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))

            h.clock.advance(BleConstants.DISCOVER_TIMEOUT_MS)

            assertTrue(link.closed)
            assertEquals(BleLinkEvent.Scanning, h.status())
        }

        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -52)
        val lastLink = h.transport.links.last()
        lastLink.emit(TransportEvent.Connected)
        lastLink.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))
        h.clock.advance(BleConstants.DISCOVER_TIMEOUT_MS)
        assertTrue(lastLink.closed)
        assertTrue(h.logs().any { it.contains("GATT timeout recovery paused") })
        assertEquals(BleLinkEvent.Disconnected("GATT timeout recovery paused after 3 attempts"), h.status())
        assertTrue(h.logs().none { it.contains("attempt 4/3") })
    }

    @Test
    fun `a device without the Nav Frame characteristic is rejected`() {
        val h = Harness()
        h.link.start()
        h.transport.nextLink = { FakeLink(hasNav = false) }
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = h.transport.links.last()
        link.emit(TransportEvent.Connected)
        link.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))
        link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))

        assertTrue(link.closed)
        assertEquals(BleLinkEvent.Disconnected("Missing Nav Frame characteristic on $ADDRESS"), h.status())
    }

    @Test
    fun `late scan callbacks are ignored once the scan has stopped`() {
        val h = Harness()
        h.link.start()
        val lateOnFailed = h.transport.scanOnFailed!!
        val lateOnFound = h.transport.scanOnFound!!
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link = h.transport.links.last()
        assertEquals(BleLinkEvent.Connecting(BleConstants.DEVICE_NAME, ADDRESS, -55), h.status())

        lateOnFailed(2)
        assertEquals(BleLinkEvent.Connecting(BleConstants.DEVICE_NAME, ADDRESS, -55), h.status())
        assertFalse(link.closed)

        link.emit(TransportEvent.Connected)
        link.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))
        link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
        lateOnFailed(2)
        lateOnFound(FakeBleDevice(), BleConstants.DEVICE_NAME, -40)
        assertEquals(BleLinkEvent.Ready(256), h.status())
        assertEquals(1, h.transport.links.size)

        h.link.stop("Disconnected by user")
        lateOnFailed(2)
        assertEquals(BleLinkEvent.Disconnected("Disconnected by user"), h.status())
    }

    @Test
    fun `Bluetooth switched off during a scan and a refused connect both end cleanly in Disconnected`() {
        val h = Harness()
        h.link.start()
        h.transport.bluetoothEnabled = false
        h.link.start()
        assertEquals(BleLinkEvent.Disconnected("Turn on Bluetooth to connect"), h.status())
        assertTrue(h.transport.scanStopped)

        // A result from the stopped scan must not open a connection.
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        assertTrue(h.transport.links.isEmpty())

        h.transport.bluetoothEnabled = true
        h.link.start()
        assertEquals(BleLinkEvent.Scanning, h.status())

        h.transport.nextLink = { throw SecurityException("BLUETOOTH_CONNECT revoked") }
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        assertEquals(BleLinkEvent.Disconnected("Bluetooth connect permission error"), h.status())
    }

    @Test
    fun `stop takes effect at once and a following start scans again`() {
        val h = Harness()
        h.link.start()
        val link = h.connectToReady()

        h.link.stop("Disconnected by user")
        h.link.start()

        assertTrue(link.closed)
        assertEquals(BleLinkEvent.Scanning, h.status())
        assertFalse(h.link.sendNav(navFrame(seq = 1)))

        h.link.stop("Service stopped")
        assertTrue(h.transport.scanStopped)
        assertEquals(BleLinkEvent.Disconnected("Service stopped"), h.status())
    }

    @Test
    fun `a navigation frame is cut to the MTU in use when it is queued`() {
        val h = Harness()
        h.link.start()
        val link1 = h.connectToReady(mtu = BleConstants.PREFERRED_MTU)
        val longStreet = "Very Long Street Name Exceeding Twenty Byte ATT Payload Limit"

        // The caller is on a background thread, just before the link falls back to MTU 23 on reconnect.
        h.clock.runOffMain { assertTrue(h.link.sendNav(navFrame(seq = 5, street = longStreet))) }
        assertTrue(link1.dispatched.isEmpty())

        link1.emit(TransportEvent.Disconnected(BleGattQueue.STATUS_SUCCESS))
        h.link.start()
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -55)
        val link2 = h.transport.links.last()
        link2.emit(TransportEvent.Connected)
        h.clock.advance(BleConstants.MTU_TIMEOUT_MS)
        link2.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
        assertEquals(BleLinkEvent.Ready(mtu = 23), h.status())
        h.clock.runQueuedMainBlocks()

        val sent = link2.dispatched.single() as BleGattQueue.Operation.WriteCharacteristic
        assertTrue(sent.payload.size <= 20)
        assertTrue(link1.dispatched.isEmpty())
    }

    @Test
    fun `duplicate connect and discovery callbacks are ignored and a failed subscribe is retried three times`() {
        val h = Harness()
        h.link.start()
        h.transport.nextLink = { FakeLink(hasTelemetry = true) }
        h.transport.scanOnFound!!(FakeBleDevice(), BleConstants.DEVICE_NAME, -50)
        val link = h.transport.links.last()
        link.emit(TransportEvent.Connected)
        link.emit(TransportEvent.Connected)
        assertEquals(1, link.requestMtuCalls)

        link.emit(TransportEvent.MtuChanged(BleConstants.PREFERRED_MTU, BleGattQueue.STATUS_SUCCESS))
        link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
        link.emit(TransportEvent.ServicesDiscovered(BleGattQueue.STATUS_SUCCESS))
        // A read is in flight and a subscribe is waiting; the duplicate discovery added nothing more.
        assertEquals(listOf(BleGattQueue.OpKind.READ_CHAR), link.dispatched.map { it.kind })

        // The read finishes, which lets the subscribe start.
        link.emit(TransportEvent.CharacteristicRead(BleConstants.TELEMETRY_CHAR_UUID, ByteArray(8), BleGattQueue.STATUS_SUCCESS))
        assertEquals(
            listOf(BleGattQueue.OpKind.READ_CHAR, BleGattQueue.OpKind.WRITE_DESC),
            link.dispatched.map { it.kind }
        )

        // The subscribe fails twice, then succeeds on the third attempt.
        repeat(2) { link.emit(TransportEvent.DescriptorWrite(BleConstants.TELEMETRY_CHAR_UUID, 133)) }
        assertTrue(h.events.none { it is BleLinkEvent.NotificationsDegraded })
        link.emit(TransportEvent.DescriptorWrite(BleConstants.TELEMETRY_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        assertTrue(h.logs().any { it.contains("Notifications enabled") })
        assertEquals(4, link.dispatched.size)

        // A subscribe that fails all three attempts is reported as degraded.
        val h2 = Harness()
        h2.link.start()
        val batteryLink = h2.connectToReady(hasBattery = true)
        batteryLink.emit(TransportEvent.CharacteristicRead(BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(50, 1), BleGattQueue.STATUS_SUCCESS))
        repeat(3) { batteryLink.emit(TransportEvent.DescriptorWrite(BleConstants.BATTERY_LEVEL_CHAR_UUID, 133)) }
        assertEquals(1, h2.events.count { it is BleLinkEvent.NotificationsDegraded })
        assertTrue(h2.logs().any { it.contains("notifications degraded") })
    }

    @Test
    fun `a read result is passed on as a value and a failed read is only logged`() {
        val h = Harness()
        h.link.start()
        val link = h.connectToReady(hasBattery = true)
        val bytes = byteArrayOf(50)

        link.emit(TransportEvent.CharacteristicRead(BleConstants.BATTERY_LEVEL_CHAR_UUID, bytes, BleGattQueue.STATUS_SUCCESS))
        assertEquals(
            listOf(BleLinkEvent.ValueReceived(BleConstants.BATTERY_LEVEL_CHAR_UUID, bytes, isNotification = false)),
            h.events.filterIsInstance<BleLinkEvent.ValueReceived>()
        )

        link.emit(TransportEvent.CharacteristicChanged(BleConstants.BATTERY_LEVEL_CHAR_UUID, byteArrayOf(51)))
        assertEquals(2, h.events.count { it is BleLinkEvent.ValueReceived })

        link.emit(TransportEvent.DescriptorWrite(BleConstants.BATTERY_LEVEL_CHAR_UUID, BleGattQueue.STATUS_SUCCESS))
        h.link.refreshTelemetry()
        assertEquals(BleGattQueue.OpKind.READ_CHAR, link.dispatched.last().kind)
        link.emit(TransportEvent.CharacteristicRead(BleConstants.BATTERY_LEVEL_CHAR_UUID, bytes, 133))
        assertEquals(2, h.events.count { it is BleLinkEvent.ValueReceived })
        assertTrue(h.logs().any { it.contains("Read failed") })
    }

    @Test
    fun `a callback from a replaced connection is dropped and the old connection stays closed`() {
        val h = Harness()
        h.link.start()
        val link1 = h.connectToReady()
        h.link.stop("Disconnected by user")
        h.link.start()
        val link2 = h.connectToReady()
        val eventsBefore = h.events.size

        link1.emit(TransportEvent.CharacteristicChanged(BleConstants.TELEMETRY_CHAR_UUID, ByteArray(8)))
        link1.emit(TransportEvent.Connected)

        assertEquals(eventsBefore, h.events.size)
        assertTrue(link1.closed)
        assertFalse(link2.closed)
    }
}
