package com.visteon.cluster.companion.ble

import com.visteon.cluster.companion.protocol.AppControlFrame
import com.visteon.cluster.companion.protocol.AppControlProtocol
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavProtocol
import java.util.UUID

/**
 * The link module: finds the Cluster-BLE device, connects it, negotiates the MTU,
 * discovers its services, and then carries reads, writes and notifications with
 * one GATT operation in flight at a time.
 *
 * The manager talks to it through [BleLink] and [BleLinkEvent] only. It never
 * sees threads, timers, session ids, or callbacks from a replaced connection:
 * every command runs on the main thread in call order, and every event is
 * delivered on the main thread in the order it happened.
 */
internal interface BleLink {
    /** True when the phone's Bluetooth adapter is switched on. Safe to call from any thread. */
    fun isBluetoothEnabled(): Boolean

    fun sendAppControl(frame: AppControlFrame): Boolean

    /** Starts scanning for the device and connecting to it. Resumes after GATT timeouts. */
    fun start()

    /** Stops scanning and closes the connection at once. [statusMessage] is reported as the reason. */
    fun stop(statusMessage: String)

    /** Queues a fresh read of the telemetry and battery values. Does nothing unless connected. */
    fun refreshTelemetry()

    /**
     * Queues [frame] for the Cluster device. A frame still waiting to be sent is replaced.
     * The frame is cut to fit the MTU in use at the moment it is queued.
     *
     * Returns false when the frame was not queued. The answer is exact only on the
     * main thread; from another thread the frame is queued for the main thread and
     * true is returned.
     */
    fun sendNav(frame: NavFrame): Boolean
}

/** What the link module reports to the manager. Delivered on the main thread, in order. */
internal sealed class BleLinkEvent {
    /** Scanning has started, so any earlier connection is gone. */
    data object Scanning : BleLinkEvent()

    data class Connecting(val deviceName: String, val deviceAddress: String, val rssiDbm: Int) : BleLinkEvent()

    /** The device is connected and the MTU is being requested. */
    data object NegotiatingMtu : BleLinkEvent()

    data class MtuChanged(val mtu: Int) : BleLinkEvent()

    /** Services are discovered and the link can carry traffic. */
    data class Ready(val mtu: Int) : BleLinkEvent()

    /** Nothing is connected or scanning any more. [statusMessage] says why. */
    data class Disconnected(val statusMessage: String) : BleLinkEvent()

    /** A subscribe request failed three times, so some values will not update on their own. */
    data object NotificationsDegraded : BleLinkEvent()

    /** A read or a notification delivered [value] for the characteristic [uuid]. */
    data class ValueReceived(
        val uuid: UUID,
        val value: ByteArray,
        val isNotification: Boolean
    ) : BleLinkEvent()

    /** The Cluster device acknowledged a navigation write. */
    data class NavWriteAcknowledged(val frame: NavFrame) : BleLinkEvent()

    data class NavWriteFailed(val reason: String) : BleLinkEvent()

    data class Log(val message: String) : BleLinkEvent()
}

/** Clock, timers and main thread used inside the link module. */
internal interface BleClock {
    fun nowMs(): Long

    fun isOnMain(): Boolean

    /** Runs [block] on the main thread: at once if already there, otherwise after the current work. */
    fun runOnMain(block: () -> Unit)

    fun postDelayed(delayMs: Long, task: Runnable)

    fun removeCallbacks(task: Runnable)
}

internal interface BleDevice {
    val address: String
}

internal sealed class ScanStartResult {
    data object Started : ScanStartResult()
    data object ScannerUnavailable : ScanStartResult()
    data class SecurityError(val message: String?) : ScanStartResult()
}

internal data class DiscoveredServices(
    val hasNav: Boolean,
    val hasTelemetry: Boolean,
    val hasBattery: Boolean
)

internal sealed class NotificationPrepResult {
    class Ready(val op: BleGattQueue.Operation.WriteDescriptor) : NotificationPrepResult()
    data class Failed(val reason: String) : NotificationPrepResult()
}

