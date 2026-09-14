// **BluetoothLeManager.kt (V8.13 - Add Alarm Support & Error Handling)**
package com.example.medicationreminderapp

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton

@SuppressLint("MissingPermission")
@Singleton
class BluetoothLeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: AppRepository
) {

    private val listeners = CopyOnWriteArraySet<BleListener>()

    fun addListener(listener: BleListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: BleListener) {
        listeners.remove(listener)
    }

    /** Dispatch all callbacks without allowing one screen to replace another. */
    private fun forEachListener(action: (BleListener) -> Unit) {
        listeners.forEach { registeredListener ->
            try {
                action(registeredListener)
            } catch (exception: Exception) {
                Log.w(TAG, "BLE listener callback failed", exception)
            }
        }
    }

    // Internal compatibility proxy: existing callback code can call listener?.
    // while the proxy fans the event out to every registered screen.
    private val listener: BleListener = object : BleListener {
        override fun onStatusUpdate(messageResId: Int, vararg formatArgs: Any) =
            forEachListener { it.onStatusUpdate(messageResId, *formatArgs) }
        override fun onDeviceConnected() = forEachListener { it.onDeviceConnected() }
        override fun onDeviceDisconnected() = forEachListener { it.onDeviceDisconnected() }
        override fun onReconnectStarted() = forEachListener { it.onReconnectStarted() }
        override fun onReconnectFailed() = forEachListener { it.onReconnectFailed() }
        override fun onProtocolVersionReported(version: Int) = forEachListener { it.onProtocolVersionReported(version) }
        override fun onMedicationTaken(slotNumber: Int) = forEachListener { it.onMedicationTaken(slotNumber) }
        override fun onBoxStatusUpdate(slotMask: Byte) = forEachListener { it.onBoxStatusUpdate(slotMask) }
        override fun onTimeSyncAcknowledged() = forEachListener { it.onTimeSyncAcknowledged() }
        override fun onEngineeringModeUpdate(isEngineeringMode: Boolean) =
            forEachListener { it.onEngineeringModeUpdate(isEngineeringMode) }
        override fun onSensorData(temperature: Float, humidity: Float) =
            forEachListener { it.onSensorData(temperature, humidity) }
        override fun onHistoricSensorData(timestamp: Long, temperature: Float, humidity: Float) =
            forEachListener { it.onHistoricSensorData(timestamp, temperature, humidity) }
        override fun onHistoricDataComplete() = forEachListener { it.onHistoricDataComplete() }
        override fun onWifiStatusUpdate(status: Int) = forEachListener { it.onWifiStatusUpdate(status) }
        override fun onError(errorCode: Int) = forEachListener { it.onError(errorCode) }
        override fun onOtaProgressUpdate(progress: Int) = forEachListener { it.onOtaProgressUpdate(progress) }
    }

    interface BleListener {
        fun onStatusUpdate(@StringRes messageResId: Int, vararg formatArgs: Any)
        fun onDeviceConnected()
        fun onDeviceDisconnected()
        fun onReconnectStarted()
        fun onReconnectFailed()
        fun onProtocolVersionReported(version: Int)
        fun onMedicationTaken(slotNumber: Int)
        fun onBoxStatusUpdate(slotMask: Byte)
        fun onTimeSyncAcknowledged()
        fun onEngineeringModeUpdate(isEngineeringMode: Boolean)
        fun onSensorData(temperature: Float, humidity: Float)
        fun onHistoricSensorData(timestamp: Long, temperature: Float, humidity: Float)
        fun onHistoricDataComplete()
        fun onWifiStatusUpdate(status: Int)
        fun onError(errorCode: Int)
        fun onOtaProgressUpdate(progress: Int)
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy(LazyThreadSafetyMode.NONE) {
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothManager.adapter
    }

    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private val handler = Handler(Looper.getMainLooper())
    // Every GATT write is serialized on the main handler.  Android permits only
    // one outstanding write per connection; an ArrayDeque also lets OTA give its
    // next chunk priority without allocating the complete image as commands.
    private val commandQueue = ArrayDeque<ByteArray>()
    private var currentCommand: ByteArray? = null
    private var commandTimeout: Runnable? = null
    private var notificationSetupTimeout: Runnable? = null
    private var isCommandInProgress = false
    private var notificationsEnabled = false
    private var servicesDiscoveryStarted = false
    private var protocolVersion: Int = 1

    private var otaFirmware: ByteArray? = null
    private var otaOffset = 0
    private var otaBytesSent = 0
    private var otaInProgress = false
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastStabilityWarningAt = mutableMapOf<Int, Long>()

    private var shouldAutoReconnect = false
    private var lastConnectedDevice: BluetoothDevice? = null
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var reconnectAttempts = 0
    private val maxReconnectAttempts = 5
    private val reconnectDelayMillis = 5000L

    companion object {
        private const val TAG = "BluetoothLeManager"
        private const val DEVICE_NAME = "SmartMedBox"
        private val SERVICE_UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        private val WRITE_CHARACTERISTIC_UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        private val NOTIFY_CHARACTERISTIC_UUID = UUID.fromString("c8c7c599-809c-43a5-b825-1038aa349e5d")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val STABILITY_NOTIFICATION_CHANNEL_ID = "medication_stability_channel"
        private const val COMMAND_TIMEOUT_MILLIS = 5_000L
        private const val OTA_CHUNK_SIZE = 16
        private const val STABILITY_WARNING_INTERVAL_MILLIS = 15 * 60 * 1000L

    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val deviceAddress = gatt.device.address
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Connected to $deviceAddress")
                stopReconnectSequence()
                lastConnectedDevice = gatt.device
                handler.post {
                    if (this@BluetoothLeManager.gatt !== gatt) return@post
                    servicesDiscoveryStarted = false
                    notificationsEnabled = false
                    notificationSetupTimeout?.let(handler::removeCallbacks)
                    notificationSetupTimeout = Runnable {
                        if (!notificationsEnabled && this@BluetoothLeManager.gatt === gatt) {
                            listener?.onStatusUpdate(R.string.ble_status_service_discovery_failed)
                            disconnect()
                        }
                    }.also { handler.postDelayed(it, 10_000L) }
                    // Wi-Fi credentials can be larger than the default 20-byte
                    // ATT payload.  Negotiate before discovering services.
                    val mtuRequested = gatt.requestMtu(247)
                    if (!mtuRequested) discoverServicesIfNeeded(gatt)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "Disconnected from $deviceAddress with status: $status")
                if (this@BluetoothLeManager.gatt !== gatt) {
                    gatt.close()
                    return
                }
                // The callback can report a disconnect before services are
                // discovered; it is still an unexpected connection loss.
                val wasConnected = this@BluetoothLeManager.gatt === gatt
                cleanupConnection()
                handler.post { listener?.onDeviceDisconnected() }

                if (wasConnected && shouldAutoReconnect) {
                    Log.i(TAG, "Unexpected disconnect detected. Starting reconnect sequence.")
                    startReconnectSequence()
                }
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Connection state change error: $status")
                if (this@BluetoothLeManager.gatt === gatt) cleanupConnection()
                handler.post { listener?.onStatusUpdate(R.string.ble_status_connect_error, status) }
                handler.post { listener?.onDeviceDisconnected() }

                if (shouldAutoReconnect) {
                    Log.i(TAG, "Connection error. Starting reconnect sequence.")
                    startReconnectSequence()
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "MTU negotiation failed: $status; using default MTU")
                }
                discoverServicesIfNeeded(gatt)
            }
        }

        private fun discoverServicesIfNeeded(gatt: BluetoothGatt) {
            if (this@BluetoothLeManager.gatt !== gatt || servicesDiscoveryStarted) return
            servicesDiscoveryStarted = true
            if (!gatt.discoverServices()) {
                servicesDiscoveryStarted = false
                handler.post { listener?.onStatusUpdate(R.string.ble_status_service_discovery_failed) }
                cleanupConnection()
            }
        }


        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val service = gatt.getService(SERVICE_UUID)
                if (service == null) {
                    Log.e(TAG, "Service not found: $SERVICE_UUID")
                    handler.post { listener?.onStatusUpdate(R.string.ble_status_service_not_found) }
                    disconnect()
                    return
                }
                notificationsEnabled = false
                writeCharacteristic = service.getCharacteristic(WRITE_CHARACTERISTIC_UUID)
                notifyCharacteristic = service.getCharacteristic(NOTIFY_CHARACTERISTIC_UUID)
                if (writeCharacteristic == null || notifyCharacteristic == null) {
                    Log.e(TAG, "Characteristics not found")
                    handler.post { listener?.onStatusUpdate(R.string.ble_status_char_not_found) }
                    disconnect()
                    return
                }
                handler.post { listener?.onStatusUpdate(R.string.ble_status_enabling_notifications) }
                enableNotifications(gatt)
            } else {
                Log.e(TAG, "Service discovery failed: $status")
                handler.post { listener?.onStatusUpdate(R.string.ble_status_service_discovery_failed, status) }
                disconnect()
            }
        }

        private fun enableNotifications(gatt: BluetoothGatt) {
            notifyCharacteristic?.let { char ->
                gatt.setCharacteristicNotification(char, true)
                val descriptor = char.getDescriptor(CCCD_UUID)
                if (descriptor == null) {
                    // Some peripherals expose notification support without a
                    // discoverable CCCD.  Do not wait forever for a callback that
                    // can never arrive.
                    notificationsReady(gatt)
                    return
                }
                notificationSetupTimeout?.let(handler::removeCallbacks)
                notificationSetupTimeout = Runnable {
                    if (this@BluetoothLeManager.gatt === gatt) {
                        Log.e(TAG, "Notification descriptor write timed out")
                        listener?.onStatusUpdate(R.string.ble_status_notification_enable_failed)
                        disconnect()
                    }
                }.also { handler.postDelayed(it, COMMAND_TIMEOUT_MILLIS) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        gatt.writeDescriptor(descriptor)
                    }
                }
            }
        }

        private fun notificationsReady(gatt: BluetoothGatt) {
            if (this@BluetoothLeManager.gatt !== gatt) return
            notificationSetupTimeout?.let(handler::removeCallbacks)
            notificationSetupTimeout = null
            notificationsEnabled = true
            Log.d(TAG, "Notifications enabled. Connection fully established.")
            reconnectAttempts = 0
            handler.post {
                listener?.onStatusUpdate(R.string.ble_status_notifications_enabled)
                listener?.onDeviceConnected()
            }
            requestProtocolVersion()
            enableRealtimeSensorData()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
            if (gatt == null || gatt !== this@BluetoothLeManager.gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                notificationsReady(gatt)
            } else {
                Log.e(TAG, "Descriptor write failed: $status")
                notificationSetupTimeout?.let(handler::removeCallbacks)
                notificationSetupTimeout = null
                handler.post { listener?.onStatusUpdate(R.string.ble_status_notification_enable_failed, status) }
                disconnect()
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?, status: Int) {
            handler.post {
                if (gatt != null && gatt !== this@BluetoothLeManager.gatt) return@post
                val completedCommand = currentCommand
                commandTimeout?.let(handler::removeCallbacks)
                commandTimeout = null
                currentCommand = null
                isCommandInProgress = false

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.e(TAG, "Characteristic write failed: $status")
                    commandQueue.clear()
                    abortOta()
                    listener?.onStatusUpdate(R.string.ble_status_write_failed)
                    return@post
                }

                when (completedCommand?.firstOrNull()?.toInt()?.and(0xFF)) {
                    0x50 -> queueNextOtaChunk()
                    0x51 -> {
                        otaBytesSent += (completedCommand.size - 1).coerceAtLeast(0)
                        val total = otaFirmware?.size ?: 0
                        if (total > 0) {
                            listener?.onOtaProgressUpdate((otaBytesSent * 100L / total).toInt().coerceAtMost(99))
                        }
                        queueNextOtaChunk()
                    }
                    0x52 -> {
                        listener?.onOtaProgressUpdate(100)
                        abortOta()
                        return@post
                    }
                }
                processNextCommand()
            }
        }

        @Deprecated("Used for Android versions prior to 13 (TIRAMISU)")
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleIncomingData(characteristic.value)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleIncomingData(value)
        }

        private fun handleIncomingData(data: ByteArray) {
            if (data.isEmpty()) return
            val hexString = data.joinToString("") { "%02x".format(it) }
            Log.d(TAG, "RX: $hexString")

            when (data[0].toInt() and 0xFF) {
                0x71 -> {
                    if (data.size > 1) {
                        protocolVersion = data[1].toInt()
                        Log.d(TAG, "Protocol Version: $protocolVersion")
                        handler.post { listener?.onProtocolVersionReported(protocolVersion) }
                    }
                }
                0x80 -> { if (data.size > 1) handler.post { listener?.onBoxStatusUpdate(data[1]) } }
                0x81 -> {
                    val slot = data.getOrNull(1)?.toInt()?.and(0xFF)
                    if (slot != null && slot in 1..8) {
                        handler.post { listener?.onMedicationTaken(slot) }
                    } else {
                        Log.w(TAG, "Ignoring invalid reported slot: $slot")
                    }
                }
                0x82 -> { handler.post { listener?.onTimeSyncAcknowledged() } }
                0x83 -> {
                    if (data.size > 1) handler.post { listener?.onEngineeringModeUpdate(data[1].toInt() == 0x01) }
                }
                0x84 -> {
                    if (data.size > 1) {
                        val wifiStatus = data[1].toInt()
                        Log.d(TAG, "Wi-Fi Status Update: $wifiStatus")
                        handler.post { listener?.onWifiStatusUpdate(wifiStatus) }
                    }
                }
                0x90 -> {
                    if (data.size >= 5) {
                        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                        val temperature = buffer.getShort(1) / 100.0f
                        val humidity = buffer.getShort(3) / 100.0f
                        Log.d(TAG, "Realtime Sensor (V2): T=$temperature, H=$humidity")
                        handler.post { listener?.onSensorData(temperature, humidity) }
                        checkMedicationStability(temperature, humidity)
                    }
                }
                0x91 -> {
                    if (protocolVersion >= 2) {
                        if (data.size < 9 || (data.size - 1) % 8 != 0) {
                            Log.w(TAG, "Invalid V2 historic data size: ${data.size}")
                            return
                        }
                        val numRecords = (data.size - 1) / 8
                        if (numRecords > 5) return

                        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until numRecords) {
                            val offset = 1 + i * 8
                            val timestamp = buffer.getInt(offset).toLong()
                            val temp = buffer.getShort(offset + 4) / 100.0f
                            val hum = buffer.getShort(offset + 6) / 100.0f
                            Log.d(TAG, "Historic(V2) [$i]: TS=$timestamp, T=$temp, H=$hum")
                            handler.post { listener?.onHistoricSensorData(timestamp, temp, hum) }
                            checkMedicationStability(temp, hum)
                        }
                    } else {
                        if (data.size < 9) {
                             Log.w(TAG, "Invalid V1 historic data size: ${data.size}")
                             return
                        }
                        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                        val timestamp = buffer.getInt(1).toLong()
                        val temp = buffer.getShort(5) / 100.0f
                        val hum = buffer.getShort(7) / 100.0f
                        Log.d(TAG, "Historic(V1): TS=$timestamp, T=$temp, H=$hum")
                        handler.post { listener?.onHistoricSensorData(timestamp, temp, hum) }
                        checkMedicationStability(temp, hum)
                    }
                }
                0x92 -> {
                    Log.d(TAG, "Historic data sync complete")
                    handler.post { listener?.onHistoricDataComplete() }
                }
                0xEE -> {
                    if (data.size > 1) {
                        val errorCode = data[1].toInt()
                        val errorMsg = when(errorCode) {
                            0x02 -> "感測器錯誤"
                            0x03 -> "未知指令 (0x03)"
                            0x04 -> "存取錯誤 (0x04)"
                            0x05 -> "長度錯誤 (0x05)"
                            else -> "未知錯誤: $errorCode"
                        }
                        Log.e(TAG, "Device Error: $errorMsg")
                        handler.post {
                            listener?.onStatusUpdate(R.string.ble_status_device_error, errorMsg)
                            listener?.onError(errorCode)
                        }
                    }
                }
            }
        }
    }

    private fun checkMedicationStability(temperature: Float, humidity: Float) {
        ioScope.launch {
            val medications = repository.medicationList.first()
            for (med in medications) {
                val minTemp = med.minTemp
                val maxTemp = med.maxTemp
                val minHumidity = med.minHumidity
                val maxHumidity = med.maxHumidity

                if (minTemp != null && temperature < minTemp) {
                    sendStabilityWarningNotification(med, "Temperature too low", temperature)
                } else if (maxTemp != null && temperature > maxTemp) {
                    sendStabilityWarningNotification(med, "Temperature too high", temperature)
                } else if (minHumidity != null && humidity < minHumidity) {
                    sendStabilityWarningNotification(med, "Humidity too low", humidity)
                } else if (maxHumidity != null && humidity > maxHumidity) {
                    sendStabilityWarningNotification(med, "Humidity too high", humidity)
                }
            }
        }
    }

    private fun sendStabilityWarningNotification(med: Medication, reason: String, value: Float) {
        val now = System.currentTimeMillis()
        val shouldNotify = synchronized(lastStabilityWarningAt) {
            val previous = lastStabilityWarningAt[med.id] ?: 0L
            if (now - previous < STABILITY_WARNING_INTERVAL_MILLIS) {
                false
            } else {
                lastStabilityWarningAt[med.id] = now
                true
            }
        }
        if (!shouldNotify) return

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = STABILITY_NOTIFICATION_CHANNEL_ID
        val channelName = context.getString(R.string.medication_stability_alert_channel_name)
        val notificationId = med.id + 1000 // Offset to avoid collision with other notifications

        val channel = NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_HIGH)
        channel.description = context.getString(R.string.medication_stability_alert_channel_description)
        notificationManager.createNotificationChannel(channel)

        val title = context.getString(R.string.medication_stability_alert_title, med.name)
        val text = context.getString(R.string.medication_stability_alert_text, reason, value)

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        notificationManager.notify(notificationId, notification)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (result.device.name == DEVICE_NAME) {
                stopScan()
                Log.d(TAG, "Found device: ${result.device.address}")
                handler.post { listener?.onStatusUpdate(R.string.ble_status_found_connecting) }
                connect(result.device)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            Log.e(TAG, "Scan failed: $errorCode")
            handler.post { listener?.onStatusUpdate(R.string.ble_status_scan_failed, errorCode) }
        }
    }

    fun startScan() {
        handler.post {
            if (isScanning) return@post
            val scanner = bluetoothAdapter?.bluetoothLeScanner
            if (bluetoothAdapter?.isEnabled != true || scanner == null) {
                listener?.onStatusUpdate(R.string.ble_status_scan_failed)
                return@post
            }
            listener?.onStatusUpdate(R.string.ble_status_scanning)
            isScanning = true
            handler.postDelayed({
                if (isScanning) {
                    stopScan()
                    listener?.onStatusUpdate(R.string.ble_status_scan_timeout)
                }
            }, 10000)
            val scanSettings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, scanSettings, scanCallback)
        }
    }

    private fun stopScan() {
        if (!isScanning) return
        isScanning = false
        if (bluetoothAdapter?.isEnabled == true) {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        }
    }

    private fun connect(device: BluetoothDevice) {
        handler.post {
            shouldAutoReconnect = true
            gatt?.close()
            cleanupConnection()
            gatt = device.connectGatt(context, false, gattCallback)
        }
    }

    fun disconnect() {
        handler.post {
            shouldAutoReconnect = false
            stopReconnectSequence()
            val activeGatt = gatt
            if (activeGatt == null) {
                cleanupConnection()
            } else {
                activeGatt.disconnect()
            }
        }
    }

    fun isConnected(): Boolean {
        return gatt != null && writeCharacteristic != null && notifyCharacteristic != null && notificationsEnabled
    }

    private fun sendCommand(command: ByteArray) {
        val hexString = command.joinToString("") { "%02x".format(it) }
        Log.d(TAG, "TX: $hexString")
        handler.post {
            commandQueue.addLast(command)
            processNextCommand()
        }
    }

    /** Must only be called on [handler]'s thread. */
    private fun processNextCommand() {
        if (isCommandInProgress || commandQueue.isEmpty()) return
        val activeGatt = gatt
        val activeCharacteristic = writeCharacteristic
        if (!notificationsEnabled || activeGatt == null || activeCharacteristic == null) return

        val command = commandQueue.removeFirst()
        currentCommand = command
        isCommandInProgress = true

        val writeStarted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activeGatt.writeCharacteristic(
                activeCharacteristic,
                command,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                activeCharacteristic.value = command
                activeCharacteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                activeGatt.writeCharacteristic(activeCharacteristic)
            }
        }

        if (!writeStarted) {
            Log.e(TAG, "BluetoothGatt rejected characteristic write")
            currentCommand = null
            isCommandInProgress = false
            commandQueue.clear()
            abortOta()
            listener?.onStatusUpdate(R.string.ble_status_write_failed)
            return
        }

        val expectedCommand = command
        commandTimeout = Runnable {
            if (isCommandInProgress && currentCommand === expectedCommand) {
                Log.e(TAG, "Characteristic write timed out")
                currentCommand = null
                isCommandInProgress = false
                commandQueue.clear()
                abortOta()
                listener?.onStatusUpdate(R.string.ble_status_write_failed)
                // A timed-out GATT operation is not safe to reuse.  Disconnect
                // and let the normal reconnect sequence establish a clean link.
                activeGatt.disconnect()
            }
        }.also { handler.postDelayed(it, COMMAND_TIMEOUT_MILLIS) }
    }

    private fun startReconnectSequence() {
        if (reconnectAttempts == 0) {
            handler.post { listener?.onReconnectStarted() }
        }

        if (reconnectAttempts < maxReconnectAttempts) {
            reconnectAttempts++
            Log.d(TAG, "Scheduling reconnect attempt $reconnectAttempts in ${reconnectDelayMillis}ms")
            reconnectHandler.postDelayed({
                lastConnectedDevice?.let { device ->
                    Log.i(TAG, "Attempting to reconnect to ${device.address} (Attempt $reconnectAttempts/$maxReconnectAttempts)")
                    gatt = device.connectGatt(context, false, gattCallback)
                } ?: run {
                    Log.e(TAG, "Cannot reconnect, no last connected device.")
                    handler.post { listener?.onReconnectFailed() }
                }
            }, reconnectDelayMillis)
        } else {
            Log.e(TAG, "Reconnect failed after $maxReconnectAttempts attempts.")
            reconnectAttempts = 0
            handler.post { listener?.onReconnectFailed() }
        }
    }

    private fun stopReconnectSequence() {
        Log.d(TAG, "Stopping reconnect sequence.")
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnectAttempts = 0
    }

    private fun cleanupConnection() {
        commandTimeout?.let(handler::removeCallbacks)
        commandTimeout = null
        notificationSetupTimeout?.let(handler::removeCallbacks)
        notificationSetupTimeout = null
        currentCommand = null
        gatt?.close()
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        notificationsEnabled = false
        servicesDiscoveryStarted = false
        isCommandInProgress = false
        commandQueue.clear()
        abortOta()
        protocolVersion = 1
    }

    /** Clear the in-memory OTA state without retaining a firmware image. */
    private fun abortOta(clearQueue: Boolean = true) {
        otaFirmware = null
        otaOffset = 0
        otaBytesSent = 0
        otaInProgress = false
        if (clearQueue) commandQueue.clear()
    }

    /** Queue exactly one next OTA packet; the write callback queues the next. */
    private fun queueNextOtaChunk() {
        val firmware = otaFirmware ?: return
        if (!otaInProgress) return
        if (otaOffset < firmware.size) {
            val end = minOf(otaOffset + OTA_CHUNK_SIZE, firmware.size)
            val chunk = byteArrayOf(0x51.toByte()) + firmware.copyOfRange(otaOffset, end)
            otaOffset = end
            commandQueue.addFirst(chunk)
        } else {
            commandQueue.addFirst(byteArrayOf(0x52.toByte()))
        }
    }

    fun requestProtocolVersion() {
        sendCommand(byteArrayOf(0x01.toByte()))
    }

    fun enableRealtimeSensorData() {
        sendCommand(byteArrayOf(0x32.toByte()))
        Log.d(TAG, "TX: Enable Realtime ENV")
    }

    fun syncTime() {
        val now = java.util.Calendar.getInstance()
        val command = byteArrayOf(
            0x11.toByte(),
            (now.get(java.util.Calendar.YEAR) - 2000).toByte(),
            (now.get(java.util.Calendar.MONTH) + 1).toByte(),
            now.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            now.get(java.util.Calendar.HOUR_OF_DAY).toByte(),
            now.get(java.util.Calendar.MINUTE).toByte(),
            now.get(java.util.Calendar.SECOND).toByte()
        )
        sendCommand(command)
    }

    fun sendWifiCredentials(ssid: String, pass: String) {
        val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
        val passBytes = pass.toByteArray(Charsets.UTF_8)
        // The firmware uses one-byte lengths.  Reject malformed/oversized
        // payloads instead of silently wrapping a length byte.
        if (ssidBytes.isEmpty() || ssidBytes.size > 32 || passBytes.size > 64) {
            handler.post { listener?.onStatusUpdate(R.string.ble_status_write_failed) }
            return
        }
        val command = ByteArray(3 + ssidBytes.size + passBytes.size)
        command[0] = 0x12.toByte()
        command[1] = ssidBytes.size.toByte()
        System.arraycopy(ssidBytes, 0, command, 2, ssidBytes.size)
        command[2 + ssidBytes.size] = passBytes.size.toByte()
        System.arraycopy(passBytes, 0, command, 3 + ssidBytes.size, passBytes.size)
        sendCommand(command)
    }

    fun setAlarm(slot: Int, hour: Int, minute: Int, enable: Boolean) {
        if (slot !in 1..8 || hour !in 0..23 || minute !in 0..59) {
            Log.w(TAG, "Ignoring invalid alarm: slot=$slot time=$hour:$minute")
            return
        }
        // Firmware packet: opcode, slot(1..8), hour, minute, enable.
        val command = byteArrayOf(
            0x41.toByte(),
            slot.toByte(),
            hour.toByte(),
            minute.toByte(),
            if (enable) 1.toByte() else 0.toByte()
        )
        sendCommand(command)
        Log.d(TAG, "TX: Set Alarm Slot $slot to $hour:$minute, Enable: $enable")
    }

    fun guidePillbox(slot: Int) {
        if (slot !in 1..8) {
            Log.w(TAG, "Ignoring invalid guide slot: $slot")
            return
        }
        val command = byteArrayOf(0x42.toByte(), slot.toByte())
        sendCommand(command)
        Log.d(TAG, "TX: Guide to slot #$slot")
    }

    @Suppress("unused")
    fun setEngineeringMode(enable: Boolean) {
        val command = byteArrayOf(0x13.toByte(), if (enable) 0x01.toByte() else 0x00.toByte())
        sendCommand(command)
        Toast.makeText(context, "工程模式狀態已發送", Toast.LENGTH_SHORT).show()
    }

    fun requestEngineeringModeStatus() {
        sendCommand(byteArrayOf(0x14.toByte()))
    }

    fun startOtaUpdate(firmware: ByteArray) {
        if (firmware.isEmpty() || firmware.size > Int.MAX_VALUE) {
            handler.post { listener?.onStatusUpdate(R.string.ble_status_write_failed) }
            return
        }
        handler.post {
            if (otaInProgress) return@post
            if (!isConnected()) {
                listener?.onStatusUpdate(R.string.ble_status_write_failed)
                return@post
            }

            // Keep one image and at most one 16-byte packet in the command
            // queue.  The previous implementation materialized every chunk and
            // reported completion before any GATT write had succeeded.
            otaFirmware = firmware
            otaOffset = 0
            otaBytesSent = 0
            otaInProgress = true
            listener?.onOtaProgressUpdate(0)

            val startCommand = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
                .put(0x50.toByte())
                .putInt(firmware.size)
                .array()
            commandQueue.addLast(startCommand)
            processNextCommand()
        }
    }

    fun requestStatus() {
        sendCommand(byteArrayOf(0x20.toByte()))
    }

    fun requestEnvironmentData() {
        sendCommand(byteArrayOf(0x30.toByte()))
    }

    fun requestHistoricEnvironmentData() {
        sendCommand(byteArrayOf(0x31.toByte()))
    }
}
