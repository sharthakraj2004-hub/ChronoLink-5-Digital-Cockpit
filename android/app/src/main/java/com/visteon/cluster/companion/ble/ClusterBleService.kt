package com.visteon.cluster.companion.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.visteon.cluster.companion.MainActivity
import com.visteon.cluster.companion.R
import com.visteon.cluster.companion.nav.NavSourceCoordinator
import com.visteon.cluster.companion.nav.NavSourceMode
import com.visteon.cluster.companion.nav.NavUiSnapshot
import com.visteon.cluster.companion.nav.OsmAndAidlClient
import com.visteon.cluster.companion.nav.OsmAndLinkStatus
import com.visteon.cluster.companion.nav.OsmAndNavSample
import com.visteon.cluster.companion.protocol.AppControlFrame
import com.visteon.cluster.companion.protocol.NavFrame
import com.visteon.cluster.companion.protocol.NavStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.WeakHashMap

internal class NavStatePublisher(
    private val navCoordinator: NavSourceCoordinator = NavSourceCoordinator(),
    private val sendNavFrame: (NavFrame) -> Boolean
) {
    private val _navState = MutableStateFlow(navCoordinator.snapshot())
    val navState: StateFlow<NavUiSnapshot> = _navState.asStateFlow()

    private var lastConnectionState = ConnectionState.DISCONNECTED
    private var pendingUnsentFrame = false

    fun snapshot(): NavUiSnapshot = navCoordinator.snapshot()

    fun selectSource(mode: NavSourceMode, sendToBle: Boolean = true): NavUiSnapshot =
        publish(sendToBle = sendToBle) { selectSource(mode) }

    fun onGoogleMapsUpdate(frame: NavFrame, summary: String): NavUiSnapshot =
        publish { onGoogleMapsUpdate(frame, summary) }

    fun resetGoogleMapsToIdle(): NavUiSnapshot =
        publish { resetGoogleMapsToIdle() }

    fun startOrResumeDemo(): NavUiSnapshot = publish { startOrResumeDemo() }

    fun pauseDemo(): NavUiSnapshot = publish(sendToBle = false) { pauseDemo() }

    fun nextDemoStep(): NavUiSnapshot = publish { nextDemoStep() }

    fun resetDemoToIdle(): NavUiSnapshot = publish { resetDemoToIdle() }

    fun tickDemo(): NavUiSnapshot = publish { tickDemo() }

    fun onOsmAndStateChanged(
        status: OsmAndLinkStatus,
        packageName: String?,
        statusMessage: String
    ): NavUiSnapshot = publish { onOsmAndStateChanged(status, packageName, statusMessage) }

    fun onOsmAndSample(sample: OsmAndNavSample): NavUiSnapshot =
        publish { onOsmAndSample(sample) }

    fun resetOsmAndToIdle(): NavUiSnapshot = publish { resetOsmAndToIdle() }

    fun onConnectionStateChanged(connectionState: ConnectionState) {
        val becameReady = lastConnectionState != ConnectionState.READY &&
            connectionState == ConnectionState.READY
        lastConnectionState = connectionState

        if (becameReady) {
            val currentFrame = navCoordinator.snapshot().frame
            if (currentFrame.status != NavStatus.IDLE || pendingUnsentFrame) {
                pendingUnsentFrame = !sendNavFrame(currentFrame)
            }
        }
    }

    private inline fun publish(
        sendToBle: Boolean = true,
        mutate: NavSourceCoordinator.() -> NavFrame?
    ): NavUiSnapshot {
        val frame = navCoordinator.mutate()
        val snap = navCoordinator.snapshot()
        _navState.value = snap
        if (sendToBle) {
            val toSend = frame ?: if (pendingUnsentFrame) snap.frame else null
            if (toSend != null) {
                pendingUnsentFrame = !sendNavFrame(toSend)
            }
        }
        return snap
    }
}

