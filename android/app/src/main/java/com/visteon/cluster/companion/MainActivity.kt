package com.visteon.cluster.companion

import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.visteon.cluster.companion.ble.BlePermissions
import com.visteon.cluster.companion.ble.ClusterBleService
import com.visteon.cluster.companion.ble.ClusterBleUiState
import com.visteon.cluster.companion.ble.ConnectionState
import com.visteon.cluster.companion.databinding.ActivityMainBinding
import com.visteon.cluster.companion.nav.NavSourceMode
import com.visteon.cluster.companion.nav.NavUiSnapshot
import com.visteon.cluster.companion.nav.OsmAndLinkStatus
import com.visteon.cluster.companion.protocol.AppControlFrame
import com.visteon.cluster.companion.protocol.ClusterTurnSignal
import com.visteon.cluster.companion.protocol.NavManeuver
import com.visteon.cluster.companion.protocol.NavStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class PendingConnectStep {
        NONE,
        AWAITING_PERMISSIONS,
        AWAITING_BLUETOOTH_ENABLE,
        READY_TO_RESUME,
        READY_AFTER_BLUETOOTH
    }

    private lateinit var binding: ActivityMainBinding
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var bleService: ClusterBleService? = null
    private var isBound = false
    private var isBtReceiverRegistered = false
    private var collectorJob: Job? = null
    private var isSyncingAppControls = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                refreshReadinessBanner()
            }
        }
    }

    private var pendingConnectStep = PendingConnectStep.NONE
    private var promptedOptionalPermissions = false
    private var pendingNavSourceMode: NavSourceMode? = null
    private var lastKnownNavSourceMode = NavSourceMode.GOOGLE_MAPS
    private var pendingOsmAndReconnect = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshReadinessBanner()
            if (pendingConnectStep == PendingConnectStep.AWAITING_PERMISSIONS) {
                if (!BlePermissions.hasBlePermissions(this)) {
                    pendingConnectStep = PendingConnectStep.NONE
                } else if (bleService != null) {
                    pendingConnectStep = PendingConnectStep.READY_TO_RESUME
                    startBleConnectionFlow()
                } else {
                    pendingConnectStep = PendingConnectStep.READY_TO_RESUME
                }
            }
        }

    private val enableBluetoothLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            refreshReadinessBanner()
            if (pendingConnectStep == PendingConnectStep.AWAITING_BLUETOOTH_ENABLE) {
                val service = bleService
                if (service != null) {
                    if (service.isBluetoothEnabled()) {
                        pendingConnectStep = PendingConnectStep.READY_TO_RESUME
                        startBleConnectionFlow()
                    } else {
                        pendingConnectStep = PendingConnectStep.NONE
                    }
                } else if (result.resultCode == RESULT_OK) {
                    pendingConnectStep = PendingConnectStep.READY_AFTER_BLUETOOTH
                } else {
                    pendingConnectStep = PendingConnectStep.NONE
                }
            }
        }

    private val osmAndPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val service = bleService
            if (service != null) {
                pendingOsmAndReconnect = false
                service.reconnectOsmAnd()
            } else {
                pendingOsmAndReconnect = true
            }
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!isBound) return
            val localBinder = service as? ClusterBleService.LocalBinder ?: return
            val boundService = localBinder.getService()
            bleService = boundService

            val pendingMode = pendingNavSourceMode
            pendingNavSourceMode = null
            val shouldReconnectOsmAnd = pendingOsmAndReconnect
            pendingOsmAndReconnect = false

            var switchedToOsmAndNow = false
            if (pendingMode != null && boundService.navState.value.sourceMode != pendingMode) {
                boundService.selectNavSource(pendingMode)
                switchedToOsmAndNow = (pendingMode == NavSourceMode.OSMAND)
            }

            observeServiceFlows()
            refreshReadinessBanner()

            val nav = boundService.navState.value
            if (!switchedToOsmAndNow &&
                nav.sourceMode == NavSourceMode.OSMAND &&
                nav.osmAndStatus != OsmAndLinkStatus.BINDING &&
                (shouldReconnectOsmAnd ||
                    nav.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED ||
                    nav.osmAndStatus == OsmAndLinkStatus.DISCONNECTED ||
                    nav.osmAndStatus == OsmAndLinkStatus.NOT_INSTALLED)
            ) {
                boundService.reconnectOsmAnd()
            }

            when (pendingConnectStep) {
                PendingConnectStep.READY_TO_RESUME -> {
                    if (boundService.bleState.value.connectionState == ConnectionState.DISCONNECTED) {
                        startBleConnectionFlow()
                    } else {
                        pendingConnectStep = PendingConnectStep.NONE
                    }
                }
                PendingConnectStep.READY_AFTER_BLUETOOTH -> {
                    if (boundService.bleState.value.connectionState == ConnectionState.DISCONNECTED &&
                        BlePermissions.hasBlePermissions(this@MainActivity) &&
                        boundService.isBluetoothEnabled()
                    ) {
                        startBleConnectionFlow()
                    } else {
                        pendingConnectStep = PendingConnectStep.NONE
                    }
                }
                PendingConnectStep.NONE,
                PendingConnectStep.AWAITING_PERMISSIONS,
                PendingConnectStep.AWAITING_BLUETOOTH_ENABLE -> Unit
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            collectorJob?.cancel()
            collectorJob = null
            bleService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingConnectStep = savedInstanceState.getString(KEY_PENDING_CONNECT_STEP)
                ?.let { runCatching { PendingConnectStep.valueOf(it) }.getOrNull() }
                ?: PendingConnectStep.NONE
            promptedOptionalPermissions = savedInstanceState.getBoolean(KEY_PROMPTED_OPTIONAL, false)
            pendingOsmAndReconnect = savedInstanceState.getBoolean(KEY_PENDING_OSMAND_RECONNECT, false)
            pendingNavSourceMode = savedInstanceState.getString(KEY_NAV_SOURCE_MODE)
                ?.let { runCatching { NavSourceMode.valueOf(it) }.getOrNull() }
            lastKnownNavSourceMode = pendingNavSourceMode ?: NavSourceMode.GOOGLE_MAPS
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupClickListeners()
        refreshReadinessBanner()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_CONNECT_STEP, pendingConnectStep.name)
        outState.putBoolean(KEY_PROMPTED_OPTIONAL, promptedOptionalPermissions)
        outState.putBoolean(KEY_PENDING_OSMAND_RECONNECT, pendingOsmAndReconnect)
        val modeToSave = bleService?.navState?.value?.sourceMode
            ?: pendingNavSourceMode
            ?: lastKnownNavSourceMode
        outState.putString(KEY_NAV_SOURCE_MODE, modeToSave.name)
    }

    override fun onStart() {
        super.onStart()
        if (!isBtReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isBtReceiverRegistered = true
        }
        if (!isBound) {
            val intent = Intent(this, ClusterBleService::class.java)
            isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
        refreshReadinessBanner()
    }

    override fun onResume() {
        super.onResume()
        refreshReadinessBanner()
    }

    override fun onStop() {
        collectorJob?.cancel()
        collectorJob = null
        if (isBtReceiverRegistered) {
            try {
                unregisterReceiver(bluetoothStateReceiver)
            } catch (_: IllegalArgumentException) {
            }
            isBtReceiverRegistered = false
        }
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        bleService = null
        super.onStop()
    }

    private fun setupClickListeners() {
        binding.btnResetCalls.setOnClickListener {
            bleService?.resetMissedCalls()
        }

        binding.btnResetMsgs.setOnClickListener {
            bleService?.resetMessages()
        }

        binding.btnResetAlerts.setOnClickListener {
            bleService?.resetAllAlerts()
        }

        binding.btnNotificationAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.toggleTurnSignal.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncingAppControls) return@addOnButtonCheckedListener
            val sig = when (checkedId) {
                R.id.btnTurnLeft -> ClusterTurnSignal.LEFT
                R.id.btnTurnRight -> ClusterTurnSignal.RIGHT
                R.id.btnTurnHazard -> ClusterTurnSignal.HAZARD
                else -> ClusterTurnSignal.OFF
            }
            bleService?.updateAppControl { copy(turnSignal = sig) }
        }

        binding.switchAbs.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingAppControls) return@setOnCheckedChangeListener
            bleService?.updateAppControl { copy(absActive = isChecked) }
        }

        binding.switchHighBeam.setOnCheckedChangeListener { _, isChecked ->
            if (isSyncingAppControls) return@setOnCheckedChangeListener
            bleService?.updateAppControl { copy(highBeamActive = isChecked) }
        }

        binding.toggleDriveMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncingAppControls) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnModeEco -> 0
                R.id.btnModeSport -> 2
                else -> 1
            }
            bleService?.updateAppControl { copy(driveMode = mode) }
        }

        binding.toggleThemeMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isSyncingAppControls) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.btnThemeDark -> bleService?.updateAppControl { copy(themeAutoMode = false, darkMode = true) }
                R.id.btnThemeLight -> bleService?.updateAppControl { copy(themeAutoMode = false, darkMode = false) }
            }
        }

        binding.btnGrantPermissions.setOnClickListener {
            if (!BlePermissions.hasBlePermissions(this)) {
                permissionLauncher.launch(BlePermissions.missingPermissionsForPrompt(this))
            } else if (!BlePermissions.isLocationEnabledForBle(this)) {
                openLocationSettings()
            } else if (bleService?.isBluetoothEnabled() == false) {
                requestEnableBluetooth()
            }
        }

        binding.btnConnectToggle.setOnClickListener {
            val state = bleService?.bleState?.value?.connectionState ?: ConnectionState.DISCONNECTED
            if (state == ConnectionState.DISCONNECTED) {
                pendingConnectStep = PendingConnectStep.READY_TO_RESUME
                startBleConnectionFlow()
            } else {
                pendingConnectStep = PendingConnectStep.NONE
                bleService?.disconnect()
            }
        }

        binding.btnRefreshTelemetry.setOnClickListener {
            bleService?.refreshTelemetry()
        }

        binding.toggleNavSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnSourceOsmAnd -> NavSourceMode.OSMAND
                R.id.btnSourceDemo -> NavSourceMode.DEMO
                else -> NavSourceMode.GOOGLE_MAPS
            }
            lastKnownNavSourceMode = mode
            val service = bleService
            if (service == null) {
                pendingNavSourceMode = mode
                return@addOnButtonCheckedListener
            }
            pendingNavSourceMode = null
            if (service.navState.value.sourceMode != mode) {
                service.selectNavSource(mode)
            }
        }

        binding.btnOpenGoogleMaps.setOnClickListener {
            val launchIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                ?: Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="))
            try {
                startActivity(launchIntent)
            } catch (_: ActivityNotFoundException) {
            }
        }

        binding.btnGoogleMapsReset.setOnClickListener {
            bleService?.resetGoogleMapsToIdle()
        }

        binding.btnOsmAndAction.setOnClickListener {
            val service = bleService ?: return@setOnClickListener
            val nav = service.navState.value
            if (nav.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED) {
                val permIntent = service.buildOsmAndPermissionIntent()
                if (permIntent != null) {
                    try {
                        osmAndPermissionLauncher.launch(permIntent)
                        return@setOnClickListener
                    } catch (_: ActivityNotFoundException) {
                    }
                }
                val launchIntent = service.buildOsmAndLaunchIntent()
                if (launchIntent != null) {
                    try {
                        startActivity(launchIntent)
                        return@setOnClickListener
                    } catch (_: ActivityNotFoundException) {
                    }
                }
            }
            service.reconnectOsmAnd()
        }

        binding.btnOsmAndReset.setOnClickListener {
            bleService?.resetOsmAndToIdle()
        }

        binding.btnSimStartPause.setOnClickListener {
            val service = bleService ?: return@setOnClickListener
            if (service.navState.value.isSimRunning) {
                service.pauseDemoRoute()
            } else {
                service.startOrResumeDemoRoute()
            }
        }

        binding.btnSimNext.setOnClickListener {
            bleService?.nextDemoStep()
        }

        binding.btnSimReset.setOnClickListener {
            bleService?.resetDemoRouteToIdle()
        }
    }

    private fun startBleConnectionFlow() {
        val missingAll = BlePermissions.missingPermissionsForPrompt(this)
        if (!BlePermissions.hasBlePermissions(this) ||
            (!promptedOptionalPermissions && missingAll.isNotEmpty())
        ) {
            promptedOptionalPermissions = true
            pendingConnectStep = PendingConnectStep.AWAITING_PERMISSIONS
            permissionLauncher.launch(missingAll)
            return
        }
        val service = bleService ?: return
        if (!BlePermissions.isLocationEnabledForBle(this)) {
            pendingConnectStep = PendingConnectStep.NONE
            openLocationSettings()
            return
        }
        if (!service.isBluetoothEnabled()) {
            pendingConnectStep = if (requestEnableBluetooth()) {
                PendingConnectStep.AWAITING_BLUETOOTH_ENABLE
            } else {
                PendingConnectStep.NONE
            }
            return
        }
        if (!BlePermissions.hasBlePermissions(this)) {
            return
        }
        pendingConnectStep = PendingConnectStep.NONE
        val intent = Intent(this, ClusterBleService::class.java).apply {
            action = ClusterBleService.ACTION_SCAN_AND_CONNECT
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun openLocationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (_: ActivityNotFoundException) {
        }
    }

    private fun requestEnableBluetooth(): Boolean {
        if (!BlePermissions.hasConnectPermission(this)) return false
        return try {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun observeServiceFlows() {
        val service = bleService ?: return
        collectorJob?.cancel()
        collectorJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    service.appControlState.collect { renderAppControlState(it) }
                }
                launch {
                    service.bleState.collect { renderBleState(it) }
                }
                launch {
                    service.navState.collect { renderNavState(it) }
                }
            }
        }
    }

    private fun renderAppControlState(ctrl: AppControlFrame) {
        binding.tvPhoneAlertCounts.text = "Missed: ${ctrl.callCount}  •  Msgs: ${ctrl.messageCount}"
        if (ctrl.callRinging) {
            binding.tvCallRingStatus.text = "INCOMING CALL — RINGING (RED BUZZ ON CLUSTER)"
            binding.tvCallRingStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        } else {
            binding.tvCallRingStatus.text = "Call Status: Idle"
            binding.tvCallRingStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        isSyncingAppControls = true
        try {
            val turnId = when (ctrl.turnSignal) {
                ClusterTurnSignal.LEFT -> R.id.btnTurnLeft
                ClusterTurnSignal.RIGHT -> R.id.btnTurnRight
                ClusterTurnSignal.HAZARD -> R.id.btnTurnHazard
                ClusterTurnSignal.OFF -> R.id.btnTurnOff
            }
            if (binding.toggleTurnSignal.checkedButtonId != turnId) {
                binding.toggleTurnSignal.check(turnId)
            }

            if (ctrl.driveMode in 0..2) {
                val modeId = when (ctrl.driveMode) {
                    0 -> R.id.btnModeEco
                    2 -> R.id.btnModeSport
                    else -> R.id.btnModeNorm
                }
                if (binding.toggleDriveMode.checkedButtonId != modeId) {
                    binding.toggleDriveMode.check(modeId)
                }
            }

            val themeId = if (ctrl.darkMode) R.id.btnThemeDark else R.id.btnThemeLight
            if (binding.toggleThemeMode.checkedButtonId != themeId) {
                binding.toggleThemeMode.check(themeId)
            }

            if (binding.switchAbs.isChecked != ctrl.absActive) {
                binding.switchAbs.isChecked = ctrl.absActive
            }
            if (binding.switchHighBeam.isChecked != ctrl.highBeamActive) {
                binding.switchHighBeam.isChecked = ctrl.highBeamActive
            }
        } finally {
            isSyncingAppControls = false
        }
    }

    private fun refreshReadinessBanner() {
        val missingBle = !BlePermissions.hasBlePermissions(this)
        val locationDisabled = !BlePermissions.isLocationEnabledForBle(this)
        val btDisabled = bleService?.isBluetoothEnabled() == false

        when {
            missingBle -> {
                binding.cardPermissionBanner.visibility = View.VISIBLE
                binding.tvPermissionTitle.text = "Bluetooth Permissions Needed"
                binding.tvPermissionBody.text =
                    "Grant Nearby Devices and Notifications permissions to scan and hold the BLE connection."
                binding.btnGrantPermissions.text = getString(R.string.action_grant_permissions)
            }
            locationDisabled -> {
                binding.cardPermissionBanner.visibility = View.VISIBLE
                binding.tvPermissionTitle.text = "Location Services Needed"
                binding.tvPermissionBody.text =
                    "Enable system Location Services so Android 8–11 can scan for Cluster-BLE."
                binding.btnGrantPermissions.text = "Enable Location"
            }
            btDisabled -> {
                binding.cardPermissionBanner.visibility = View.VISIBLE
                binding.tvPermissionTitle.text = "Bluetooth Is Turned Off"
                binding.tvPermissionBody.text = "Enable Bluetooth to connect to Cluster-BLE."
                binding.btnGrantPermissions.text = "Enable Bluetooth"
            }
            else -> {
                binding.cardPermissionBanner.visibility = View.GONE
            }
        }
    }

    private fun renderBleState(state: ClusterBleUiState) {
        val isReady = state.connectionState == ConnectionState.READY
        val isDisconnected = state.connectionState == ConnectionState.DISCONNECTED

        binding.tvLinkBadge.text = state.connectionState.label
        binding.tvLinkBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when (state.connectionState) {
                    ConnectionState.READY -> R.color.accent_green
                    ConnectionState.DISCONNECTED -> R.color.text_secondary
                    else -> R.color.accent_amber
                }
            )
        )
        binding.tvLinkStatus.text = state.statusMessage

        val peerText = if (state.deviceAddress != null) {
            val rssi = state.rssiDbm?.let { " ($it dBm)" } ?: ""
            "${state.deviceName ?: "Cluster-BLE"} ${state.deviceAddress}$rssi"
        } else {
            "--"
        }
        binding.tvLinkMetrics.text =
            "Peer: $peerText  |  MTU: ${state.negotiatedMtu}  |  TX: ${state.txNavAckCount}  RX: ${state.rxTelemetryCount}"

        binding.btnConnectToggle.text = if (isDisconnected) {
            getString(R.string.action_scan_connect)
        } else {
            getString(R.string.action_disconnect)
        }
        binding.btnRefreshTelemetry.isEnabled = isReady
        binding.btnSimStartPause.isEnabled = isReady
        binding.btnSimNext.isEnabled = isReady
        binding.btnSimReset.isEnabled = isReady

        val tel = state.telemetry
        if (tel != null) {
            val maxBattV = 12.6
            val battPct = (state.batteryServicePct ?: tel.battPct).coerceIn(0, 100)
            val currentBattV = (battPct / 100.0) * maxBattV
            val isLowBatt = battPct <= 10 || tel.isLowBattery

            binding.tvBatteryValue.text = String.format(
                Locale.US,
                "%d%% • %.1f V (Max: %.1f V)",
                battPct,
                currentBattV,
                maxBattV
            )
            binding.progBattery.setProgress(battPct, true)
            binding.progBattery.setIndicatorColor(
                ContextCompat.getColor(
                    this,
                    if (isLowBatt) R.color.accent_red else R.color.accent_green
                )
            )
            binding.tvBatteryWarn.visibility = if (isLowBatt) View.VISIBLE else View.GONE

            val maxTankL = 20.0
            val fuelPct = tel.fuelPct.coerceIn(0, 100)
            val currentFuelL = (fuelPct / 100.0) * maxTankL
            val isLowFuel = fuelPct <= 10 || tel.isLowFuel

            binding.tvFuelValue.text = String.format(
                Locale.US,
                "%d%% • %.1f L (Max: %.0f L)",
                fuelPct,
                currentFuelL,
                maxTankL
            )
            binding.progFuel.setProgress(fuelPct, true)
            binding.progFuel.setIndicatorColor(
                ContextCompat.getColor(
                    this,
                    if (isLowFuel) R.color.accent_amber else R.color.accent_cyan
                )
            )
            binding.tvFuelWarn.visibility = if (isLowFuel) View.VISIBLE else View.GONE

            binding.tvTelemetrySourceBadge.text = if (tel.isSimulated) "SIM" else "ADC"
            binding.tvTelemetrySourceBadge.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (tel.isSimulated) R.color.accent_cyan else R.color.accent_green
                )
            )
            val basStr = state.batteryServicePct?.let { "$it%" } ?: "--%"
            val timeStr = state.lastTelemetryAtMs?.let { timeFormat.format(Date(it)) } ?: "--"
            binding.tvTelemetryMeta.text =
                "SIG 0x2A19: $basStr  |  Flags: ${tel.formatFlags()}  |  Updated: $timeStr"
        } else {
            binding.tvBatteryValue.text = "--% • --.- V (Max: --.- V)"
            binding.progBattery.progress = 0
            binding.tvBatteryWarn.visibility = View.GONE

            binding.tvFuelValue.text = "--% • --.- L (Max: -- L)"
            binding.progFuel.progress = 0
            binding.tvFuelWarn.visibility = View.GONE

            binding.tvTelemetrySourceBadge.text = "--"
            binding.tvTelemetrySourceBadge.setTextColor(
                ContextCompat.getColor(this, R.color.text_secondary)
            )
            val basStr = state.batteryServicePct?.let { "$it%" } ?: "--%"
            binding.tvTelemetryMeta.text = "SIG 0x2A19: $basStr  |  Flags: --  |  Waiting for telemetry"
        }

        binding.tvBleLog.text = if (state.logs.isEmpty()) {
            "Ready."
        } else {
            state.logs.joinToString("\n")
        }
        refreshReadinessBanner()
    }

    private fun renderNavState(nav: NavUiSnapshot) {
        lastKnownNavSourceMode = nav.sourceMode
        val targetToggleId = when (nav.sourceMode) {
            NavSourceMode.GOOGLE_MAPS -> R.id.btnSourceGoogleMaps
            NavSourceMode.OSMAND -> R.id.btnSourceOsmAnd
            NavSourceMode.DEMO -> R.id.btnSourceDemo
        }
        if (binding.toggleNavSource.checkedButtonId != targetToggleId) {
            binding.toggleNavSource.check(targetToggleId)
        }

        val isGoogleMaps = nav.sourceMode == NavSourceMode.GOOGLE_MAPS
        val isOsmAnd = nav.sourceMode == NavSourceMode.OSMAND
        val isDemo = nav.sourceMode == NavSourceMode.DEMO

        binding.layoutGoogleMapsControls.visibility = if (isGoogleMaps) View.VISIBLE else View.GONE
        binding.layoutOsmAndControls.visibility = if (isOsmAnd) View.VISIBLE else View.GONE
        binding.layoutDemoControls.visibility = if (isDemo) View.VISIBLE else View.GONE

        val frame = nav.frame
        binding.viewManeuverIcon.setManeuver(frame.maneuver, frame.roundaboutExit)

        binding.tvNavStatusBadge.text = frame.status.label
        binding.tvNavStatusBadge.setTextColor(
            ContextCompat.getColor(
                this,
                when (frame.status) {
                    NavStatus.NAVIGATING -> R.color.accent_green
                    NavStatus.REROUTING, NavStatus.ARRIVED -> R.color.accent_amber
                    NavStatus.IDLE -> R.color.accent_cyan
                }
            )
        )

        binding.tvNavDistance.text = when {
            frame.status == NavStatus.IDLE -> "-- m"
            frame.distToTurnM >= 1000L -> String.format(Locale.US, "%.1f km", frame.distToTurnM / 1000.0)
            else -> "${frame.distToTurnM} m"
        }

        val maneuverTitle = if (frame.maneuver == NavManeuver.ROUNDABOUT && frame.roundaboutExit > 0) {
            "ROUNDABOUT (EXIT ${frame.roundaboutExit})"
        } else {
            frame.maneuver.label
        }
        binding.tvNavManeuverStreet.text = when {
            frame.status == NavStatus.IDLE && !isDemo -> nav.statusMessage
            frame.status == NavStatus.IDLE -> "Waiting to start demo route"
            frame.status == NavStatus.REROUTING && frame.street.isNotBlank() -> "REROUTING • ${frame.street}"
            frame.status == NavStatus.REROUTING -> "REROUTING"
            frame.street.isNotBlank() -> "$maneuverTitle • ${frame.street}"
            else -> maneuverTitle
        }

        val remKm = String.format(Locale.US, "%.1f km", frame.remDist100m / 10.0)
        binding.tvNavEta.text = when (nav.sourceMode) {
            NavSourceMode.GOOGLE_MAPS -> "ETA ${frame.etaMin} min • $remKm • GOOGLE MAPS • seq=${frame.seq}"
            NavSourceMode.OSMAND -> "ETA ${frame.etaMin} min • $remKm • ${nav.osmAndStatus.label} • seq=${frame.seq}"
            NavSourceMode.DEMO -> "ETA ${frame.etaMin} min • $remKm • leg ${nav.legIndex + 1}/${nav.totalLegs} • seq=${frame.seq}"
        }

        binding.btnSimStartPause.text = when {
            nav.isSimRunning -> getString(R.string.action_pause_route)
            frame.status == NavStatus.NAVIGATING -> getString(R.string.action_resume_route)
            else -> getString(R.string.action_start_route)
        }

        binding.tvGoogleMapsStatus.text = nav.statusMessage
        binding.tvOsmAndStatus.text = nav.statusMessage
        binding.btnOsmAndAction.text = if (nav.osmAndStatus == OsmAndLinkStatus.PERMISSION_REQUIRED) {
            getString(R.string.action_authorize_osmand)
        } else {
            getString(R.string.action_reconnect_osmand)
        }
    }

    companion object {
        private const val KEY_PENDING_CONNECT_STEP = "pending_connect_step"
        private const val KEY_PROMPTED_OPTIONAL = "prompted_optional_permissions"
        private const val KEY_NAV_SOURCE_MODE = "nav_source_mode"
        private const val KEY_PENDING_OSMAND_RECONNECT = "pending_osmand_reconnect"
    }
}
