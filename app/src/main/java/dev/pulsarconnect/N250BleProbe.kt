package dev.pulsarconnect

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper

@SuppressLint("MissingPermission")
class N250BleProbe(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onDevice: (NearbyBleDevice) -> Unit,
    private val onGattReport: (List<String>) -> Unit,
    private val onDeviceName: (BluetoothDevice, String, Int, String) -> Unit
) {
    private val appContext = context.applicationContext
    private val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var navigationCharacteristic: BluetoothGattCharacteristic? = null
    private var alertsCharacteristic: BluetoothGattCharacteristic? = null
    private var pendingNavigationFrame: ByteArray? = null
    private var activeNavigationInstruction: NavigationInstruction? = null
    private val navigationStreamRunnable = object : Runnable {
        override fun run() {
            val active = activeNavigationInstruction ?: return
            pendingNavigationFrame = OtcTbtPacketBuilder.build(active)
            flushNavigationFrame()
            handler.postDelayed(this, 800L)
        }
    }
    private var negotiatedMtu = 23
    private data class PendingBleWrite(
        val characteristic: BluetoothGattCharacteristic,
        val payload: ByteArray,
        val writeType: Int
    )
    private val writeQueue = java.util.ArrayDeque<PendingBleWrite>()
    private var writeInFlight = false
    private val writeTimeoutRunnable = Runnable { finishBleWrite() }
    private var scanning = false
    private var lastConnectedDevice: NearbyBleDevice? = null
    private var userRequestedDisconnect = false
    private var reconnectAttempt = 0
    private val reconnectRunnable = Runnable { reconnectLastDevice() }
    private val knownClassicNames = mutableMapOf<String, String>()
    private val classicDiscoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_FOUND) return
            val foundDevice = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val friendlyName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                ?.takeIf { it.isNotBlank() }
                ?: try { foundDevice.name?.takeIf { it.isNotBlank() } } catch (_: SecurityException) { null }
                ?: return
            val address = foundDevice.address
            val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
            knownClassicNames[address] = friendlyName
            val bluetoothClass = try { foundDevice.bluetoothClass } catch (_: SecurityException) { null }
            val deviceType = BluetoothDeviceClassifier.fromBluetoothClass(bluetoothClass)
            onDeviceName(foundDevice, friendlyName, rssi, deviceType)
        }
    }
    private val stopRunnable = Runnable { stopScan() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val device = result.device
            val record = result.scanRecord
            val name = record?.deviceName?.takeIf { it.isNotBlank() }
                ?: knownClassicNames[device.address]
                ?: device.name?.takeIf { it.isNotBlank() }
                ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) device.alias else null)?.takeIf { it.isNotBlank() }
                ?: "BLE device • ${device.address.takeLast(5)}"

            val advertisedType = BluetoothDeviceClassifier.fromAdvertisedServices(
                record?.serviceUuids?.map { it.uuid.toString() }.orEmpty()
            )
            val details = buildList {
                if (record?.deviceName.isNullOrBlank() && device.name.isNullOrBlank()) {
                    add("Name not advertised")
                }
                record?.manufacturerSpecificData?.let { data ->
                    if (data.size() > 0) {
                        val ids = (0 until data.size()).map { index ->
                            "0x%04X".format(data.keyAt(index))
                        }
                        add("Manufacturer ID: ${ids.joinToString()}")
                    }
                }
                record?.serviceUuids?.takeIf { it.isNotEmpty() }?.let { uuids ->
                    add("${uuids.size} advertised service(s)")
                }
            }.joinToString(" • ")

            handler.post {
                val bluetoothClass = try { device.bluetoothClass } catch (_: SecurityException) { null }
                val classicType = BluetoothDeviceClassifier.fromBluetoothClass(bluetoothClass)
                val resolvedType = if (classicType != "Unknown device") classicType else advertisedType
                onDevice(NearbyBleDevice(name, device.address, result.rssi, device, details, resolvedType))
            }
        }
        override fun onScanFailed(errorCode: Int) {
            handler.post { onStatus("BLE scan failed: $errorCode") }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onStatus("GATT connection error: $status")
                    g.close()
                    if (gatt === g) gatt = null
                    if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
                    return@post
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        handler.removeCallbacks(reconnectRunnable)
                        reconnectAttempt = 0
                        onStatus("Connected. Discovering GATT services…")
                        g.discoverServices()
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        onStatus("Disconnected")
                        g.close()
                        if (gatt === g) gatt = null
                        navigationCharacteristic = null
                        alertsCharacteristic = null
                        negotiatedMtu = 23
                        if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (gatt !== g) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
                if (negotiatedMtu >= 51) flushNavigationFrame()
                else onStatus("Connected, but cluster MTU is too small for navigation frames ($negotiatedMtu).")
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.NAVIGATION_UUID && status != BluetoothGatt.GATT_SUCCESS) {
                    onStatus("Navigation write failed: $status")
                }
                finishBleWrite()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onStatus("Service discovery failed: $status")
                    return@post
                }
                val otcService = g.getService(java.util.UUID.fromString(OtcTbtPacketBuilder.SERVICE_UUID))
                navigationCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.NAVIGATION_UUID))
                alertsCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.ALERTS_UUID))
                val nav = navigationCharacteristic
                val canWriteNavigation = nav != null && (
                    nav.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                    nav.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                )
                if (!canWriteNavigation) {
                    navigationCharacteristic = null
                    onStatus("GATT discovery complete. No verified navigation write characteristic found; no data was written.")
                } else {
                    onStatus("Bike connected. Navigation characteristic found; negotiating BLE MTU…")
                    try {
                        if (!g.requestMtu(185)) onStatus("Navigation characteristic found, but MTU negotiation could not start.")
                    } catch (e: Exception) {
                        onStatus("MTU negotiation failed: ${e.message}")
                    }
                }
                val report = mutableListOf<String>()
                g.services.forEach { service ->
                    report += "SERVICE ${service.uuid}"
                    service.characteristics.forEach { c ->
                        val p = c.properties
                        val flags = buildList {
                            if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("READ")
                            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("WRITE")
                            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WRITE_NO_RESPONSE")
                            if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("NOTIFY")
                            if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("INDICATE")
                        }.joinToString().ifBlank { "no standard properties" }
                        report += "  CHAR ${c.uuid} [$flags]"
                        c.descriptors.forEach { d -> report += "    DESC ${d.uuid}" }
                    }
                }
                onGattReport(report)
                if (navigationCharacteristic == null) onStatus("GATT discovery complete. Navigation characteristic unavailable; no data was written.")
            }
        }
    }

    fun startScan() {
        if (scanning) stopScan()
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || adapter?.isEnabled != true) {
            onStatus("Bluetooth unavailable or disabled")
            return
        }
        try {
            knownClassicNames.clear()
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(classicDiscoveryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(classicDiscoveryReceiver, filter)
            }
            scanner.startScan(null, ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
            scanning = true
            try { adapter?.cancelDiscovery(); adapter?.startDiscovery() } catch (_: SecurityException) { }
            onStatus("Scanning nearby Bluetooth devices…")
            handler.removeCallbacks(stopRunnable)
            handler.postDelayed(stopRunnable, 12_000L)
        } catch (e: SecurityException) {
            onStatus("Bluetooth permission missing: ${e.message}")
        } catch (e: Exception) {
            onStatus("Scan error: ${e.message}")
        }
    }

    fun stopScan() {
        handler.removeCallbacks(stopRunnable)
        if (!scanning) return
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        catch (_: SecurityException) { }
        try { if (adapter?.isDiscovering == true) adapter.cancelDiscovery() }
        catch (_: SecurityException) { }
        try { appContext.unregisterReceiver(classicDiscoveryReceiver) }
        catch (_: IllegalArgumentException) { }
        catch (_: SecurityException) { }
        finally { scanning = false }
        onStatus("Scan stopped")
    }

    fun connect(device: NearbyBleDevice) {
        stopScan()
        userRequestedDisconnect = true
        handler.removeCallbacks(reconnectRunnable)
        closeGattOnly()
        userRequestedDisconnect = false
        lastConnectedDevice = device
        reconnectAttempt = 0
        try {
            onStatus("Connecting to ${device.name}…")
            gatt = device.nativeDevice.connectGatt(
                appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: SecurityException) {
            onStatus("Bluetooth connect permission missing: ${e.message}")
        } catch (e: Exception) {
            onStatus("Connect error: ${e.message}")
        }
    }

    fun sendNavigation(instruction: NavigationInstruction) {
        activeNavigationInstruction = instruction
        handler.removeCallbacks(navigationStreamRunnable)
        pendingNavigationFrame = OtcTbtPacketBuilder.build(instruction)
        flushNavigationFrame()
        handler.postDelayed(navigationStreamRunnable, 800L)
    }

    fun sendWhatsAppAlert(sender: String) {
        val currentGatt = gatt ?: return
        val characteristic = alertsCharacteristic ?: return
        if (negotiatedMtu < 47) return
        val writable = characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        if (!writable) return
        val frame = OtcTbtPacketBuilder.buildWhatsAppAlert(sender)
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        enqueueBleWrite(characteristic, frame, writeType, priority = true)
    }

    fun stopNavigation() {
        activeNavigationInstruction = null
        handler.removeCallbacks(navigationStreamRunnable)
        pendingNavigationFrame = OtcTbtPacketBuilder.stop()
        flushNavigationFrame()
    }

    private fun flushNavigationFrame() {
        val characteristic = navigationCharacteristic ?: return
        val frame = pendingNavigationFrame ?: return
        if (negotiatedMtu < 51) return
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            onStatus("Navigation characteristic is not writable.")
            return
        }
        pendingNavigationFrame = null
        enqueueBleWrite(characteristic, frame, writeType)
    }

    private fun enqueueBleWrite(
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
        writeType: Int,
        priority: Boolean = false
    ) {
        if (characteristic.uuid.toString() == OtcTbtPacketBuilder.NAVIGATION_UUID) {
            writeQueue.removeIf { it.characteristic.uuid == characteristic.uuid }
        }
        val item = PendingBleWrite(characteristic, payload, writeType)
        if (priority) writeQueue.addFirst(item) else writeQueue.addLast(item)
        processNextBleWrite()
    }

    private fun processNextBleWrite() {
        if (writeInFlight) return
        val currentGatt = gatt ?: return
        val item = writeQueue.pollFirst() ?: return
        writeInFlight = true
        handler.removeCallbacks(writeTimeoutRunnable)
        try {
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                currentGatt.writeCharacteristic(item.characteristic, item.payload, item.writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                item.characteristic.writeType = item.writeType
                @Suppress("DEPRECATION")
                item.characteristic.value = item.payload
                @Suppress("DEPRECATION")
                currentGatt.writeCharacteristic(item.characteristic)
            }
            if (!started) {
                onStatus("Bluetooth write could not be queued.")
                finishBleWrite()
            } else {
                val timeout = if (item.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) 140L else 1500L
                handler.postDelayed(writeTimeoutRunnable, timeout)
            }
        } catch (e: Exception) {
            onStatus("Bluetooth write error: ${e.message}")
            finishBleWrite()
        }
    }

    private fun finishBleWrite() {
        handler.removeCallbacks(writeTimeoutRunnable)
        if (!writeInFlight) return
        writeInFlight = false
        processNextBleWrite()
    }

    private fun closeGattOnly() {
        handler.removeCallbacks(navigationStreamRunnable)
        activeNavigationInstruction = null
        pendingNavigationFrame = null
        writeQueue.clear()
        writeInFlight = false
        handler.removeCallbacks(writeTimeoutRunnable)
        navigationCharacteristic = null
        alertsCharacteristic = null
        negotiatedMtu = 23
        try { gatt?.disconnect(); gatt?.close() }
        catch (_: SecurityException) { }
        finally { gatt = null }
    }

    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnectRunnable)
        val delays = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)
        val delay = delays[reconnectAttempt.coerceAtMost(delays.lastIndex)]
        reconnectAttempt++
        onStatus("Bike disconnected. Reconnecting in ${delay / 1000}s…")
        handler.postDelayed(reconnectRunnable, delay)
    }

    private fun reconnectLastDevice() {
        if (userRequestedDisconnect) return
        val device = lastConnectedDevice ?: return
        try {
            onStatus("Reconnecting to ${device.name}…")
            gatt = device.nativeDevice.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            onStatus("Reconnect failed: ${e.message}")
            scheduleReconnect()
        }
    }

    fun disconnect() {
        userRequestedDisconnect = true
        lastConnectedDevice = null
        reconnectAttempt = 0
        handler.removeCallbacks(reconnectRunnable)
        closeGattOnly()
        onStatus("Disconnected")
    }

    fun close() { stopScan(); disconnect() }
}