/** A callback from the phone's Bluetooth stack about one connection. */
internal sealed class TransportEvent {
    data object Connected : TransportEvent()
    data class Disconnected(val status: Int) : TransportEvent()
    data class MtuChanged(val mtu: Int, val status: Int) : TransportEvent()
    data class ServicesDiscovered(val status: Int) : TransportEvent()
    data class CharacteristicRead(val uuid: UUID, val value: ByteArray, val status: Int) : TransportEvent()
    data class CharacteristicChanged(val uuid: UUID, val value: ByteArray) : TransportEvent()
    data class CharacteristicWrite(val uuid: UUID, val status: Int) : TransportEvent()
    data class DescriptorWrite(val charUuid: UUID, val status: Int) : TransportEvent()
}

/**
 * One open connection. Each call returns false when the phone's Bluetooth stack
 * refused to start the action. A closed connection ignores every later action.
 */
internal interface TransportLink : BleGattQueue.GattSession {
    val address: String
    fun requestMtu(mtu: Int): Boolean
    fun discoverServices(): Boolean
    fun setupServices(): DiscoveredServices
    fun prepareEnableNotifications(charUuid: UUID, label: String): NotificationPrepResult
    fun close()
}

/**
 * The single actions the phone's Bluetooth stack can perform. This is the only
 * thing in the link module that changes between the app and a test.
 */
internal interface BleTransport {
    fun isBluetoothSupported(): Boolean
    fun isBluetoothEnabled(): Boolean
    fun hasScanPermission(): Boolean
    fun hasConnectPermission(): Boolean

    /** Only scan results that advertise the Cluster service or the device name are reported. */
    fun startScan(
        onFound: (BleDevice, String?, Int) -> Unit,
        onFailed: (Int) -> Unit
    ): ScanStartResult

    fun stopScan()

    /** Opens a connection. Every later callback for it arrives as [onEvent] on the main thread. */
    fun connect(device: BleDevice, onEvent: (TransportLink, TransportEvent) -> Unit): TransportLink?
}

