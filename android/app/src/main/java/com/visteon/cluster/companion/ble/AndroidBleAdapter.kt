package com.visteon.cluster.companion.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

// Android adapter for the link module. This is the only file that touches
// Android Bluetooth classes and the main-thread Handler: [AndroidMainClock] is
// the clock and [AndroidBleTransport] the Bluetooth transport.

internal class AndroidMainClock : BleClock {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun nowMs(): Long = System.currentTimeMillis()

    override fun isOnMain(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    override fun runOnMain(block: () -> Unit) {
        if (isOnMain()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    override fun postDelayed(delayMs: Long, task: Runnable) {
        mainHandler.postDelayed(task, delayMs)
    }

    override fun removeCallbacks(task: Runnable) {
        mainHandler.removeCallbacks(task)
    }
}

internal class AndroidBleTransport(
    private val appContext: Context
) : BleTransport {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var scanner: BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null

    override fun isBluetoothSupported(): Boolean = bluetoothManager.adapter != null

    override fun isBluetoothEnabled(): Boolean = bluetoothManager.adapter?.isEnabled == true

    override fun hasScanPermission(): Boolean = BlePermissions.hasScanPermission(appContext)

    override fun hasConnectPermission(): Boolean = BlePermissions.hasConnectPermission(appContext)

    @SuppressLint("MissingPermission")
    override fun startScan(
        onFound: (BleDevice, String?, Int) -> Unit,
        onFailed: (Int) -> Unit
    ): ScanStartResult {
        val adapter: BluetoothAdapter = bluetoothManager.adapter ?: return ScanStartResult.ScannerUnavailable
        val leScanner = adapter.bluetoothLeScanner ?: return ScanStartResult.ScannerUnavailable

        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BleConstants.CLUSTER_SERVICE_UUID))
                .build(),
            ScanFilter.Builder()
                .setDeviceName(BleConstants.DEVICE_NAME)
                .build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val self = this
                mainHandler.post {
                    if (activeScanCallback !== self) return@post
                    val device = result.device ?: return@post
                    val name = safeDeviceName(device, result)
                    val advertisedUuids = result.scanRecord?.serviceUuids.orEmpty()
                    val matchesUuid = advertisedUuids.any { it.uuid == BleConstants.CLUSTER_SERVICE_UUID }
                    val matchesName = name.equals(BleConstants.DEVICE_NAME, ignoreCase = true)
                    if (!matchesUuid && !matchesName) {
                        return@post
                    }
                    onFound(AndroidBleDevice(device), name, result.rssi)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                val self = this
                mainHandler.post {
                    if (activeScanCallback !== self) return@post
                    onFailed(errorCode)
                }
            }
        }

        scanner = leScanner
        activeScanCallback = callback
        return try {
            leScanner.startScan(filters, settings, callback)
            ScanStartResult.Started
        } catch (sec: SecurityException) {
            activeScanCallback = null
            ScanStartResult.SecurityError(sec.message)
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopScan() {
        val callback = activeScanCallback ?: return
        activeScanCallback = null
        try {
            if (hasScanPermission()) {
                scanner?.stopScan(callback)
            }
        } catch (_: SecurityException) {
        }
    }

    @SuppressLint("MissingPermission")
    override fun connect(
        device: BleDevice,
        onEvent: (TransportLink, TransportEvent) -> Unit
    ): TransportLink? {
        val androidDevice = (device as? AndroidBleDevice)?.device ?: return null
        var handle: AndroidGattLink? = null
        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                mainHandler.post {
                    val current = handle ?: return@post
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        onEvent(current, TransportEvent.Connected)
                    } else if (newState == BluetoothProfile.STATE_CONNECTING && status == BluetoothGatt.GATT_SUCCESS) {
                        // Transient connecting event; wait for CONNECTED or DISCONNECTED.
                    } else {
                        onEvent(current, TransportEvent.Disconnected(status))
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.MtuChanged(mtu, status))
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.ServicesDiscovered(status))
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.CharacteristicRead(characteristic.uuid, value, status))
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    val copy = characteristic.value?.copyOf() ?: ByteArray(0)
                    mainHandler.post {
                        val current = handle ?: return@post
                        onEvent(current, TransportEvent.CharacteristicRead(characteristic.uuid, copy, status))
                    }
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.CharacteristicChanged(characteristic.uuid, value))
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    val copy = characteristic.value?.copyOf() ?: ByteArray(0)
                    mainHandler.post {
                        val current = handle ?: return@post
                        onEvent(current, TransportEvent.CharacteristicChanged(characteristic.uuid, copy))
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.CharacteristicWrite(characteristic.uuid, status))
                }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                mainHandler.post {
                    val current = handle ?: return@post
                    onEvent(current, TransportEvent.DescriptorWrite(descriptor.characteristic.uuid, status))
                }
            }
        }

        val gatt = try {
            androidDevice.connectGatt(
                appContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (_: SecurityException) {
            null
        } ?: return null
        handle = AndroidGattLink(appContext, gatt)
        return handle
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice, result: ScanResult): String? {
        val recordName = result.scanRecord?.deviceName
        if (!recordName.isNullOrBlank()) {
            return recordName
        }
        return try {
            if (hasConnectPermission()) device.name else null
        } catch (_: SecurityException) {
            null
        }
    }
}

internal class AndroidBleDevice(
    val device: BluetoothDevice
) : BleDevice {
    override val address: String get() = device.address
}

