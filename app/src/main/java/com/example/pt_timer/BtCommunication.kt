package com.example.pt_timer

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.Thread.sleep
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds


class BtCommunication(private val context: Context) {
    companion object {
        const val TAG = "BtCommunication"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val NORDIC_UART_SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NORDIC_UART_RX_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // write to device
        val NORDIC_UART_TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // notify from device
        val ISSC_UART_UUID: UUID = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val REQUEST_ENABLE_BT = 1
    }

    private val bluetoothManager: BluetoothManager =
        context.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var mmServerSocket: BluetoothSocket? = null
    private var btSerialInputStream: InputStream? = null
    private var btSerialOutputStream: OutputStream? = null
    private var workerThread: Thread? = null

    // BLE specific variables
    private var bluetoothGatt: BluetoothGatt? = null
    private var bleInputStream: BleInputStream? = null
    private var bleOutputStream: BleOutputStream? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var readCharacteristic: BluetoothGattCharacteristic? = null
    private var writeLatch: java.util.concurrent.CountDownLatch? = null
    private var isBleMode: Boolean = false
    private var pendingConnectionCallback: ((Boolean) -> Unit)? = null

    private val permissionRequestCode = 1001

    // Check if device is a BLE timer (FT100 through FT110)
    private fun isBleDevice(deviceName: String): Boolean {
        val regex = Regex("FT([0-9][0-9][0-9])", RegexOption.IGNORE_CASE)
        return regex.containsMatchIn(deviceName)
    }

    // Function to check if all necessary Bluetooth permissions are granted
    fun checkBlePermissions(): Boolean {
        val permissionsToRequest = mutableListOf<String>()

        // Android 12+ (API level 31 and above)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            addPermissionIfNeeded(permissionsToRequest, Manifest.permission.BLUETOOTH_CONNECT)
            addPermissionIfNeeded(permissionsToRequest, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            // For Android versions below Android 12 (Android 10 and 11)
            addPermissionIfNeeded(permissionsToRequest, Manifest.permission.BLUETOOTH_ADMIN)
            addPermissionIfNeeded(permissionsToRequest, Manifest.permission.BLUETOOTH)
            addPermissionIfNeeded(permissionsToRequest, Manifest.permission.ACCESS_FINE_LOCATION)
        }

        // If no permissions need to be requested, return true
        if (permissionsToRequest.isEmpty()) {
            return true
        }

        // Request the missing permissions
        if (context is Activity) {
            ActivityCompat.requestPermissions(
                context,
                permissionsToRequest.toTypedArray(),
                permissionRequestCode
            )
        }
        return false
    }

