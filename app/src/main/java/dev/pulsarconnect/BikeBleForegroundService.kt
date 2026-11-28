package dev.pulsarconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.media.session.MediaSessionManager

class BikeBleForegroundService : Service() {
    private var probe: N250BleProbe? = null
    private var receiverRegistered = false

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val bridge = probe ?: return
            when (intent?.action) {
                NavigationInstruction.ACTION_UPDATED -> {
                    if (!intent.getBooleanExtra("active", true)) {
                        bridge.stopNavigation()
                    } else {
                        val maneuver = intent.getStringExtra("maneuver").orEmpty()
                        val distance = intent.getStringExtra("distance").orEmpty()
                        val street = intent.getStringExtra("street").orEmpty()
                        val raw = intent.getStringExtra("raw").orEmpty()
                        GoogleMapsStepParser.parse(maneuver, distance, street, raw)?.let(bridge::sendNavigation)
                    }
                }
                GoogleMapsNotificationListener.ACTION_MESSAGE_ALERT -> {
                    if (!intent.getBooleanExtra("forward", false)) return
                    val title = intent.getStringExtra("title").orEmpty()
                    when (intent.getStringExtra("source")) {
                        "WhatsApp" -> bridge.sendWhatsAppAlert(title)
                        "SMS" -> bridge.sendSmsAlert(title)
                    }
                }
                GoogleMapsNotificationListener.ACTION_CALL_STATE -> {
                    val value = intent.getIntExtra("callState", 0)
                    val state = OtcTbtPacketBuilder.CallState.values().firstOrNull { it.value == value }
                        ?: OtcTbtPacketBuilder.CallState.NONE
                    bridge.updateCallState(state, intent.getStringExtra("title"))
                }
                GoogleMapsNotificationListener.ACTION_MISSED_CALL -> {
                    bridge.sendMissedCall(
                        intent.getStringExtra("title").orEmpty(),
                        intent.getStringExtra("body").orEmpty()
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(NavigationInstruction.ACTION_UPDATED)
            addAction(GoogleMapsNotificationListener.ACTION_MESSAGE_ALERT)
            addAction(GoogleMapsNotificationListener.ACTION_CALL_STATE)
            addAction(GoogleMapsNotificationListener.ACTION_MISSED_CALL)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(eventReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(eventReceiver, filter)
        }
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
                probe?.disconnect()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(EXTRA_ADDRESS, address)
                    .putString(EXTRA_NAME, name)
                    .apply()
                startForeground(NOTIFICATION_ID, buildNotification())
                connect(address, name)
            }
            null -> {
                val saved = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val address = saved.getString(EXTRA_ADDRESS, null)
                if (!address.isNullOrBlank()) {
                    startForeground(NOTIFICATION_ID, buildNotification("Restoring bike connection"))
                    connect(address, saved.getString(EXTRA_NAME, "").orEmpty())
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    private fun connect(address: String, name: String) {
        if (address.isBlank()) {
            sendStatus("Missing Bluetooth device address.")
            stopSelf()
            return
        }
        probe?.close()
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = try { manager.adapter?.getRemoteDevice(address) } catch (e: Exception) {
            sendStatus("Cannot reopen selected bike: ${e.message}")
            null
        } ?: return
        val bridge = N250BleProbe(
            applicationContext,
            onStatus = ::sendStatus,
            onDevice = {},
            onGattReport = ::sendGattReport,
            onDeviceName = { _, _, _, _ -> },
            onHandlebarAction = ::dispatchMediaAction
        )
        probe = bridge
        bridge.connect(
            NearbyBleDevice(
                name = name.ifBlank { "Pulsar N250" },
                address = address,
                rssi = -50,
                nativeDevice = device,
                details = "Foreground BLE connection",
                deviceType = "Motorcycle"
            )
        )
    }

    private fun dispatchMediaAction(action: String) {
        try {
            val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val sessions = manager.getActiveSessions(ComponentName(this, GoogleMapsNotificationListener::class.java))
            val controller = sessions.firstOrNull { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
                ?: sessions.firstOrNull()
            val controls = controller?.transportControls
            if (controls == null) {
                sendStatus("Handlebar media button detected, but no active media session is available.")
                return
            }
            when (action) {
                "toggle" -> if (controller.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) controls.pause() else controls.play()
                "previous" -> controls.skipToPrevious()
                "next" -> controls.skipToNext()
            }
            sendStatus("Handlebar media command sent: $action")
        } catch (e: Exception) {
            sendStatus("Handlebar media control unavailable: ${e.message}")
        }
    }

    private fun sendStatus(value: String) {
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_VALUE, value))
        updateNotification(value)
    }

    private fun sendGattReport(lines: List<String>) {
        sendBroadcast(Intent(ACTION_GATT_REPORT).setPackage(packageName).putStringArrayListExtra(EXTRA_LINES, ArrayList(lines)))
    }

    private fun buildNotification(text: String = "Connected companion running") : Notification {
        val channelId = "pulsar_bike_connection"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Bike connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Pulsar Connect")
                .setContentText(text)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Pulsar Connect")
                .setContentText(text)
                .setContentIntent(openApp)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(eventReceiver) } catch (_: Exception) { }
            receiverRegistered = false
        }
        probe?.close()
        probe = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_CONNECT = "dev.pulsarconnect.service.CONNECT"
        const val ACTION_DISCONNECT = "dev.pulsarconnect.service.DISCONNECT"
        const val ACTION_STATUS = "dev.pulsarconnect.service.STATUS"
        const val ACTION_GATT_REPORT = "dev.pulsarconnect.service.GATT_REPORT"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_NAME = "name"
        const val EXTRA_VALUE = "value"
        const val EXTRA_LINES = "lines"
        private const val NOTIFICATION_ID = 2501
        private const val PREFS = "pulsar_connect_service"
    }
}
