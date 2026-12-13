package com.visteon.cluster.companion.ble

import android.content.Context
import com.visteon.cluster.companion.protocol.AppControlFrame
import com.visteon.cluster.companion.protocol.ClusterTelemetry
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.TelemetryProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ConnectionState(val label: String) {
    DISCONNECTED("Disconnected"),
    SCANNING("Scanning..."),
    CONNECTING("Connecting..."),
    DISCOVERING("Discovering GATT..."),
    READY("Connected")
}

data class ClusterBleUiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val rssiDbm: Int? = null,
    val negotiatedMtu: Int = 23,
    val statusMessage: String = "Tap Scan & Connect to find Cluster-BLE",
    val telemetry: ClusterTelemetry? = null,
    val batteryServicePct: Int? = null,
    val lastTelemetryAtMs: Long? = null,
    val lastSentNav: NavFrame? = null,
    val txNavAckCount: Int = 0,
    val rxTelemetryCount: Int = 0,
    val logs: List<String> = emptyList()
)

/**
 * Holds the screen state of the Bluetooth connection and turns link events into it.
 * All Bluetooth, timer and thread work lives behind [BleLink]; this class only
 * maps [BleLinkEvent] to [ClusterBleUiState] and decodes the values it receives.
 */
class ClusterBleManager internal constructor(
    linkFactory: ((BleLinkEvent) -> Unit) -> BleLink,
    private val nowMs: () -> Long
) {
    constructor(context: Context) : this(
        linkFactory = { onEvent ->
            BleLinkController(
                transport = AndroidBleTransport(context.applicationContext),
                clock = AndroidMainClock(),
                onEvent = onEvent
            )
        },
        nowMs = { System.currentTimeMillis() }
    )

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(ClusterBleUiState())
    val state: StateFlow<ClusterBleUiState> = _state.asStateFlow()

    private val link: BleLink = linkFactory(::handleLinkEvent)

    fun isBluetoothEnabled(): Boolean = link.isBluetoothEnabled()

    fun startScanAndConnect() {
        link.start()
    }

    fun sendAppControl(frame: AppControlFrame): Boolean = link.sendAppControl(frame)
    
    fun disconnect() {
        link.stop("Disconnected by user")
    }

    fun requestTelemetryRefresh() {
        link.refreshTelemetry()
    }

    fun sendNavFrame(frame: NavFrame): Boolean = link.sendNav(frame)

    fun shutdown() {
        link.stop("Service stopped")
    }

    private fun handleLinkEvent(event: BleLinkEvent) {
        when (event) {
            BleLinkEvent.Scanning -> _state.update {
                it.copy(
                    connectionState = ConnectionState.SCANNING,
                    negotiatedMtu = 23,
                    telemetry = null,
                    batteryServicePct = null,
                    lastTelemetryAtMs = null,
                    lastSentNav = null,
                    statusMessage = "Scanning for ${BleConstants.DEVICE_NAME}..."
                )
            }

            is BleLinkEvent.Connecting -> _state.update {
                it.copy(
                    connectionState = ConnectionState.CONNECTING,
                    deviceName = event.deviceName,
                    deviceAddress = event.deviceAddress,
                    rssiDbm = event.rssiDbm,
                    negotiatedMtu = 23,
                    statusMessage = "Connecting to ${event.deviceName} (${event.deviceAddress})..."
                )
            }

            BleLinkEvent.NegotiatingMtu -> _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCOVERING,
                    statusMessage = "Connected; negotiating MTU..."
                )
            }

            is BleLinkEvent.MtuChanged -> _state.update {
                it.copy(negotiatedMtu = event.mtu)
            }

            is BleLinkEvent.Ready -> _state.update {
                it.copy(
                    connectionState = ConnectionState.READY,
                    negotiatedMtu = event.mtu,
                    statusMessage = "Ready (MTU ${event.mtu})"
                )
            }

            is BleLinkEvent.Disconnected -> _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    negotiatedMtu = 23,
                    statusMessage = event.statusMessage,
                    telemetry = null,
                    batteryServicePct = null,
                    lastTelemetryAtMs = null,
                    lastSentNav = null
                )
            }

            BleLinkEvent.NotificationsDegraded -> _state.update { current ->
                if (current.connectionState == ConnectionState.READY) {
                    current.copy(
                        statusMessage = "Ready (MTU ${current.negotiatedMtu}, notifications degraded)"
                    )
                } else {
                    current
                }
            }

            is BleLinkEvent.ValueReceived -> handleIncomingValue(event.uuid, event.value, event.isNotification)

            is BleLinkEvent.NavWriteAcknowledged -> {
                _state.update {
                    it.copy(
                        lastSentNav = event.frame,
                        txNavAckCount = it.txNavAckCount + 1
                    )
                }
                appendLog(
                    "TX Nav seq=${event.frame.seq} ${event.frame.status.label}/${event.frame.maneuver.label} " +
                        "${event.frame.distToTurnM}m \"${event.frame.street}\""
                )
            }

            is BleLinkEvent.NavWriteFailed -> appendLog("Nav write failed (${event.reason})")

            is BleLinkEvent.Log -> appendLog(event.message)
        }
    }

    private fun handleIncomingValue(uuid: UUID, bytes: ByteArray, isNotification: Boolean) {
        val tag = if (isNotification) "NTF" else "RD"
        when (uuid) {
            BleConstants.TELEMETRY_CHAR_UUID -> {
                val decoded = TelemetryProtocol.decodeClusterTelemetry(bytes)
                if (decoded == null) {
                    appendLog("$tag Telemetry invalid length (${bytes.size} B)")
                    return
                }
                _state.update {
                    it.copy(
                        telemetry = decoded,
                        lastTelemetryAtMs = nowMs(),
                        rxTelemetryCount = it.rxTelemetryCount + 1
                    )
                }
                appendLog(
                    "$tag Tel: batt=${decoded.battPct}% (${decoded.battMv}mV) fuel=${decoded.fuelPct}% " +
                        "(${decoded.fuelMv}mV) [${decoded.formatFlags()}]"
                )
            }

            BleConstants.BATTERY_LEVEL_CHAR_UUID -> {
                val pct = TelemetryProtocol.decodeBatteryLevelPct(bytes)
                if (pct == null) {
                    appendLog("$tag BAS 0x2A19 invalid length (${bytes.size} B)")
                    return
                }
                _state.update {
                    it.copy(
                        batteryServicePct = pct,
                        lastTelemetryAtMs = nowMs()
                    )
                }
                appendLog("$tag BAS 0x2A19: $pct%")
            }
        }
    }

    private fun appendLog(entry: String) {
        val line = "${timeFormat.format(Date(nowMs()))}  $entry"
        _state.update { current ->
            val updated = (listOf(line) + current.logs).take(24)
            current.copy(logs = updated)
        }
    }
}