internal class BleLinkController(
    private val transport: BleTransport,
    private val clock: BleClock,
    private val onEvent: (BleLinkEvent) -> Unit
) : BleLink {
    private enum class Phase { IDLE, SCANNING, CONNECTING, DISCOVERING, READY }

    override fun sendAppControl(frame: AppControlFrame): Boolean {
        if (!clock.isOnMain()) {
            clock.runOnMain { queueAppControl(frame) }
            return true
        }
        return queueAppControl(frame)
    }

    private fun queueAppControl(frame: AppControlFrame): Boolean {
        if (phase != Phase.READY) {
            return false
        }
        return gattQueue.enqueue(
            BleGattQueue.Operation.WriteCharacteristic(
                targetUuid = BleConstants.APP_CONTROL_CHAR_UUID,
                payload = AppControlProtocol.encode(frame),
                coalesceKey = "APP_CTRL",
                label = "app_ctrl(turn=${frame.turnSignal},calls=${frame.callCount},msgs=${frame.messageCount})",
                tag = frame
            )
        )
    }
    
    private val gattQueue = BleGattQueue(
        scheduler = object : BleGattQueue.TimeoutScheduler {
            override fun schedule(delayMs: Long, task: Runnable) = clock.postDelayed(delayMs, task)

            override fun cancel(task: Runnable) = clock.removeCallbacks(task)
        },
        onWriteOutcome = { outcome -> handleWriteOutcome(outcome) },
        onDescriptorOutcome = { outcome -> handleDescriptorOutcome(outcome) },
        onTimeoutRecovery = { op, _ ->
            recoverFromTimeout("GATT timeout on ${op.targetUuid.toString().take(8)}")
        },
        onLog = { message -> emit(BleLinkEvent.Log(message)) }
    )

    private var phase = Phase.IDLE
    private var discoveryStarted = false
    private var activeLink: TransportLink? = null
    private var activeSessionId = 0L
    private var negotiatedMtu = 23
    private var hasNavChar = false
    private var hasTelemetryChar = false
    private var hasBatteryChar = false
    private var consecutiveTimeoutRecoveries = 0

    private val scanTimeoutRunnable = Runnable {
        if (phase == Phase.SCANNING) {
            close("Cluster-BLE not found (12s scan timeout)")
            log("Scan timed out without finding ${BleConstants.DEVICE_NAME}")
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (phase == Phase.CONNECTING) {
            recoverFromTimeout("GATT connect timeout")
        }
    }

    private val mtuTimeoutRunnable = Runnable {
        if (phase == Phase.DISCOVERING && !discoveryStarted) {
            log("MTU request timed out; discovering services with MTU $negotiatedMtu")
            activeLink?.let { safeDiscoverServices(it) }
        }
    }

    private val discoverTimeoutRunnable = Runnable {
        if (phase == Phase.DISCOVERING) {
            recoverFromTimeout("GATT service discovery timeout")
        }
    }

    override fun isBluetoothEnabled(): Boolean = transport.isBluetoothEnabled()

    override fun start() {
        clock.runOnMain {
            consecutiveTimeoutRecoveries = 0
            startScan()
        }
    }

    override fun stop(statusMessage: String) {
        clock.runOnMain {
            consecutiveTimeoutRecoveries = 0
            close(statusMessage)
        }
    }

    override fun refreshTelemetry() {
        clock.runOnMain {
            if (phase != Phase.READY) {
                return@runOnMain
            }
            if (hasTelemetryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.TELEMETRY_CHAR_UUID))
            }
            if (hasBatteryChar) {
                gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID))
            }
        }
    }

    override fun sendNav(frame: NavFrame): Boolean {
        if (!clock.isOnMain()) {
            clock.runOnMain { queueNav(frame) }
            return true
        }
        return queueNav(frame)
    }

    private fun queueNav(frame: NavFrame): Boolean {
        if (phase != Phase.READY || !hasNavChar) {
            return false
        }
        val maxAttPayload = (negotiatedMtu - 3).coerceAtLeast(NavProtocol.HEADER_SIZE)
        return gattQueue.enqueue(
            BleGattQueue.Operation.WriteCharacteristic(
                targetUuid = BleConstants.NAV_FRAME_CHAR_UUID,
                payload = NavProtocol.encode(frame, maxAttPayload),
                coalesceKey = "NAV_FRAME",
                label = "nav(seq=${frame.seq})",
                tag = frame
            )
        )
    }

    private fun startScan() {
        if (!transport.isBluetoothSupported()) {
            close("Bluetooth LE not supported on this device")
            log("BluetoothAdapter unavailable")
            return
        }
        if (!transport.isBluetoothEnabled()) {
            close("Turn on Bluetooth to connect")
            log("Bluetooth adapter is disabled")
            return
        }
        if (!transport.hasScanPermission() || !transport.hasConnectPermission()) {
            close("Grant Nearby Devices / Bluetooth permissions")
            log("Missing Bluetooth runtime permissions")
            return
        }
        if (phase == Phase.SCANNING) {
            return
        }
        detachAndCloseLink()

        when (
            val startResult = transport.startScan(
                onFound = { device, name, rssi ->
                    if (phase != Phase.SCANNING) return@startScan
                    log("Found ${name ?: "Unknown"} (${device.address}, $rssi dBm)")
                    stopScan()
                    connect(device, name ?: BleConstants.DEVICE_NAME, rssi)
                },
                onFailed = { errorCode ->
                    if (phase != Phase.SCANNING) return@startScan
                    close("BLE scan failed (code=$errorCode)")
                    log("BLE scan failed with errorCode=$errorCode")
                }
            )
        ) {
            ScanStartResult.ScannerUnavailable -> {
                close("BLE scanner unavailable")
                log("BluetoothLeScanner is null")
            }

            is ScanStartResult.SecurityError -> {
                close("Scan permission error: ${startResult.message}")
            }

            ScanStartResult.Started -> {
                phase = Phase.SCANNING
                emit(BleLinkEvent.Scanning)
                log("Scanning for ${BleConstants.DEVICE_NAME}...")
                clock.postDelayed(BleConstants.SCAN_TIMEOUT_MS, scanTimeoutRunnable)
            }
        }
    }

    private fun stopScan() {
        clock.removeCallbacks(scanTimeoutRunnable)
        if (phase != Phase.SCANNING) return
        phase = Phase.IDLE
        transport.stopScan()
    }

    private fun connect(device: BleDevice, name: String, rssi: Int) {
        if (!transport.hasConnectPermission()) {
            close("Missing BLUETOOTH_CONNECT permission")
            return
        }

        emit(BleLinkEvent.Connecting(deviceName = name, deviceAddress = device.address, rssiDbm = rssi))
        log("Connecting GATT to $name (${device.address})")

        val link = try {
            transport.connect(device, ::onTransportEvent)
        } catch (sec: SecurityException) {
            log("connectGatt() security error: ${sec.message}")
            close("Bluetooth connect permission error")
            return
        }
        if (link == null) {
            close("connectGatt returned null")
            return
        }
        phase = Phase.CONNECTING
        discoveryStarted = false
        activeLink = link
        activeSessionId = gattQueue.attachSession(link)
        clock.postDelayed(BleConstants.CONNECT_TIMEOUT_MS, connectTimeoutRunnable)
    }

    /** The one place a callback from the phone's Bluetooth stack enters. A replaced link is dropped here. */
    private fun onTransportEvent(link: TransportLink, event: TransportEvent) {
        if (link !== activeLink) {
            link.close()
            return
        }
        when (event) {
            TransportEvent.Connected -> onConnected(link)
            is TransportEvent.Disconnected -> {
                val reason = if (event.status == BleGattQueue.STATUS_SUCCESS) {
                    "Disconnected from Cluster-BLE"
                } else {
                    "Disconnected (GATT status=${event.status})"
                }
                log(reason)
                close(reason)
            }

            is TransportEvent.MtuChanged -> onMtuChanged(link, event.mtu, event.status)
            is TransportEvent.ServicesDiscovered -> onServicesDiscovered(link, event.status)
            is TransportEvent.CharacteristicRead -> {
                // A read that does not match the operation in flight is ignored by the queue.
                gattQueue.onOperationCompleted(
                    sessionId = activeSessionId,
                    kind = BleGattQueue.OpKind.READ_CHAR,
                    uuid = event.uuid,
                    status = event.status
                ) ?: return
                consecutiveTimeoutRecoveries = 0
                if (event.status == BleGattQueue.STATUS_SUCCESS) {
                    emit(BleLinkEvent.ValueReceived(event.uuid, event.value, isNotification = false))
                } else {
                    log("Read failed for ${event.uuid.toString().take(8)}: status=${event.status}")
                }
            }

            is TransportEvent.CharacteristicChanged -> {
                emit(BleLinkEvent.ValueReceived(event.uuid, event.value, isNotification = true))
            }

            is TransportEvent.CharacteristicWrite -> {
                gattQueue.onCharacteristicWrite(activeSessionId, event.uuid, event.status)
            }

            is TransportEvent.DescriptorWrite -> {
                gattQueue.onOperationCompleted(
                    sessionId = activeSessionId,
                    kind = BleGattQueue.OpKind.WRITE_DESC,
                    uuid = event.charUuid,
                    status = event.status
                )
            }
        }
    }

    private fun onConnected(link: TransportLink) {
        if (phase != Phase.CONNECTING) {
            return
        }
        clock.removeCallbacks(connectTimeoutRunnable)
        phase = Phase.DISCOVERING
        emit(BleLinkEvent.NegotiatingMtu)
        log("GATT connected; requesting MTU ${BleConstants.PREFERRED_MTU}")
        val mtuRequested = try {
            transport.hasConnectPermission() && link.requestMtu(BleConstants.PREFERRED_MTU)
        } catch (_: SecurityException) {
            false
        }
        if (mtuRequested) {
            clock.postDelayed(BleConstants.MTU_TIMEOUT_MS, mtuTimeoutRunnable)
        } else {
            log("requestMtu unavailable; discovering services directly")
            safeDiscoverServices(link)
        }
    }

    private fun onMtuChanged(link: TransportLink, mtu: Int, status: Int) {
        clock.removeCallbacks(mtuTimeoutRunnable)
        if (status == BleGattQueue.STATUS_SUCCESS) {
            negotiatedMtu = mtu
            emit(BleLinkEvent.MtuChanged(mtu))
            log("MTU updated: $mtu bytes (max ATT payload ${mtu - 3} B)")
        } else {
            log("MTU request failed (status=$status), keeping $negotiatedMtu")
        }
        if (!discoveryStarted) {
            safeDiscoverServices(link)
        }
    }

    private fun onServicesDiscovered(link: TransportLink, status: Int) {
        if (phase != Phase.DISCOVERING) {
            return
        }
        clock.removeCallbacks(discoverTimeoutRunnable)
        if (status != BleGattQueue.STATUS_SUCCESS) {
            val reason = "Service discovery failed (status=$status)"
            log(reason)
            close(reason)
            return
        }

        val discovered = link.setupServices()
        hasNavChar = discovered.hasNav
        hasTelemetryChar = discovered.hasTelemetry
        hasBatteryChar = discovered.hasBattery

        if (!hasNavChar) {
            val reason = "Missing Nav Frame characteristic on ${link.address}"
            log(reason)
            close(reason)
            return
        }

        phase = Phase.READY
        emit(BleLinkEvent.Ready(negotiatedMtu))
        log("GATT ready: Nav=$hasNavChar, Tel=$hasTelemetryChar, BAS=$hasBatteryChar")

        if (hasTelemetryChar) {
            gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.TELEMETRY_CHAR_UUID))
            enableNotifications(link, BleConstants.TELEMETRY_CHAR_UUID, "Cluster Telemetry CCCD")
        }
        if (hasBatteryChar) {
            gattQueue.enqueue(BleGattQueue.Operation.ReadCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID))
            enableNotifications(link, BleConstants.BATTERY_LEVEL_CHAR_UUID, "Battery 0x2A19 CCCD")
        }
    }

    private fun safeDiscoverServices(link: TransportLink) {
        clock.removeCallbacks(mtuTimeoutRunnable)
        discoveryStarted = true
        try {
            if (!transport.hasConnectPermission() || !link.discoverServices()) {
                log("discoverServices() failed to start")
                close("Service discovery failed to start")
                return
            }
            clock.postDelayed(BleConstants.DISCOVER_TIMEOUT_MS, discoverTimeoutRunnable)
        } catch (sec: SecurityException) {
            log("discoverServices() security error: ${sec.message}")
            close("Service discovery permission error")
        }
    }

    private fun enableNotifications(link: TransportLink, charUuid: UUID, label: String) {
        val result = try {
            link.prepareEnableNotifications(charUuid, label)
        } catch (sec: SecurityException) {
            NotificationPrepResult.Failed("setCharacteristicNotification security error: ${sec.message}")
        }
        when (result) {
            is NotificationPrepResult.Ready -> gattQueue.enqueue(result.op)
            is NotificationPrepResult.Failed -> log(result.reason)
        }
    }

    private fun handleWriteOutcome(outcome: BleGattQueue.WriteOutcome) {
        if (outcome.sessionId != activeSessionId) {
            return
        }
        when (outcome) {
            is BleGattQueue.WriteOutcome.Acknowledged -> {
                consecutiveTimeoutRecoveries = 0
                if (outcome.operation.targetUuid == BleConstants.NAV_FRAME_CHAR_UUID) {
                    (outcome.operation.tag as? NavFrame)?.let { frame ->
                        emit(BleLinkEvent.NavWriteAcknowledged(frame))
                    }
                }
            }

            is BleGattQueue.WriteOutcome.Failed -> {
                if (outcome.status != null) {
                    consecutiveTimeoutRecoveries = 0
                }
                if (outcome.operation.targetUuid == BleConstants.NAV_FRAME_CHAR_UUID) {
                    emit(BleLinkEvent.NavWriteFailed(outcome.reason))
                }
            }
        }
    }

    private fun handleDescriptorOutcome(outcome: BleGattQueue.DescriptorWriteOutcome) {
        if (outcome.sessionId != activeSessionId) {
            return
        }
        val charTag = outcome.operation.targetUuid.toString().take(8)
        when (outcome) {
            is BleGattQueue.DescriptorWriteOutcome.Acknowledged -> {
                consecutiveTimeoutRecoveries = 0
                log("Notifications enabled for $charTag")
            }

            is BleGattQueue.DescriptorWriteOutcome.Failed -> {
                if (outcome.status != null) {
                    consecutiveTimeoutRecoveries = 0
                }
                if (outcome.operation.attempt < MAX_CCCD_WRITE_ATTEMPTS) {
                    val retryOp = outcome.operation.retry()
                    log(
                        "CCCD write failed for $charTag (${outcome.reason}); " +
                            "retrying (${retryOp.attempt}/$MAX_CCCD_WRITE_ATTEMPTS)"
                    )
                    gattQueue.enqueue(retryOp)
                } else {
                    log(
                        "CCCD write failed for $charTag (${outcome.reason}) " +
                            "after $MAX_CCCD_WRITE_ATTEMPTS attempts; notifications degraded"
                    )
                    if (phase == Phase.READY) {
                        emit(BleLinkEvent.NotificationsDegraded)
                    }
                }
            }
        }
    }

    private fun recoverFromTimeout(reason: String) {
        stopScan()
        detachAndCloseLink()

        consecutiveTimeoutRecoveries += 1
        if (consecutiveTimeoutRecoveries > MAX_CONSECUTIVE_TIMEOUT_RECOVERIES) {
            val pausedReason = "GATT timeout recovery paused after $MAX_CONSECUTIVE_TIMEOUT_RECOVERIES attempts"
            log(pausedReason)
            close(pausedReason)
            return
        }

        log(
            "Recovering from $reason " +
                "(attempt $consecutiveTimeoutRecoveries/$MAX_CONSECUTIVE_TIMEOUT_RECOVERIES)"
        )
        startScan()
    }

    private fun cancelPhaseTimeouts() {
        clock.removeCallbacks(connectTimeoutRunnable)
        clock.removeCallbacks(mtuTimeoutRunnable)
        clock.removeCallbacks(discoverTimeoutRunnable)
    }

    private fun detachAndCloseLink() {
        cancelPhaseTimeouts()
        activeSessionId = gattQueue.attachSession(null)
        discoveryStarted = false
        negotiatedMtu = 23
        val oldLink = activeLink
        activeLink = null
        phase = Phase.IDLE
        hasNavChar = false
        hasTelemetryChar = false
        hasBatteryChar = false
        oldLink?.close()
    }

    private fun close(statusMessage: String) {
        stopScan()
        detachAndCloseLink()
        emit(BleLinkEvent.Disconnected(statusMessage))
    }

    private fun emit(event: BleLinkEvent) = onEvent(event)

    private fun log(message: String) = emit(BleLinkEvent.Log(message))

    private companion object {
        const val MAX_CONSECUTIVE_TIMEOUT_RECOVERIES = 3
        const val MAX_CCCD_WRITE_ATTEMPTS = 3
    }
}
