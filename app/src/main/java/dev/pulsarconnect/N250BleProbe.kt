package dev.pulsarconnect

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.os.BatteryManager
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
    private val onDeviceName: (BluetoothDevice, String, Int, String) -> Unit,
    private val onHandlebarAction: (String) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var navigationCharacteristic: BluetoothGattCharacteristic? = null
    private var alertsCharacteristic: BluetoothGattCharacteristic? = null
    private var generalCharacteristic: BluetoothGattCharacteristic? = null
    private var missedCallsCharacteristic: BluetoothGattCharacteristic? = null
    private var buttonCharacteristic: BluetoothGattCharacteristic? = null
    private var controlReadPending = false
    private var lastControlBytes: ByteArray? = null
    private var controlBootstrapped = false
    private var shortPressAtMs = 0L
    private var monitorTargets: List<BluetoothGattCharacteristic> = emptyList()
    private var monitorIndex = 0
    private var currentMonitorCharacteristic: BluetoothGattCharacteristic? = null
    // Hold OTC display writes until GATT notification/read setup has completed.
    private var monitoringInitializationComplete = false
    private val gattReportLines = mutableListOf<String>()
    private val connectionEvents = java.util.ArrayDeque<String>()
    private fun recordConnectionEvent(message: String) {
        val timestamp = String.format("%tT", System.currentTimeMillis())
        connectionEvents.addLast("$timestamp  $message")
        while (connectionEvents.size > 12) connectionEvents.removeFirst()
        publishDiagnostics()
    }
    private fun publishDiagnostics() {
        val combined = buildList {
            if (connectionEvents.isNotEmpty()) {
                add("CONNECTION EVENTS")
                addAll(connectionEvents)
            }
            if (gattReportLines.isNotEmpty()) {
                add("GATT PROFILE")
                addAll(gattReportLines)
            }
        }
        onGattReport(combined)
    }
    private var callState = OtcTbtPacketBuilder.CallState.NONE
    private var callerName: String? = null
    private var missedCallCount = 0
    private val pendingAlertPackets = java.util.ArrayDeque<ByteArray>()
    private var pendingNavigationFrame: ByteArray? = null
    private var activeNavigationInstruction: NavigationInstruction? = null
    private val navigationStreamRunnable = object : Runnable {
        override fun run() {
            val active = activeNavigationInstruction ?: return
            if (!isNavigationReady()) return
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
    private var activeWriteGatt: BluetoothGatt? = null
    private var activeWriteCharacteristic: BluetoothGattCharacteristic? = null
    private val writeTimeoutRunnable = Runnable {
        val expectedGatt = activeWriteGatt
        val expectedCharacteristic = activeWriteCharacteristic
        if (expectedGatt != null && expectedCharacteristic != null) {
            finishBleWrite(expectedGatt, expectedCharacteristic)
        }
    }
    private var scanning = false
    private var lastConnectedDevice: NearbyBleDevice? = null
    private var userRequestedDisconnect = false
    private var reconnectAttempt = 0
    private val reconnectRunnable = Runnable { reconnectLastDevice() }
    // A BLE connectGatt() call can return a GATT object without ever completing the
    // connection callback. Never let that leave the auto-reconnect loop stuck.
    private val connectionTimeoutRunnable = Runnable {
        val failedGatt = gatt ?: return@Runnable
        recordConnectionEvent("GATT connection timed out; closing stale GATT")
        onStatus("Bike connection timed out. Closing stale connection and searching again…")
        try { failedGatt.disconnect() } catch (_: Exception) { }
        try { failedGatt.close() } catch (_: Exception) { }
        if (gatt === failedGatt) gatt = null
        clearConnectionState()
        if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
    }
    private var targetScanCallback: ScanCallback? = null
    private var targetScanDevice: NearbyBleDevice? = null
    private var targetScanActive = false
    private var waitingWithAutoConnect = false
    // Use Android's BLE stack only after direct scanning has had a chance to connect.
    private val autoConnectFallbackRunnable = Runnable { startAutoConnectFallback() }
    private val targetScanRetryRunnable = Runnable {
        targetScanDevice?.let { startTargetScan(it) }
    }
    private val controlPollRunnable = object : Runnable {
        override fun run() {
            val currentGatt = gatt
            val button = buttonCharacteristic
            if (currentGatt != null && button != null && !controlReadPending) {
                try {
                    controlReadPending = currentGatt.readCharacteristic(button)
                } catch (_: Exception) { controlReadPending = false }
            }
            handler.postDelayed(this, 700L)
        }
    }
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            sendGeneralStatus()
            handler.postDelayed(this, 5_000L)
        }
    }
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
                if (gatt !== g) {
                    try { g.close() } catch (_: Exception) { }
                    return@post
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    recordConnectionEvent("GATT callback error status=$status")
                    onStatus("GATT connection error: $status")
                    g.close()
                    handler.removeCallbacks(connectionTimeoutRunnable)
                    if (gatt === g) gatt = null
                    clearConnectionState()
                    if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
                    return@post
                }
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        handler.removeCallbacks(reconnectRunnable)
                        handler.removeCallbacks(autoConnectFallbackRunnable)
                        waitingWithAutoConnect = false
                        stopTargetScan()
                        recordConnectionEvent("GATT connected; starting service discovery")
                        onStatus("Bike Bluetooth connected. Discovering services…")
                        reconnectAttempt = 0
                        onStatus("Connected. Discovering GATT services…")
                        g.discoverServices()
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        recordConnectionEvent("GATT disconnected")
                        onStatus("Disconnected")
                        handler.removeCallbacks(connectionTimeoutRunnable)
                        g.close()
                        if (gatt === g) gatt = null
                        clearConnectionState()
                        if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                if (gatt !== g) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    negotiatedMtu = mtu
                    onStatus("Bike BLE MTU negotiated: $mtu bytes.")
                } else {
                    onStatus("Bike BLE MTU negotiation failed ($status); using MTU $negotiatedMtu.")
                }
                handler.removeCallbacks(postDiscoveryInitTimeoutRunnable)
                if (serviceInitializationPending) beginPostDiscoveryInitialization(g)
                if (negotiatedMtu >= 51) flushNavigationFrame()
                else onStatus("Connected with BLE MTU $negotiatedMtu. Navigation packets cannot be sent.")
                flushPendingAlerts()
                sendGeneralStatus()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) recordConnectionEvent("CCCD descriptor write failed status=$status")
                val current = currentMonitorCharacteristic
                if (current != null && current.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                    try { g.readCharacteristic(current) } catch (_: Exception) { nextMonitorTarget(g) }
                } else nextMonitorTarget(g)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handler.post {
                if (gatt !== g) return@post
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.HANDLEBAR_UUID) {
                    controlReadPending = false
                    if (status == BluetoothGatt.GATT_SUCCESS) processHandlebarBytes(value)
                } else {
                    if (status == BluetoothGatt.GATT_SUCCESS) reportCharacteristicValue(characteristic, value)
                    nextMonitorTarget(g)
                }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: byteArrayOf()
            handler.post {
                if (gatt !== g) return@post
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.HANDLEBAR_UUID) {
                    controlReadPending = false
                    if (status == BluetoothGatt.GATT_SUCCESS) processHandlebarBytes(value)
                } else {
                    if (status == BluetoothGatt.GATT_SUCCESS) reportCharacteristicValue(characteristic, value)
                    nextMonitorTarget(g)
                }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post {
                if (gatt !== g) return@post
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.HANDLEBAR_UUID) processHandlebarBytes(value)
                else reportCharacteristicValue(characteristic, value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: byteArrayOf()
            handler.post {
                if (gatt !== g) return@post
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.HANDLEBAR_UUID) processHandlebarBytes(value)
                else reportCharacteristicValue(characteristic, value)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                // Ignore callbacks from an old GATT session or a write that already timed out.
                if (gatt !== g || activeWriteGatt !== g || activeWriteCharacteristic !== characteristic) return@post
                if (characteristic.uuid.toString() == OtcTbtPacketBuilder.NAVIGATION_UUID && status != BluetoothGatt.GATT_SUCCESS) {
                    onStatus("Navigation write failed: $status")
                }
                finishBleWrite(g, characteristic)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    recordConnectionEvent("Service discovery failed status=$status")
                    onStatus("Service discovery failed: $status. Retrying bike connection…")
                    handler.removeCallbacks(connectionTimeoutRunnable)
                    try { g.disconnect() } catch (_: Exception) { }
                    try { g.close() } catch (_: Exception) { }
                    if (gatt === g) gatt = null
                    clearConnectionState()
                    if (!userRequestedDisconnect && lastConnectedDevice != null) scheduleReconnect()
                    return@post
                }
                handler.removeCallbacks(connectionTimeoutRunnable)
                val otcService = g.getService(java.util.UUID.fromString(OtcTbtPacketBuilder.SERVICE_UUID))
                navigationCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.NAVIGATION_UUID))
                alertsCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.ALERTS_UUID))
                generalCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.GENERAL_UUID))
                missedCallsCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.MISSED_CALLS_UUID))
                buttonCharacteristic = otcService?.getCharacteristic(java.util.UUID.fromString(OtcTbtPacketBuilder.HANDLEBAR_UUID))
                val nav = navigationCharacteristic
                val canWriteNavigation = nav != null && (
                    nav.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                    nav.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                )
                if (!canWriteNavigation) {
                    navigationCharacteristic = null
                    onStatus("Navigation characteristic not writable. Checking other supported OTC display features…")
                } else {
                    onStatus("Bike connected. Navigation characteristic found.")
                }
                val needsExtendedMtu = isWritable(alertsCharacteristic) || isWritable(generalCharacteristic) ||
                    isWritable(missedCallsCharacteristic) || canWriteNavigation
                val report = mutableListOf<String>()
                gattReportLines.clear()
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
                gattReportLines.addAll(report)
                recordConnectionEvent("GATT services discovered (${g.services.size} services)")
                serviceInitializationPending = true
                handler.removeCallbacks(postDiscoveryInitTimeoutRunnable)
                if (needsExtendedMtu) {
                    try {
                        if (g.requestMtu(185)) {
                            onStatus("Requesting extended BLE MTU before initializing bike display features…")
                            handler.postDelayed(postDiscoveryInitTimeoutRunnable, 4_000L)
                        } else {
                            onStatus("MTU request was rejected by Android; continuing with MTU $negotiatedMtu.")
                            beginPostDiscoveryInitialization(g)
                        }
                    } catch (e: Exception) {
                        onStatus("MTU request failed: ${e.message}. Continuing with MTU $negotiatedMtu.")
                        beginPostDiscoveryInitialization(g)
                    }
                } else {
                    beginPostDiscoveryInitialization(g)
                }
            }
        }
    }

    // MTU negotiation is a GATT operation. Start notification subscriptions and
    // diagnostic reads only after its callback (or a bounded timeout), rather than
    // competing with it immediately after service discovery.
    private var serviceInitializationPending = false
    private var generalMtuWarningShown = false
    private val postDiscoveryInitTimeoutRunnable = Runnable {
        val current = gatt ?: return@Runnable
        if (serviceInitializationPending) {
            onStatus("MTU negotiation timed out. Continuing initialization with MTU $negotiatedMtu.")
            beginPostDiscoveryInitialization(current)
        }
    }

    private fun beginPostDiscoveryInitialization(g: BluetoothGatt) {
        if (gatt !== g || !serviceInitializationPending) return
        serviceInitializationPending = false
        onStatus("Initializing bike display features (MTU $negotiatedMtu)…")
        monitorTargets = g.services.flatMap { it.characteristics }
            .filter { characteristic ->
                val p = characteristic.properties
                val isHandlebar = characteristic.uuid.toString() == OtcTbtPacketBuilder.HANDLEBAR_UUID
                val supportsEvents = p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
                    p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                val supportsRead = p and BluetoothGattCharacteristic.PROPERTY_READ != 0
                (!isHandlebar || supportsEvents) && (supportsRead || supportsEvents)
            }
        monitorIndex = 0
        currentMonitorCharacteristic = null
        monitoringInitializationComplete = false
        nextMonitorTarget(g)
        handler.removeCallbacks(heartbeatRunnable)
        handler.postDelayed(heartbeatRunnable, 2_000L)
        handler.removeCallbacks(controlPollRunnable)
        if (buttonCharacteristic?.let {
                it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 &&
                    it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0 &&
                    it.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE == 0
            } == true) {
            controlReadPending = false
            handler.postDelayed(controlPollRunnable, 700L)
        }
        if (navigationCharacteristic == null) {
            onStatus("GATT discovered, but no writable navigation characteristic was found.")
        } else {
            onStatus("Navigation characteristic ready; negotiated MTU is $negotiatedMtu.")
        }
        if (!isWritable(generalCharacteristic)) {
            onStatus("General-status characteristic is missing or not writable; bike status/battery icon may stay unavailable.")
        } else if (negotiatedMtu < 58) {
            onStatus("General-status packet needs MTU 58 or higher; current MTU is $negotiatedMtu.")
        }
        if (!isWritable(alertsCharacteristic)) {
            onStatus("Bike alert characteristic is unavailable or not writable; message alerts cannot be forwarded on this connection.")
        }
        resumeNavigationStreamIfReady()
        // Display writes are released when monitor/subscription setup completes.
    }

    private fun processHandlebarBytes(data: ByteArray) {
        if (data.size < 18) return
        val previous = lastControlBytes
        if (previous != null && previous.contentEquals(data)) return
        lastControlBytes = data.clone()
        val acceptCounter = data[1].toInt() and 0xFF
        val rejectCounter = data[2].toInt() and 0xFF
        if (!controlBootstrapped) {
            controlBootstrapped = true
            return
        }
        if (previous == null) return
        val oldAccept = previous[1].toInt() and 0xFF
        val oldReject = previous[2].toInt() and 0xFF
        if (acceptCounter != oldAccept) {
            if (callState == OtcTbtPacketBuilder.CallState.INCOMING) {
                onHandlebarAction("call_accept")
                onStatus("Handlebar call-accept button detected.")
            } else if (callState == OtcTbtPacketBuilder.CallState.ACTIVE) {
                onStatus("Handlebar call-accept button detected during an active call.")
            } else {
                onStatus("Mode button press ignored outside a phone call.")
            }
        }
        if (rejectCounter != oldReject) {
            if (callState == OtcTbtPacketBuilder.CallState.INCOMING || callState == OtcTbtPacketBuilder.CallState.ACTIVE) {
                onHandlebarAction("call_end")
                onStatus("Handlebar call-end button detected.")
            } else {
                onStatus("Mode button press ignored outside a phone call.")
            }
        }
    }

    private fun nextMonitorTarget(g: BluetoothGatt) {
        if (gatt !== g) return
        if (monitorIndex >= monitorTargets.size) {
            currentMonitorCharacteristic = null
            monitoringInitializationComplete = true
            recordConnectionEvent("GATT monitoring ready (${monitorTargets.size} characteristics); enabling display writes")
            onStatus("GATT monitoring ready • ${monitorTargets.size} readable/notify characteristics inspected.")
            flushNavigationFrame()
            flushPendingAlerts()
            sendGeneralStatus()
            processNextBleWrite()
            return
        }
        val characteristic = monitorTargets[monitorIndex++]
        currentMonitorCharacteristic = characteristic
        val p = characteristic.properties
        val wantsNotify = p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
            p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        if (wantsNotify) {
            try {
                g.setCharacteristicNotification(characteristic, true)
                val cccd = characteristic.getDescriptor(java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                if (cccd != null) {
                    val value = if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = value
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                    if (started) return
                }
            } catch (_: Exception) { }
        }
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
            try {
                if (g.readCharacteristic(characteristic)) return
            } catch (_: Exception) { }
        }
        nextMonitorTarget(g)
    }

    private fun reportCharacteristicValue(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val uuid = characteristic.uuid.toString().lowercase()
        if (uuid == "00002a19-0000-1000-8000-00805f9b34fb" && value.isNotEmpty()) {
            onStatus("Bike battery level: ${value[0].toInt() and 0xFF}%")
        }
        val hex = value.take(48).joinToString(" ") { "%02X".format(it) }
        val suffix = if (value.size > 48) " … (${value.size} bytes)" else " (${value.size} bytes)"
        val prefix = "DATA ${characteristic.uuid}"
        val previousIndex = gattReportLines.indexOf(prefix)
        if (previousIndex >= 0) {
            gattReportLines.removeAt(previousIndex)
            if (previousIndex < gattReportLines.size && gattReportLines[previousIndex].startsWith("  ")) {
                gattReportLines.removeAt(previousIndex)
            }
        }
        gattReportLines.add(prefix)
        gattReportLines.add("  $hex$suffix")
        while (gattReportLines.size > 180) gattReportLines.removeAt(0)
        onGattReport(gattReportLines.toList())
    }

    private fun isWritable(characteristic: BluetoothGattCharacteristic?): Boolean {
        if (characteristic == null) return false
        val p = characteristic.properties
        return p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
            p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
    }

    private fun writePacket(characteristic: BluetoothGattCharacteristic?, payload: ByteArray, priority: Boolean = false) {
        if (characteristic == null || !isWritable(characteristic)) return
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        enqueueBleWrite(characteristic, payload, writeType, priority)
    }

    private fun sendGeneralStatus() {
        val target = generalCharacteristic ?: return
        if (!isWritable(target)) return
        val battery = try {
            val manager = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        } catch (_: Exception) { 100 }
        if (negotiatedMtu >= 92) {
            generalMtuWarningShown = false
            writePacket(target, OtcTbtPacketBuilder.buildGeneralPacket(battery, callState, callerName, missedCallCount))
        } else if (negotiatedMtu >= 58) {
            generalMtuWarningShown = false
            writePacket(target, OtcTbtPacketBuilder.buildGeneralPacket(battery, callState, callerName, missedCallCount, legacy = true))
        } else if (!generalMtuWarningShown) {
            generalMtuWarningShown = true
            onStatus("Bike general-status packet skipped: MTU $negotiatedMtu is below the required 58 bytes.")
        }
    }

    fun updateCallState(state: OtcTbtPacketBuilder.CallState, name: String? = null) {
        callState = state
        callerName = name
        sendGeneralStatus()
    }

    fun sendMissedCall(name: String, number: String = "") {
        missedCallCount = (missedCallCount + 1).coerceAtMost(255)
        if (negotiatedMtu >= 66) {
            writePacket(missedCallsCharacteristic, OtcTbtPacketBuilder.buildMissedCall(name, number), priority = true)
        }
        sendGeneralStatus()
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
        stopTargetScan()
        userRequestedDisconnect = false
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(targetScanRetryRunnable)
        closeGattOnly()
        lastConnectedDevice = device
        reconnectAttempt = 0
        startTargetScan(device)
    }

    /**
     * Keep a BLE scan alive in the foreground service while waiting for the saved bike.
     * When its address advertises, connect immediately with autoConnect=false. This avoids
     * relying solely on Android's often-delayed autoConnect callback after the bike wakes.
     */
    private fun startTargetScan(device: NearbyBleDevice) {
        if (userRequestedDisconnect || gatt != null) return
        val scanner = adapter?.bluetoothLeScanner
        if (adapter?.isEnabled != true || scanner == null) {
            onStatus("Bluetooth is off. Waiting to resume the bike connection…")
            handler.removeCallbacks(targetScanRetryRunnable)
            handler.postDelayed(targetScanRetryRunnable, 5_000L)
            return
        }
        stopTargetScan()
        handler.removeCallbacks(autoConnectFallbackRunnable)
        waitingWithAutoConnect = false
        targetScanDevice = device
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (!result.device.address.equals(device.address, ignoreCase = true)) return
                handler.post {
                    if (userRequestedDisconnect || gatt != null) return@post
                    handler.removeCallbacks(autoConnectFallbackRunnable)
                    stopTargetScan()
                    recordConnectionEvent("Saved bike advertisement detected (RSSI ${result.rssi} dBm); direct connection requested")
                    onStatus("Bike found. Connecting to ${device.name}…")
                    try {
                        recordConnectionEvent("Calling connectGatt(autoConnect=false)")
                        gatt = result.device.connectGatt(
                            appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE
                        )
                        handler.removeCallbacks(connectionTimeoutRunnable)
                        handler.postDelayed(connectionTimeoutRunnable, 20_000L)
                    } catch (e: Exception) {
                        recordConnectionEvent("Direct connectGatt threw: ${e.message}")
                        onStatus("Bike connection attempt failed: ${e.message}")
                        scheduleReconnect()
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    targetScanActive = false
                    targetScanCallback = null
                    onStatus("Background bike scan failed ($errorCode). Retrying…")
                    handler.removeCallbacks(targetScanRetryRunnable)
                    handler.postDelayed(targetScanRetryRunnable, 5_000L)
                }
            }
        }
        targetScanCallback = callback
        try {
            scanner.startScan(
                null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                callback
            )
            targetScanActive = true
            recordConnectionEvent("Active BLE scan started for saved bike address ${device.address}")
            onStatus("Scanning for ${device.name}. Android auto-connect fallback will activate if the startup signal is missed…")
            handler.removeCallbacks(autoConnectFallbackRunnable)
            handler.postDelayed(autoConnectFallbackRunnable, 15_000L)
        } catch (e: Exception) {
            targetScanActive = false
            targetScanCallback = null
            onStatus("Cannot scan for bike: ${e.message}. Retrying…")
            handler.removeCallbacks(targetScanRetryRunnable)
            handler.postDelayed(targetScanRetryRunnable, 5_000L)
        }
    }

    private fun startAutoConnectFallback() {
        if (userRequestedDisconnect || gatt != null) return
        val device = targetScanDevice ?: lastConnectedDevice ?: return
        if (!targetScanActive) return
        stopTargetScan()
        recordConnectionEvent("No saved-bike advertisement in 15s; switching to autoConnect=true")
        onStatus("Bike not seen in the initial scan. Enabling Android BLE auto-connect fallback…")
        try {
            waitingWithAutoConnect = true
            gatt = device.nativeDevice.connectGatt(appContext, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                waitingWithAutoConnect = false
                onStatus("Android auto-connect could not start. Returning to active scan…")
                handler.postDelayed(targetScanRetryRunnable, 2_000L)
            } else {
                handler.removeCallbacks(connectionTimeoutRunnable)
                handler.postDelayed(connectionTimeoutRunnable, 35_000L)
                recordConnectionEvent("connectGatt(autoConnect=true) created; waiting up to 35s")
                onStatus("Android BLE auto-connect is waiting for the bike. Active scan will resume if it times out…")
            }
        } catch (e: Exception) {
            waitingWithAutoConnect = false
            recordConnectionEvent("Auto-connect fallback threw: ${e.message}")
            onStatus("Android auto-connect fallback failed: ${e.message}. Returning to active scan…")
            handler.postDelayed(targetScanRetryRunnable, 2_000L)
        }
    }

    private fun stopTargetScan() {
        handler.removeCallbacks(targetScanRetryRunnable)
        handler.removeCallbacks(autoConnectFallbackRunnable)
        val callback = targetScanCallback
        if (callback != null) {
            try { adapter?.bluetoothLeScanner?.stopScan(callback) }
            catch (_: Exception) { }
        }
        targetScanCallback = null
        targetScanActive = false
    }

    fun sendNavigation(instruction: NavigationInstruction) {
        activeNavigationInstruction = instruction
        pendingNavigationFrame = OtcTbtPacketBuilder.build(instruction)
        flushNavigationFrame()
        resumeNavigationStreamIfReady()
    }

    private fun isNavigationReady(): Boolean =
        gatt != null && navigationCharacteristic != null && negotiatedMtu >= 51 && !serviceInitializationPending

    private fun resumeNavigationStreamIfReady() {
        if (!isNavigationReady() || activeNavigationInstruction == null) return
        handler.removeCallbacks(navigationStreamRunnable)
        handler.postDelayed(navigationStreamRunnable, 800L)
    }

    fun sendWhatsAppAlert(sender: String) = sendMessageAlert(sender, isWhatsApp = true)

    fun sendSmsAlert(sender: String) = sendMessageAlert(sender, isWhatsApp = false)

    private fun sendMessageAlert(sender: String, isWhatsApp: Boolean) {
        val characteristic = alertsCharacteristic
        val packet = OtcTbtPacketBuilder.buildAlert(sender, isWhatsApp)
        if (characteristic == null || negotiatedMtu < 47) {
            while (pendingAlertPackets.size >= 8) pendingAlertPackets.removeFirst()
            pendingAlertPackets.addLast(packet)
            onStatus("Message alert queued until the bike connection and BLE packet size are ready.")
            return
        }
        if (!isWritable(characteristic)) {
            onStatus("Message alert received, but the bike alert characteristic is not writable.")
            return
        }
        writePacket(characteristic, packet, priority = true)
    }

    private fun flushPendingAlerts() {
        val characteristic = alertsCharacteristic ?: return
        if (!isWritable(characteristic) || negotiatedMtu < 47) return
        while (pendingAlertPackets.isNotEmpty()) {
            writePacket(characteristic, pendingAlertPackets.removeFirst(), priority = true)
        }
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
        val uuid = characteristic.uuid.toString()
        if (uuid == OtcTbtPacketBuilder.NAVIGATION_UUID || uuid == OtcTbtPacketBuilder.GENERAL_UUID) {
            // Keep only the newest state frame while setup or another write is pending.
            writeQueue.removeIf { it.characteristic.uuid == characteristic.uuid }
        }
        val item = PendingBleWrite(characteristic, payload, writeType)
        if (priority) writeQueue.addFirst(item) else writeQueue.addLast(item)
        processNextBleWrite()
    }

    private fun processNextBleWrite() {
        if (writeInFlight || !monitoringInitializationComplete) return
        val currentGatt = gatt ?: return
        val item = writeQueue.pollFirst() ?: return
        writeInFlight = true
        activeWriteGatt = currentGatt
        activeWriteCharacteristic = item.characteristic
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
                finishBleWrite(currentGatt, item.characteristic)
            } else {
                val timeout = if (item.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) 140L else 1500L
                handler.postDelayed(writeTimeoutRunnable, timeout)
            }
        } catch (e: Exception) {
            onStatus("Bluetooth write error: ${e.message}")
            finishBleWrite(currentGatt, item.characteristic)
        }
    }

    private fun finishBleWrite(
        expectedGatt: BluetoothGatt,
        expectedCharacteristic: BluetoothGattCharacteristic
    ) {
        if (!writeInFlight || activeWriteGatt !== expectedGatt ||
            activeWriteCharacteristic !== expectedCharacteristic) return
        handler.removeCallbacks(writeTimeoutRunnable)
        writeInFlight = false
        activeWriteGatt = null
        activeWriteCharacteristic = null
        processNextBleWrite()
    }

    private fun resetBleWriteQueue() {
        handler.removeCallbacks(writeTimeoutRunnable)
        writeQueue.clear()
        writeInFlight = false
        activeWriteGatt = null
        activeWriteCharacteristic = null
    }

    private fun clearConnectionState() {
        // A queued characteristic belongs to the GATT instance that discovered it.
        // Never carry those writes into a newly connected session.
        resetBleWriteQueue()
        handler.removeCallbacks(navigationStreamRunnable)
        if (activeNavigationInstruction != null) {
            pendingNavigationFrame = OtcTbtPacketBuilder.build(activeNavigationInstruction!!)
        }
        navigationCharacteristic = null
        alertsCharacteristic = null
        generalCharacteristic = null
        missedCallsCharacteristic = null
        buttonCharacteristic = null
        negotiatedMtu = 23
        serviceInitializationPending = false
        monitoringInitializationComplete = false
        generalMtuWarningShown = false
        handler.removeCallbacks(postDiscoveryInitTimeoutRunnable)
    }

    private fun closeGattOnly() {
        handler.removeCallbacks(connectionTimeoutRunnable)
        handler.removeCallbacks(postDiscoveryInitTimeoutRunnable)
        serviceInitializationPending = false
        handler.removeCallbacks(navigationStreamRunnable)
        handler.removeCallbacks(heartbeatRunnable)
        handler.removeCallbacks(controlPollRunnable)
        controlReadPending = false
        lastControlBytes = null
        controlBootstrapped = false
        activeNavigationInstruction = null
        pendingNavigationFrame = null
        resetBleWriteQueue()
        clearConnectionState()
        monitorTargets = emptyList()
        monitorIndex = 0
        currentMonitorCharacteristic = null
        negotiatedMtu = 23
        try { gatt?.disconnect(); gatt?.close() }
        catch (_: SecurityException) { }
        finally { gatt = null }
    }

    private fun scheduleReconnect() {
        if (userRequestedDisconnect) return
        stopTargetScan()
        handler.removeCallbacks(reconnectRunnable)
        val delays = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)
        val delay = delays[reconnectAttempt.coerceAtMost(delays.lastIndex)]
        reconnectAttempt++
        recordConnectionEvent("Reconnect scheduled in ${delay / 1000}s (attempt $reconnectAttempt)")
        onStatus("Bike disconnected. Searching again in ${delay / 1000}s…")
        handler.postDelayed(reconnectRunnable, delay)
    }

    private fun reconnectLastDevice() {
        if (userRequestedDisconnect) return
        val device = lastConnectedDevice ?: return
        startTargetScan(device)
    }

    fun disconnect() {
        userRequestedDisconnect = true
        lastConnectedDevice = null
        reconnectAttempt = 0
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(autoConnectFallbackRunnable)
        waitingWithAutoConnect = false
        stopTargetScan()
        closeGattOnly()
        onStatus("Disconnected")
    }

    fun close() { stopScan(); disconnect() }
}