    private fun addPermissionIfNeeded(
        permissionsToRequest: MutableList<String>,
        permission: String
    ) {
        if (ContextCompat.checkSelfPermission(
                context,
                permission
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToRequest.add(permission)
        }
    }

    // Function to get paired Bluetooth devices
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun getPairedDevices(): List<String> {
        // Check permissions before proceeding
        if (!checkBlePermissions()) {
            // If permissions are not granted, return empty list
            return emptyList()
        }

        // Check if Bluetooth is supported and enabled
        if (bluetoothAdapter == null) {
            toastAndLog("Device does not support Bluetooth", logLevel = "Log.w")
            return emptyList()
        }

        if (!bluetoothAdapter.isEnabled) {
            toastAndLog("Bluetooth is disabled, please enable it.", logLevel = "Log.w")
            return emptyList()
        }

        // Fetch paired devices
        val pairedDevices = bluetoothAdapter.bondedDevices
        return pairedDevices.map { it.name }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun connectDevice(selectedDevice: String, onConnectionResult: (Boolean) -> Unit) {
        // Always cancel any lingering previous session or worker thread first
        cancel()

        if (bluetoothAdapter == null) {
            toastAndLog("Device doesn't support Bluetooth", logLevel = "Log.e")
            onConnectionResult(false)
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            val enableBtIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            if (context is Activity) {
                if (ActivityCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    context.startActivityForResult(enableBtIntent, REQUEST_ENABLE_BT)
                } else {
                    toastAndLog("BLUETOOTH_CONNECT permission not granted.", logLevel = "Log.w")
                    onConnectionResult(false)
                    return
                }
            }
        }

        scope.launch {
            if (selectedDevice.isEmpty()) {
                toastAndLog("No Bluetooth device selected.", logLevel = "Log.w")
                onConnectionResult(false)
                return@launch
            }

            // Check if this is the new BLE timer (FT100-FT110)
            if (isBleDevice(selectedDevice)) {
                Log.i(TAG, "Connecting to $selectedDevice using BLE mode.")
                connectBleDevice(selectedDevice, onConnectionResult)
                return@launch
            }

            // Otherwise, use Classic Bluetooth (SPP)
            Log.i(TAG, "Connecting to $selectedDevice using Classic BT mode.")

            // 1. Ensure we aren't discovering (canceling discovery is often the "fix")
            if (ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
                bluetoothAdapter.cancelDiscovery()
            }

            var deviceToConnect: BluetoothDevice? = null

            // 2. Retry lookup twice with a small delay
            repeat(5) { attempt ->
                deviceToConnect = bluetoothAdapter.bondedDevices.find { it.name == selectedDevice }
                if (deviceToConnect == null) {
                    toastAndLog(
                        message = "Warning: Bonded device lookup attempt ${attempt + 1} failed.",
                        logLevel = "Log.w"
                    )
                    kotlinx.coroutines.delay(2000.milliseconds) // Wait 2 second before retry
                }
            }

            if (deviceToConnect == null) {
                toastAndLog("ERROR: Device '$selectedDevice' not found in paired devices.", logLevel = "Log.e")
                onConnectionResult(false)
                return@launch
            }

            toastAndLog(message = "Connecting to device ${deviceToConnect.name} at ${deviceToConnect.address}...")

            try {
                // 2. Timeout for the actual connection attempt (10 seconds)
                val isConnected = withTimeoutOrNull(10000.milliseconds) {
                    try {
                        val socket: BluetoothSocket? =
                            deviceToConnect.createRfcommSocketToServiceRecord(SPP_UUID)
                        mmServerSocket = socket
                        mmServerSocket?.connect()
                        true
                    } catch (e: IOException) {
                        Log.e(TAG, "Socket connection failed", e)
                        false
                    }
                } ?: false

                if (isConnected) {
                    isBleMode = false
                    btSerialOutputStream = mmServerSocket?.outputStream
                    btSerialInputStream = mmServerSocket?.inputStream
                    onConnectionResult(true)
                } else {
                    toastAndLog(
                        "ERROR: Connection to ${deviceToConnect.name} timed out or failed.",
                        logLevel = "Log.e"
                    )
                    onConnectionResult(false)
                }
            } catch (_: Exception) {
                toastAndLog("Unexpected error during connection", logLevel = "Log.e")
                onConnectionResult(false)
            }
        }
    }

    @Suppress("DEPRECATION")
    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN])
    private suspend fun connectBleDevice(deviceName: String, onConnectionResult: (Boolean) -> Unit) {
        pendingConnectionCallback = onConnectionResult

        // Find device via bonded list or fresh BLE scan
        val deviceToConnect = findBleDevice(deviceName, 5000)
        if (deviceToConnect == null) {
            toastAndLog("ERROR: BLE Device '$deviceName' not found.", logLevel = "Log.e")
            pendingConnectionCallback?.invoke(false)
            pendingConnectionCallback = null
            return
        }

        Log.i(TAG, "connectBleDevice: found device ${deviceToConnect.address} (${deviceToConnect.name})")
        toastAndLog(message = "Connecting to BLE device $deviceName...")

        var createdGatt: BluetoothGatt? = null
        var serviceDiscoveryInitiated = false

        // Connect GATT with a timeout coroutine (12 seconds)
        val connectedSuccessfully = withTimeoutOrNull(12000.milliseconds) {
            suspendCancellableCoroutine { continuation ->
                val localCallback = object : BluetoothGattCallback() {
                    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        Log.i(TAG, "onConnectionStateChange: status=$status, newState=$newState")
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            Log.i(TAG, "Connected to BLE GATT server. Status: $status")
                            bluetoothGatt = gatt
                            refreshGattCache(gatt)
                            gatt.requestMtu(517)
                            gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

                            // Fallback timer for service discovery (1.5 seconds)
                            Handler(Looper.getMainLooper()).postDelayed({
                                if (!serviceDiscoveryInitiated) {
                                    serviceDiscoveryInitiated = true
                                    Log.i(TAG, "Initiating service discovery via fallback timer.")
                                    gatt.discoverServices()
                                }
                            }, 1500)
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            Log.i(TAG, "Disconnected from BLE GATT server. Status: $status")
                            if (isBleMode) {
                                toastAndLog("Disconnected: $deviceName", logLevel = "Log.e")
                            }
                            isBleMode = false
                            gatt.close()
                            if (bluetoothGatt == gatt) bluetoothGatt = null
                            if (continuation.isActive) {
                                continuation.resume(false)
                            }
                        }
                    }

                    private fun refreshGattCache(g: BluetoothGatt) {
                        try {
                            val localMethod = g.javaClass.getMethod("refresh")
                            localMethod.invoke(g)
                            Log.i(TAG, "GATT cache refreshed successfully.")
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to refresh GATT cache", e)
                        }
                    }

                    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                        Log.i(TAG, "onMtuChanged: mtu=$mtu, status=$status")
                        // Trigger service discovery immediately upon MTU completion (universal for Pixel 5 & Pixel 9)
                        if (!serviceDiscoveryInitiated) {
                            serviceDiscoveryInitiated = true
                            Log.i(TAG, "Initiating service discovery from onMtuChanged.")
                            gatt.discoverServices()
                        }
                    }

                    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        Log.i(TAG, "onServicesDiscovered: status=$status")
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            Log.i(TAG, "BLE services discovered successfully.")
                            var foundWrite = false
                            var foundRead = false

                            // 1. Try Nordic UART Service (NUS)
                            for (service in gatt.services) {
                                if (service.uuid.equals(NORDIC_UART_SERVICE_UUID) || service.characteristics.any { it.uuid.equals(
                                        NORDIC_UART_RX_UUID
                                    ) || it.uuid.equals(NORDIC_UART_TX_UUID) }) {
                                    for (characteristic in service.characteristics) {
                                        val charUuid = characteristic.uuid
                                        if (charUuid.equals(NORDIC_UART_RX_UUID)) {
                                            writeCharacteristic = characteristic
                                            foundWrite = true
                                            Log.i(TAG, "     [Assigned Nordic UART RX (Write) Characteristic: $charUuid]")
                                        } else if (charUuid.equals(NORDIC_UART_TX_UUID)) {
                                            readCharacteristic = characteristic
                                            foundRead = true
                                            Log.i(TAG, "     [Assigned Nordic UART TX (Notify) Characteristic: $charUuid]")

                                            gatt.setCharacteristicNotification(characteristic, true)
                                            val descriptor = characteristic.getDescriptor(CCCD_UUID)
                                            if (descriptor != null) {
                                                val descriptorValue = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                    gatt.writeDescriptor(descriptor, descriptorValue)
                                                } else {
                                                    descriptor.value = descriptorValue
                                                    gatt.writeDescriptor(descriptor)
                                                }
                                                Log.i(TAG, "     [Writing descriptor for Nordic TX: $charUuid]")
                                            }
                                        }
                                    }
                                    if (foundWrite && foundRead) break
                                }
                            }