internal class AndroidGattLink(
    private val appContext: Context,
    private val gatt: BluetoothGatt
) : TransportLink {
    private var navChar: BluetoothGattCharacteristic? = null
    private var telemetryChar: BluetoothGattCharacteristic? = null
    private var appControlChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null
    private var closed = false

    override val address: String get() = gatt.device.address

    @SuppressLint("MissingPermission")
    override fun dispatch(op: BleGattQueue.Operation): BleGattQueue.DispatchOutcome {
        return when (op) {
            is BleGattQueue.Operation.ReadCharacteristic -> {
                val ch = characteristicFor(op.targetUuid)
                    ?: return BleGattQueue.DispatchOutcome.Failed(reason = "missing characteristic")
                if (gatt.readCharacteristic(ch)) {
                    BleGattQueue.DispatchOutcome.Started
                } else {
                    BleGattQueue.DispatchOutcome.Failed(reason = "readCharacteristic returned false")
                }
            }

            is BleGattQueue.Operation.WriteCharacteristic -> {
                val ch = characteristicFor(op.targetUuid)
                    ?: return BleGattQueue.DispatchOutcome.Failed(reason = "missing characteristic")
                val resolvedWriteType = when (op.writeType) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE ->
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    BluetoothGattCharacteristic.WRITE_TYPE_SIGNED ->
                        BluetoothGattCharacteristic.WRITE_TYPE_SIGNED
                    else -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val status = gatt.writeCharacteristic(ch, op.payload, resolvedWriteType)
                    if (status == BluetoothStatusCodes.SUCCESS) {
                        BleGattQueue.DispatchOutcome.Started
                    } else {
                        BleGattQueue.DispatchOutcome.Failed(status = status, reason = "status=$status")
                    }
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = op.payload
                    ch.writeType = resolvedWriteType
                    @Suppress("DEPRECATION")
                    if (gatt.writeCharacteristic(ch)) {
                        BleGattQueue.DispatchOutcome.Started
                    } else {
                        BleGattQueue.DispatchOutcome.Failed(reason = "writeCharacteristic returned false")
                    }
                }
            }

            is BleGattQueue.Operation.WriteDescriptor -> {
                val desc = characteristicFor(op.targetUuid)?.getDescriptor(BleConstants.CCCD_UUID)
                    ?: return BleGattQueue.DispatchOutcome.Failed(reason = "missing descriptor")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val status = gatt.writeDescriptor(desc, op.payload)
                    if (status == BluetoothStatusCodes.SUCCESS) {
                        BleGattQueue.DispatchOutcome.Started
                    } else {
                        BleGattQueue.DispatchOutcome.Failed(status = status, reason = "status=$status")
                    }
                } else {
                    @Suppress("DEPRECATION")
                    desc.value = op.payload
                    @Suppress("DEPRECATION")
                    if (gatt.writeDescriptor(desc)) {
                        BleGattQueue.DispatchOutcome.Started
                    } else {
                        BleGattQueue.DispatchOutcome.Failed(reason = "writeDescriptor returned false")
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun requestMtu(mtu: Int): Boolean = gatt.requestMtu(mtu)

    @SuppressLint("MissingPermission")
    override fun discoverServices(): Boolean = gatt.discoverServices()

    override fun setupServices(): DiscoveredServices {
        val clusterSvc = gatt.getService(BleConstants.CLUSTER_SERVICE_UUID)
        navChar = clusterSvc?.getCharacteristic(BleConstants.NAV_FRAME_CHAR_UUID)
        telemetryChar = clusterSvc?.getCharacteristic(BleConstants.TELEMETRY_CHAR_UUID)
        appControlChar = clusterSvc?.getCharacteristic(BleConstants.APP_CONTROL_CHAR_UUID)

        val batterySvc = gatt.getService(BleConstants.BATTERY_SERVICE_UUID)
        batteryChar = batterySvc?.getCharacteristic(BleConstants.BATTERY_LEVEL_CHAR_UUID)

        return DiscoveredServices(
            hasNav = navChar != null,
            hasTelemetry = telemetryChar != null,
            hasBattery = batteryChar != null
        )
    }

    @SuppressLint("MissingPermission")
    override fun prepareEnableNotifications(
        charUuid: UUID,
        label: String
    ): NotificationPrepResult {
        val characteristic = characteristicFor(charUuid)
            ?: return NotificationPrepResult.Failed("Missing characteristic for $label")
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            return NotificationPrepResult.Failed("setCharacteristicNotification failed for $label")
        }
        if (characteristic.getDescriptor(BleConstants.CCCD_UUID) == null) {
            return NotificationPrepResult.Failed("Missing 0x2902 CCCD on $label")
        }
        return NotificationPrepResult.Ready(
            BleGattQueue.Operation.WriteDescriptor(
                targetUuid = charUuid,
                payload = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                label = label
            )
        )
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        if (closed) return
        closed = true
        navChar = null
        telemetryChar = null
        appControlChar = null
        batteryChar = null
        try {
            if (BlePermissions.hasConnectPermission(appContext)) {
                gatt.disconnect()
            }
        } catch (_: SecurityException) {
        }
        try {
            gatt.close()
        } catch (_: SecurityException) {
        }
    }

    private fun characteristicFor(uuid: UUID): BluetoothGattCharacteristic? = when (uuid) {
        BleConstants.NAV_FRAME_CHAR_UUID -> navChar
        BleConstants.TELEMETRY_CHAR_UUID -> telemetryChar
        BleConstants.APP_CONTROL_CHAR_UUID -> appControlChar
        BleConstants.BATTERY_LEVEL_CHAR_UUID -> batteryChar
        else -> null
    }
}