class ClusterBleService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ClusterBleService = this@ClusterBleService
    }

    private val _appControlState = MutableStateFlow(
        AppControlFrame(
            themeAutoMode = false,
            darkMode = true,
            callRinging = false,
            callCount = 0,
            messageCount = 0
        )
    )
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val simHandler = Handler(Looper.getMainLooper())

    private lateinit var bleManager: ClusterBleManager
    private lateinit var osmAndClient: OsmAndAidlClient
    private val navPublisher = NavStatePublisher { frame -> bleManager.sendNavFrame(frame) }

    private var isForegroundActive = false
    private var hasActiveBleSession = false
    private var lastNotificationBody: String? = null
    private var lastStartId = 0
    private var lastBleConnectionState = ConnectionState.DISCONNECTED

    val bleState: StateFlow<ClusterBleUiState> get() = bleManager.state
    val navState: StateFlow<NavUiSnapshot> get() = navPublisher.navState
    val appControlState: StateFlow<AppControlFrame> = _appControlState.asStateFlow()

    private val simTickRunnable = object : Runnable {
        override fun run() {
            val snap = navPublisher.tickDemo()
            if (snap.sourceMode == NavSourceMode.DEMO && snap.isSimRunning) {
                simHandler.postDelayed(this, SIM_TICK_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        bleManager = ClusterBleManager(this)
        osmAndClient = OsmAndAidlClient(
            context = this,
            onState = { status, pkg, message ->
                navPublisher.onOsmAndStateChanged(status, pkg, message)
            },
            onSample = { sample ->
                navPublisher.onOsmAndSample(sample)
            }
        )

        val savedMode = savedNavModes[modeStoreKey()] ?: NavSourceMode.GOOGLE_MAPS
        navPublisher.selectSource(savedMode, sendToBle = false)
        if (savedMode == NavSourceMode.OSMAND) {
            osmAndClient.connect()
        }

        // Forward new call/message events after connection
        serviceScope.launch {
            PhoneAlertListenerService.counts.collect { alerts ->
                updateAppControl {
                    copy(
                        callRinging = alerts.isRinging,
                        callCount = alerts.missedCallCount,
                        messageCount = alerts.messageCount
                    )
                }
            }
        }

        // Automatically forward live Google Maps turn-by-turn navigation frames over BLE
        serviceScope.launch {
            PhoneAlertListenerService.googleMapsNav.collect { update ->
                if (update != null) {
                    navPublisher.onGoogleMapsUpdate(update.frame, update.summary)
                }
            }
        }

        serviceScope.launch {
            bleManager.state.collect { state ->
                val becameReady = lastBleConnectionState != ConnectionState.READY &&
                    state.connectionState == ConnectionState.READY
                lastBleConnectionState = state.connectionState

                navPublisher.onConnectionStateChanged(state.connectionState)

                if (becameReady) {
                    // Clear any pre-existing status-bar message/call counts so cluster starts at 0
                    PhoneAlertListenerService.resetAll()
                    val cleanFrame = _appControlState.value.copy(
                        themeAutoMode = false,
                        callRinging = false,
                        callCount = 0,
                        messageCount = 0
                    )
                    _appControlState.value = cleanFrame
                    bleManager.sendAppControl(cleanFrame)
                }

                if (state.connectionState != ConnectionState.DISCONNECTED) {
                    hasActiveBleSession = true
                    if (isForegroundActive) {
                        updateNotification(state)
                    }
                } else {
                    if (navPublisher.snapshot().isSimRunning) {
                        pauseDemoRoute()
                    }
                    if (hasActiveBleSession) {
                        hasActiveBleSession = false
                        stopForegroundCompat()
                        stopSelfCompat()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_SCAN_AND_CONNECT -> {
                val promoted = promoteToForegroundIfPermitted()
                if (promoted &&
                    BlePermissions.hasBlePermissions(this) &&
                    BlePermissions.isLocationEnabledForBle(this) &&
                    bleManager.isBluetoothEnabled()
                ) {
                    bleManager.startScanAndConnect()
                }
                if (bleManager.state.value.connectionState == ConnectionState.DISCONNECTED) {
                    hasActiveBleSession = false
                    stopForegroundCompat()
                    stopSelfCompat()
                }
            }
            ACTION_DISCONNECT -> {
                disconnect()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        simHandler.removeCallbacks(simTickRunnable)
        osmAndClient.shutdown()
        bleManager.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun isBluetoothEnabled(): Boolean = bleManager.isBluetoothEnabled()

    fun disconnect() {
        hasActiveBleSession = false
        pauseDemoRoute()
        bleManager.disconnect()
        stopForegroundCompat()
        stopSelfCompat()
    }

    fun refreshTelemetry() {
        bleManager.requestTelemetryRefresh()
    }

    fun updateAppControl(transform: AppControlFrame.() -> AppControlFrame) {
        val updated = _appControlState.value.transform().copy(themeAutoMode = false)
        if (updated == _appControlState.value) return
        _appControlState.value = updated
        if (bleManager.state.value.connectionState == ConnectionState.READY) {
            bleManager.sendAppControl(updated)
        }
    }

    fun resetMissedCalls() {
        PhoneAlertListenerService.resetMissedCalls()
    }

    fun resetMessages() {
        PhoneAlertListenerService.resetMessages()
    }

    fun resetAllAlerts() {
        PhoneAlertListenerService.resetAll()
    }

    fun selectNavSource(mode: NavSourceMode) {
        savedNavModes[modeStoreKey()] = mode
        if (mode == navPublisher.snapshot().sourceMode) return
        simHandler.removeCallbacks(simTickRunnable)
        navPublisher.selectSource(mode)
        if (mode == NavSourceMode.OSMAND) {
            osmAndClient.connect()
        } else {
            osmAndClient.disconnect()
        }
    }

    fun resetGoogleMapsToIdle() {
        navPublisher.resetGoogleMapsToIdle()
    }

    fun reconnectOsmAnd() {
        if (navPublisher.snapshot().sourceMode == NavSourceMode.OSMAND) {
            osmAndClient.connect(forceRebind = true)
        }
    }

    fun buildOsmAndPermissionIntent(): Intent? = osmAndClient.buildPermissionIntent()

    fun buildOsmAndLaunchIntent(): Intent? = osmAndClient.buildLaunchAppIntent()

    fun resetOsmAndToIdle() {
        navPublisher.resetOsmAndToIdle()
    }

    fun startOrResumeDemoRoute() {
        val snap = navPublisher.startOrResumeDemo()
        simHandler.removeCallbacks(simTickRunnable)
        if (snap.isSimRunning) {
            simHandler.postDelayed(simTickRunnable, SIM_TICK_INTERVAL_MS)
        }
    }

    fun pauseDemoRoute() {
        simHandler.removeCallbacks(simTickRunnable)
        navPublisher.pauseDemo()
    }

    fun nextDemoStep() {
        simHandler.removeCallbacks(simTickRunnable)
        val snap = navPublisher.nextDemoStep()
        if (snap.isSimRunning) {
            simHandler.postDelayed(simTickRunnable, SIM_TICK_INTERVAL_MS)
        }
    }

    fun resetDemoRouteToIdle() {
        simHandler.removeCallbacks(simTickRunnable)
        navPublisher.resetDemoToIdle()
    }

    private fun promoteToForegroundIfPermitted(): Boolean {
        if (isForegroundActive) {
            return true
        }
        if (!BlePermissions.hasConnectPermission(this)) {
            return false
        }
        val notification = buildNotification(bleManager.state.value)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
            true
        } catch (_: Exception) {
            isForegroundActive = false
            false
        }
    }

    private fun stopSelfCompat() {
        if (lastStartId != 0) {
            stopSelfResult(lastStartId)
        } else {
            stopSelf()
        }
    }

    private fun stopForegroundCompat() {
        lastNotificationBody = null
        if (!isForegroundActive) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        isForegroundActive = false
    }

    private fun updateNotification(state: ClusterBleUiState) {
        val body = notificationBody(state)
        if (body == lastNotificationBody) {
            return
        }
        lastNotificationBody = body
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state, body))
    }

    private fun notificationBody(state: ClusterBleUiState): String {
        val tel = state.telemetry
        return if (tel != null) {
            "${state.connectionState.label} • Batt ${tel.battPct}% • Fuel ${tel.fuelPct}%"
        } else {
            state.statusMessage
        }
    }

    private fun buildNotification(
        state: ClusterBleUiState,
        body: String = notificationBody(state)
    ): Notification {
        val launchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClusterBleService::class.java).apply {
                action = ACTION_DISCONNECT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        lastNotificationBody = body
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cluster_link)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(launchIntent)
            .addAction(0, getString(R.string.action_disconnect), disconnectIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun modeStoreKey(): Context = applicationContext ?: this

    companion object {
        const val CHANNEL_ID = "cluster_ble_link"
        const val NOTIFICATION_ID = 401
        const val ACTION_SCAN_AND_CONNECT = "com.visteon.cluster.companion.ACTION_SCAN_AND_CONNECT"
        const val ACTION_DISCONNECT = "com.visteon.cluster.companion.ACTION_DISCONNECT"
        private const val SIM_TICK_INTERVAL_MS = 1_000L

        private val savedNavModes: MutableMap<Context, NavSourceMode> =
            Collections.synchronizedMap(WeakHashMap())
    }
}