                            // 2. Try Microchip ISSC Transparent UART if Nordic not fully found
                            if (!foundWrite || !foundRead) {
                                for (service in gatt.services) {
                                    for (characteristic in service.characteristics) {
                                        val charUuid = characteristic.uuid
                                        if (charUuid.equals(ISSC_UART_UUID)) {
                                            writeCharacteristic = characteristic
                                            readCharacteristic = characteristic
                                            foundWrite = true
                                            foundRead = true
                                            Log.i(TAG, "     [Assigned Bidirectional ISSC Characteristic: $charUuid]")

                                            gatt.setCharacteristicNotification(characteristic, true)
                                            val descriptor = characteristic.getDescriptor(CCCD_UUID)
                                            if (descriptor != null) {
                                                val props = characteristic.properties
                                                val descriptorValue = if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                                                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                                                } else {
                                                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                                }

                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                    gatt.writeDescriptor(descriptor, descriptorValue)
                                                } else {
                                                    descriptor.value = descriptorValue
                                                    gatt.writeDescriptor(descriptor)
                                                }
                                                Log.i(TAG, "     [Writing descriptor for ISSC: $charUuid]")
                                            }
                                            break
                                        }
                                    }
                                    if (foundWrite) break
                                }
                            }

                            // 3. Generic Fallback if neither Nordic nor ISSC matched
                            if (!foundWrite || !foundRead) {
                                for (service in gatt.services) {
                                    for (characteristic in service.characteristics) {
                                        val charUuid = characteristic.uuid
                                        val props = characteristic.properties
                                        if (!foundWrite && (props and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                                            writeCharacteristic = characteristic
                                            foundWrite = true
                                        }
                                        if (!foundRead && (props and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                                            readCharacteristic = characteristic
                                            foundRead = true
                                            gatt.setCharacteristicNotification(characteristic, true)
                                            val descriptor = characteristic.getDescriptor(CCCD_UUID)
                                            if (descriptor != null) {
                                                val descriptorValue = if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                                                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                                                } else {
                                                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                                }
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                    gatt.writeDescriptor(descriptor, descriptorValue)
                                                } else {
                                                    descriptor.value = descriptorValue
                                                    gatt.writeDescriptor(descriptor)
                                                }
                                                Log.i(TAG, "     [Writing descriptor fallback for: $charUuid]")
                                            }
                                            break
                                        }
                                    }
                                    if (foundWrite && foundRead) break
                                }
                            }

                            if (foundWrite && foundRead) {
                                isBleMode = true
                                bleInputStream = BleInputStream()
                                bleOutputStream = BleOutputStream { data ->
                                    writeBleData(data)
                                }
                                btSerialInputStream = bleInputStream
                                btSerialOutputStream = bleOutputStream
                                // We wait for onDescriptorWrite before resuming continuation
                            } else {
                                toastAndLog("ERROR: BLE UART characteristics not found on $deviceName", logLevel = "Log.e")
                                gatt.disconnect()
                                if (continuation.isActive) {
                                    continuation.resume(false)
                                }
                            }
                        } else {
                            Log.w(TAG, "onServicesDiscovered received: $status")
                            gatt.disconnect()
                            if (continuation.isActive) {
                                continuation.resume(false)
                            }
                        }
                    }

                    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                        Log.i(TAG, "onDescriptorWrite status: $status for descriptor: ${descriptor.uuid}")
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            Log.i(TAG, "BLE descriptor write success. Notifications/Indications active.")
                            //toastAndLog("BLE Connected successfully!")
                            if (continuation.isActive) {
                                continuation.resume(true)
                            }
                        } else {
                            Log.e(TAG, "BLE descriptor write failed with status: $status")
                            if (continuation.isActive) {
                                continuation.resume(false)
                            }
                        }
                    }

                    // For Android 13+ (API 33+)
                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                        if (value.isNotEmpty()) {
                            bleInputStream?.offer(value)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                        val data = characteristic.value
                        if (data != null && data.isNotEmpty()) {
                            bleInputStream?.offer(data)
                        }
                    }

                    // For Android 13+ (API 33+)
                    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                            bleInputStream?.offer(value)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            val data = characteristic.value
                            if (data != null && data.isNotEmpty()) {
                                bleInputStream?.offer(data)
                            }
                        }
                    }

                    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            Log.e(TAG, "BLE characteristic write failed with status: $status")
                        }
                        writeLatch?.countDown()
                    }
                }

                scope.launch(Dispatchers.Main) {
                    if (ActivityCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_CONNECT
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        toastAndLog("BLUETOOTH_CONNECT permission not granted.", logLevel = "Log.e")
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                        return@launch
                    }
                    Log.i(TAG, "Invoking connectGatt on device ${deviceToConnect.address} with TRANSPORT_LE")
                    // Use TRANSPORT_LE with autoConnect = false
                    createdGatt = deviceToConnect.connectGatt(context, false, localCallback, BluetoothDevice.TRANSPORT_LE)
                }

                continuation.invokeOnCancellation {
                    createdGatt?.disconnect()
                    createdGatt?.close()
                }
            }
        } ?: false

        if (!connectedSuccessfully) {
            toastAndLog("Connection failed: $deviceName off?", logLevel = "Log.e")
            createdGatt?.disconnect()
            createdGatt?.close()
            if (bluetoothGatt == createdGatt) bluetoothGatt = null
            isBleMode = false
        }

        pendingConnectionCallback?.invoke(connectedSuccessfully)
        pendingConnectionCallback = null
    }

    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN])
    private suspend fun findBleDevice(deviceName: String, timeoutMs: Long): BluetoothDevice? {
        // 1. Check bonded devices FIRST. If bonded, always use the bonded device reference!
        val bondedDevice = bluetoothAdapter?.bondedDevices?.find {
            try {
                it.name == deviceName || it.name?.contains(deviceName, ignoreCase = true) == true
            } catch (_: SecurityException) {
                false
            }
        }
        if (bondedDevice != null) {
            Log.i(TAG, "Found $deviceName in bonded devices: ${bondedDevice.address}")
            return bondedDevice
        }

        // 2. If not bonded, scan for it
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return null
        var foundDevice: BluetoothDevice? = null
        val latch = java.util.concurrent.CountDownLatch(1)

        val callback = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
                val device = result.device
                val name = try {
                    device.name
                } catch (_: SecurityException) {
                    null
                }
                val scanRecordName = result.scanRecord?.deviceName

                if (name == deviceName || name?.contains(deviceName, ignoreCase = true) == true ||
                    scanRecordName == deviceName || scanRecordName?.contains(deviceName, ignoreCase = true) == true ||
                    isBleDevice(name ?: "") || isBleDevice(scanRecordName ?: "")) {
                    foundDevice = device
                    latch.countDown()
                }
            }
        }

        try {
            Log.i(TAG, "Starting BLE scan for $deviceName...")
            scanner.startScan(callback)
            withTimeoutOrNull(timeoutMs.milliseconds) {
                withContext(Dispatchers.IO) {
                    latch.await()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "BLE scan error", e)
        } finally {
            try {
                scanner.stopScan(callback)
                Log.i(TAG, "Stopped BLE scan.")
            } catch (_: Exception) {}
        }

        return foundDevice
    }

    @Suppress("DEPRECATION")
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun writeBleData(data: ByteArray) {
        val gatt = bluetoothGatt ?: return
        val characteristic = writeCharacteristic ?: return

        val chunkSize = 20
        val writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        characteristic.writeType = writeType

        var offset = 0
        while (offset < data.size) {
            val length = minOf(chunkSize, data.size - offset)
            val chunk = data.copyOfRange(offset, offset + length)

            if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                writeLatch = java.util.concurrent.CountDownLatch(1)
            }

            val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, chunk, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.value = chunk
                gatt.writeCharacteristic(characteristic)
            }

            if (!success) {
                Log.e(TAG, "Failed to initiate write characteristic for chunk at offset $offset")
                break
            }

            if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                val written = writeLatch?.await(500, TimeUnit.MILLISECONDS) ?: true
                if (!written) {
                    Log.w(TAG, "Timeout waiting for onCharacteristicWrite at offset $offset")
                }
            } else {
                try {
                    sleep(15)
                } catch (_: InterruptedException) {}
            }

            offset += length
        }
        writeLatch = null
    }

    fun timerCommunication(
        packetToSend: ByteArray? = null,
        writeDelay: Long = 100,
        onDataReceived: (ByteArray) -> Unit,
        onConfirmationRequired: ((message: String, onConfirm: () -> Unit, onCancel: () -> Unit) -> Unit)? = null
    ) {
        var stopWorker = false
        var retryCount = 0

        fun getUnsignedByte(index: Int, convertBytes: ByteArray): Int =
            convertBytes[index].toInt() and 0xFF

        if (btSerialInputStream == null || btSerialOutputStream == null) {
            toastAndLog("ERROR: BT serial streams are not connected!", logLevel = "Log.e")
            return
        }
        workerThread = Thread {
            while (!Thread.currentThread().isInterrupted && !stopWorker) {
                sleep(200)
                try {
                    val bytesAvailable = btSerialInputStream!!.available()

                    when (bytesAvailable) {
                        0 -> {
                            Log.i(TAG, "Bytes available: 0")
                            if (isBleMode) {
                                btSerialOutputStream!!.write("R".toByteArray())
                                btSerialOutputStream!!.flush()
                            }
                            else
                                btSerialOutputStream!!.write("P".toByteArray())
                        }

                        1 -> {
                            Log.i(TAG, "Bytes available: 1")
                            if (!isBleMode)
                                btSerialOutputStream!!.write("s".toByteArray())
                        }

                        263 -> {
                            val packetBytes = ByteArray(bytesAvailable)
                            btSerialInputStream!!.read(packetBytes) // Empty buffer always
                            val buffer = String(packetBytes, charset("utf-8"))
                            Log.i(TAG, "Bytes available: 263, Buffer: $buffer")

                            // We must post it to the main thread to be safe
                            if (packetToSend == null) {  // only send in read mode
                                toastAndLog("Timer read.")
                                Handler(Looper.getMainLooper()).post {
                                    val processedPacket = packetBytes.drop(1).toByteArray()
                                    onDataReceived(processedPacket)
                                }
                                cancel()
                                stopWorker = true
                            }

                            // Write new data if packetToSend is not null
                            if (packetToSend != null) {
                                val currentPacket = packetBytes.drop(1).toByteArray()
                                val currentModelType = getUnsignedByte(1, currentPacket)
                                val writeModelType = getUnsignedByte(1, packetToSend)
                                val currentModelId = getUnsignedByte(2, currentPacket)
                                val writeModelId = getUnsignedByte(2, packetToSend)
                                val currentModelSet = getUnsignedByte(3, currentPacket)
                                val writeModelSet = getUnsignedByte(3, packetToSend)

                                if (currentModelId == writeModelId && currentModelType == writeModelType && currentModelSet == writeModelSet) {
                                    toastAndLog("Timer read and model validation OK. Writing...")
                                    Log.i(
                                        TAG,
                                        "All ok: Model type $writeModelType and model ID $writeModelId and model set $writeModelSet"
                                    )
                                    val writeResult = writeData(
                                        packetBytes = packetToSend,
                                        writeDelay = writeDelay
                                    )

                                    if (writeResult != "") {
                                        Handler(Looper.getMainLooper()).post {
                                            // Pass the current packet (containing battery/temp readings) back to UI
                                            onDataReceived(currentPacket)
                                        }
                                    }

                                    cancel()
                                    stopWorker = true
                                } else {
                                    val warningMessage = "Warning: Model doesn't match: \n" +
                                            "type: $currentModelType <> $writeModelType\n" +
                                            "id: $currentModelId <> $writeModelId\n" +
                                            "set: $currentModelSet <> $writeModelSet"
                                    Log.w(TAG, warningMessage)
                                    Handler(Looper.getMainLooper()).post {
                                        onConfirmationRequired?.invoke(
                                            warningMessage,
                                            {
                                                scope.launch {
                                                    val writeResult = writeData(
                                                        packetBytes = packetToSend,
                                                        writeDelay = writeDelay
                                                    )
                                                    if (writeResult != "") {
                                                        Handler(Looper.getMainLooper()).post {
                                                            // Pass the current packet (containing battery/temp readings) back to UI
                                                            onDataReceived(currentPacket)
                                                        }
                                                    }
                                                    cancel()
                                                }
                                            },
                                            {
                                                cancel()
                                            }
                                        )
                                    }
                                    // Crucially, we return here to stop the function from proceeding
                                    // to the cancel() call below, keeping the connection open.
                                    return@Thread
                                }
                            }
                        }
                        in 512..1024 -> {
                            Log.i(TAG, "Bytes available:  $bytesAvailable")
                            if (isBleMode) {
                                toastAndLog(message = "BLE mode read from FinTim $bytesAvailable!")
                                cancel()
                            }
                        }

                        else -> {
                            Log.i(TAG, "Bytes available: $bytesAvailable")
                            /*if (bytesAvailable > 263) {
                                val packetBytes = ByteArray(bytesAvailable)
                                btSerialInputStream!!.read(packetBytes)
                            }*/
                        }
                    }
                    retryCount += 1
                    if (retryCount > 100) {  // Abort after 20s of trying
                        val packetBytes = ByteArray(bytesAvailable)
                        if (bytesAvailable > 0) {
                            btSerialInputStream!!.read(packetBytes) // Empty buffer
                        }
                        toastAndLog(message = "ERROR: Timer communication failed! " +
                                              "Bytes available: $bytesAvailable, " +
                                              "Buffer: ${packetBytes.contentToString()}", logLevel = "Log.e"
                        )
                        cancel()
                        stopWorker = true
                    }
                } catch (_: IOException) {
                    cancel()
                    stopWorker = true
                }
            }
        }
        workerThread?.start()
    }

    fun writeData(packetBytes: ByteArray, writeDelay: Long = 100): String {
        var writeDataString = ""
        val buffer = String(packetBytes, charset("utf-8"))
        val moduloForWriteMessages = if (writeDelay > 200L) 20 else 50

        Log.i(TAG, "Writing data bytes: ${packetBytes.size}, buffer $buffer")

        // Start data dump with "D"
        sleep(1000)
        btSerialOutputStream!!.write("D".toByteArray())
        btSerialOutputStream!!.flush()
        sleep(1000)

        // Note that we are skipping the 0 position in the array.
        for (i in 1..252) {  //if this is 251 it doesn't complete and crashes?
            val value: Int = packetBytes[i].toInt()

            if ((i == 1) || (i.mod(moduloForWriteMessages) == 0)) {
                  toastAndLog("Writing $i")
            }
            btSerialOutputStream!!.write(value)
            btSerialOutputStream!!.flush()
            sleep(writeDelay)
        }

        // Verifying data (wait max 10s)
        for (i in 1..20) {
            sleep(500)
            val bytesAvailable = btSerialInputStream!!.available()
            Log.i(TAG, "$i, bytes available After write: $bytesAvailable")

            if (bytesAvailable == 256) {
                break
            }
        }
        val bytesAvailableAfterWrite = btSerialInputStream!!.available()
        if (bytesAvailableAfterWrite == 256) {
            val dataAfterWrite = ByteArray(bytesAvailableAfterWrite)
            btSerialInputStream!!.read(dataAfterWrite) // Empty buffer always

            // Convert data to integer string and verify it is the same as sent one
            for (i in 0..250) {
                writeDataString = writeDataString + dataAfterWrite[i].toInt().toString() + ","
                if (packetBytes[i+1] != dataAfterWrite[i]) {
                    writeDataString = ""
                    toastAndLog("Write verification failed!\nByte $i doesn't match: " +
                            "${packetBytes[i+1]} != ${dataAfterWrite[i]}", logLevel = "Log.e"
                    )
                    return writeDataString
                }
            }
            toastAndLog("Write successful!")
        } else {
            writeDataString = ""
            toastAndLog("Write verification failed! Only bytes available: " +
                        "$bytesAvailableAfterWrite", logLevel = "Log.e"
            )
        }
        return writeDataString
    }


    private fun toastAndLog(message: String, logLevel: String = "Log.i") {
        Handler(Looper.getMainLooper()).post {
            when (logLevel) {
                "Log.e" -> {
                    Log.e(TAG, message)
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }

                "Log.w" -> {
                    Log.w(TAG, message)
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }

                else -> {
                    Log.i(TAG, message)
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun cancel() {
        workerThread?.interrupt()
        workerThread = null
        bleInputStream?.clear()
        if (isBleMode) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                bluetoothGatt?.disconnect()
                bluetoothGatt?.close()
            }
            bluetoothGatt = null
            isBleMode = false
        } else {
            // Send " " to close the timer serial communication
            if (btSerialOutputStream != null) {
                try {
                    btSerialOutputStream!!.write(" ".toByteArray())
                    btSerialOutputStream!!.flush()
                } catch (_: Exception) {}
            }
            try {
                mmServerSocket?.close()
            } catch (e: IOException) {
                Log.e(TAG, "Could not close the connect socket", e)
            }
        }
    }
}

// Helper InputStream and OutputStream classes to bridge BLE GATT characteristics with standard stream I/O
class BleInputStream : InputStream() {
    private val queue = LinkedBlockingQueue<Byte>()

    fun offer(bytes: ByteArray) {
        for (b in bytes) {
            queue.offer(b)
        }
    }

    override fun read(): Int {
        val b = queue.poll(100, TimeUnit.MILLISECONDS)
        return b?.let { it.toInt() and 0xFF } ?: -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val first = queue.poll(100, TimeUnit.MILLISECONDS) ?: return -1
        b[off] = first
        var count = 1
        while (count < len) {
            val next = queue.poll() ?: break
            b[off + count] = next
            count++
        }
        return count
    }

    override fun available(): Int {
        return queue.size
    }



    fun clear() {
        queue.clear()
    }
}

class BleOutputStream(private val writeAction: (ByteArray) -> Unit) : OutputStream() {
    private val buffer = java.io.ByteArrayOutputStream()

    override fun write(b: Int) {
        buffer.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        buffer.write(b, off, len)
    }

    override fun flush() {
        val data = buffer.toByteArray()
        buffer.reset()
        if (data.isNotEmpty()) {
            writeAction(data)
        }
    }
}