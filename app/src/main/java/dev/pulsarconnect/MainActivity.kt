package dev.pulsarconnect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

private val Ink = Color(0xFF0B0D12)
private val Panel = Color(0xFF151922)
private val PanelRaised = Color(0xFF1C222D)
private val Accent = Color(0xFFFF4B4B)
private val Muted = Color(0xFF929BAA)
private val Mint = Color(0xFF56D6A2)

class MainActivity : ComponentActivity() {
    private lateinit var probe: N250BleProbe
    private val devices = mutableStateListOf<NearbyBleDevice>()
    private val gattLines = mutableStateListOf<String>()
    private val status = mutableStateOf("Ready — keep the motorcycle parked during testing.")
    private val notificationAccess = mutableStateOf(false)
    private val navigationInstruction = mutableStateOf<NavigationInstruction?>(null)
    private val latestPhoneEvent = mutableStateOf("No recent phone or message events.")
    private val callControlsEnabled = mutableStateOf(false)
    private val mediaTitle = mutableStateOf("No active media session")
    private val mediaArtist = mutableStateOf("")
    private val mediaPackage = mutableStateOf("")
    private val mediaPlaying = mutableStateOf(false)
    private var activeMediaController: MediaController? = null
    private var navigationReceiverRegistered = false

    private val navigationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NavigationInstruction.ACTION_UPDATED -> {
                    if (!intent.getBooleanExtra("active", true)) {
                        navigationInstruction.value = null
                        return
                    }
                    val maneuver = intent.getStringExtra("maneuver").orEmpty()
                    val distance = intent.getStringExtra("distance").orEmpty()
                    val street = intent.getStringExtra("street").orEmpty()
                    val raw = intent.getStringExtra("raw").orEmpty()
                    val parsed = GoogleMapsStepParser.parse(maneuver, distance, street, raw)
                        ?: NavigationInstruction(maneuver, distance, street, raw)
                    navigationInstruction.value = parsed
                }
                GoogleMapsNotificationListener.ACTION_MESSAGE_ALERT -> {
                    val title = intent.getStringExtra("title").orEmpty()
                    val source = intent.getStringExtra("source").orEmpty()
                    latestPhoneEvent.value = "$source • $title"
                    refreshMediaSession()
                }
                GoogleMapsNotificationListener.ACTION_CALL_STATE -> {
                    val title = intent.getStringExtra("title").orEmpty()
                    val stateValue = intent.getIntExtra("callState", 0)
                    val state = OtcTbtPacketBuilder.CallState.values()
                        .firstOrNull { it.value == stateValue } ?: OtcTbtPacketBuilder.CallState.NONE
                    latestPhoneEvent.value = intent.getStringExtra("source").orEmpty() + if (title.isBlank()) "" else " • $title"
                    refreshMediaSession()
                }
                GoogleMapsNotificationListener.ACTION_MISSED_CALL -> {
                    val title = intent.getStringExtra("title").orEmpty()
                    val body = intent.getStringExtra("body").orEmpty()
                    latestPhoneEvent.value = "Missed call • $title"
                    refreshMediaSession()
                }
                GoogleMapsNotificationListener.ACTION_ACTIVITY_EVENT -> {
                    latestPhoneEvent.value = intent.getStringExtra("source").orEmpty() +
                        " • " + intent.getStringExtra("title").orEmpty()
                }
                BikeBleForegroundService.ACTION_STATUS -> {
                    status.value = intent.getStringExtra(BikeBleForegroundService.EXTRA_VALUE).orEmpty()
                }
                BikeBleForegroundService.ACTION_GATT_REPORT -> {
                    gattLines.clear()
                    gattLines.addAll(intent.getStringArrayListExtra(BikeBleForegroundService.EXTRA_LINES).orEmpty())
                }
            }
        }
    }

    private fun refreshNotificationAccess() {
        callControlsEnabled.value =
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        val enabled = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        notificationAccess.value = enabled.contains(ComponentName(this, GoogleMapsNotificationListener::class.java).flattenToString())
    }

    private fun permissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = permissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun refreshMediaSession() {
        try {
            val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val sessions = manager.getActiveSessions(ComponentName(this, GoogleMapsNotificationListener::class.java))
            activeMediaController = sessions.firstOrNull { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
                ?: sessions.firstOrNull()
            val controller = activeMediaController
            val metadata = controller?.metadata
            mediaTitle.value = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
                ?: controller?.packageName?.substringAfterLast('.') ?: "No active media session"
            mediaArtist.value = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            mediaPackage.value = controller?.packageName.orEmpty()
            mediaPlaying.value = controller?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
        } catch (_: SecurityException) {
            activeMediaController = null
            mediaTitle.value = "Enable notification access for media controls"
            mediaArtist.value = ""
            mediaPackage.value = ""
            mediaPlaying.value = false
        } catch (_: Exception) {
            activeMediaController = null
        }
    }

    private fun controlMedia(command: String) {
        try {
            val controls = activeMediaController?.transportControls ?: return
            when (command) {
                "play" -> controls.play()
                "pause" -> controls.pause()
                "toggle" -> if (mediaPlaying.value) controls.pause() else controls.play()
                "next" -> controls.skipToNext()
                "previous" -> controls.skipToPrevious()
            }
        } catch (_: Exception) { }
        refreshMediaSession()
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationAccess()
        refreshMediaSession()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val navFilter = IntentFilter(NavigationInstruction.ACTION_UPDATED).apply {
            addAction(GoogleMapsNotificationListener.ACTION_MESSAGE_ALERT)
            addAction(GoogleMapsNotificationListener.ACTION_CALL_STATE)
            addAction(GoogleMapsNotificationListener.ACTION_MISSED_CALL)
            addAction(GoogleMapsNotificationListener.ACTION_ACTIVITY_EVENT)
            addAction(BikeBleForegroundService.ACTION_STATUS)
            addAction(BikeBleForegroundService.ACTION_GATT_REPORT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(navigationReceiver, navFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(navigationReceiver, navFilter)
        }
        navigationReceiverRegistered = true
        probe = N250BleProbe(applicationContext,
            onStatus = { runOnUiThread { status.value = it } },
            onDevice = { found -> runOnUiThread {
                val i = devices.indexOfFirst { it.address == found.address }
                if (i >= 0) devices[i] = found else devices.add(found)
                devices.sortByDescending { it.rssi }
            } },
            onGattReport = { lines -> runOnUiThread {
                gattLines.clear()
                gattLines.addAll(lines)
            } },
            onDeviceName = { nativeDevice, name, rssi, deviceType -> runOnUiThread {
                val address = nativeDevice.address
                val index = devices.indexOfFirst { it.address == address }
                if (index >= 0) {
                    devices[index] = devices[index].copy(
                        name = name,
                        deviceType = if (deviceType != "Unknown device") deviceType else devices[index].deviceType,
                        details = devices[index].details.split(" • ")
                            .filterNot { it == "Name not advertised" || it == "Classic Bluetooth discovery" }
                            .plus("Classic Bluetooth discovery")
                            .joinToString(" • ")
                    )
                } else {
                    devices.add(
                        NearbyBleDevice(
                            name = name,
                            address = address,
                            rssi = if (rssi == Short.MIN_VALUE.toInt()) -100 else rssi,
                            nativeDevice = nativeDevice,
                            details = "Classic Bluetooth discovery",
                            deviceType = deviceType
                        )
                    )
                }
                devices.sortByDescending { it.rssi }
            } }
        )
        setContent {
            val launcher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                if (result.values.all { it }) probe.startScan()
                else status.value = "Bluetooth permissions were not granted."
            }
            val callPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                val granted = result.values.all { it }
                callControlsEnabled.value = granted
                if (granted) {
                    startService(Intent(this@MainActivity, BikeBleForegroundService::class.java)
                        .setAction(BikeBleForegroundService.ACTION_REFRESH_CALLS))
                    status.value = "Call-state monitoring and handlebar call controls enabled."
                } else {
                    status.value = "Call permissions not granted. Notification-based caller alerts will still work."
                }
            }

            val currentStatus = status.value
            val hasNavigationAccess = notificationAccess.value
            val currentNavigation = navigationInstruction.value
            val isConnected = currentStatus.startsWith("Connected") ||
                currentStatus.startsWith("Bike connected") ||
                currentStatus.startsWith("GATT discovery complete") ||
                currentStatus.startsWith("GATT monitoring ready")
            val isScanning = currentStatus.startsWith("Scanning")
            val statusColor = if (isConnected) Mint else if (isScanning) Accent else Muted

            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent,
                    onPrimary = Color.White,
                    secondary = Mint,
                    background = Ink,
                    surface = Panel,
                    onSurface = Color(0xFFF3F5F8),
                    onSurfaceVariant = Muted
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Ink
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF171C27), Ink, Ink)
                                )
                            ),
                        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .background(Accent, RoundedCornerShape(14.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("P", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Black)
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text("Pulsar Connect", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .background(PanelRaised, CircleShape)
                                        .padding(horizontal = 11.dp, vertical = 7.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Box(Modifier.size(7.dp).background(statusColor, CircleShape))
                                        Text(
                                            when {
                                                isConnected -> "CONNECTED"
                                                isScanning -> "SCANNING"
                                                else -> "STANDBY"
                                            },
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.8.sp,
                                            color = statusColor
                                        )
                                    }
                                }
                            }
                        }


                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(24.dp),
                                colors = CardDefaults.cardColors(containerColor = Panel),
                                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(15.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Box(
                                            modifier = Modifier.size(38.dp).background(PanelRaised, RoundedCornerShape(12.dp)),
                                            contentAlignment = Alignment.Center
                                        ) { Text("⌁", color = Accent, fontSize = 25.sp, fontWeight = FontWeight.Bold) }
                                        Column {
                                            Text("Bluetooth discovery", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                        }
                                    }
                                    Text(
                                        currentStatus,
                                        color = statusColor,
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp
                                    )
                                    Button(
                                        onClick = {
                                            devices.clear()
                                            gattLines.clear()
                                            if (hasPermissions()) probe.startScan() else launcher.launch(permissions())
                                        },
                                        modifier = Modifier.fillMaxWidth().height(52.dp),
                                        shape = RoundedCornerShape(15.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = Accent)
                                    ) {
                                        Text(if (isScanning) "Restart scan" else "Scan for motorcycle", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = { probe.stopScan() },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(13.dp),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                                        ) { Text("Stop scan") }
                                        OutlinedButton(
                                            onClick = {
                                                startService(Intent(this@MainActivity, BikeBleForegroundService::class.java).setAction(BikeBleForegroundService.ACTION_DISCONNECT))
                                                probe.disconnect()
                                                gattLines.clear()
                                            },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(13.dp),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                                        ) { Text("Disconnect") }
                                    }
                                }
                            }
                        }

                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(22.dp),
                                colors = CardDefaults.cardColors(containerColor = Panel)
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Navigation & alerts", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            if (hasNavigationAccess) "READY" else "SETUP",
                                            color = if (hasNavigationAccess) Mint else Accent,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    if (!hasNavigationAccess) {
                                        Text(
                                            "Enable notification access for Google Maps, calls, SMS, WhatsApp and media-session controls.",
                                            color = Muted,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp
                                        )
                                        Button(
                                            onClick = { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
                                            modifier = Modifier.fillMaxWidth().height(46.dp),
                                            shape = RoundedCornerShape(13.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = Accent)
                                        ) { Text("Enable notification access", fontWeight = FontWeight.Bold) }
                                    } else if (currentNavigation == null) {
                                        Text(
                                            "Google Maps directions, phone alerts and message notifications are monitored while this service is enabled.",
                                            color = Muted,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp
                                        )
                                    } else {
                                        Text(currentNavigation.maneuver, color = Accent, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                                        if (currentNavigation.distance.isNotBlank()) {
                                            Text(currentNavigation.distance, color = Mint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                        if (currentNavigation.street.isNotBlank()) {
                                            Text(currentNavigation.street, color = Color.White, fontSize = 14.sp)
                                        }
                                        if (currentNavigation.raw.isNotBlank()) {
                                            Text(currentNavigation.raw, color = Muted, fontSize = 11.sp, lineHeight = 15.sp)
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(22.dp),
                                colors = CardDefaults.cardColors(containerColor = Panel)
                            ) {
                                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Media controls", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                        TextButton(onClick = { refreshMediaSession() }) { Text("Refresh", color = Mint) }
                                    }
                                    Text(mediaTitle.value, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(listOf(mediaArtist.value, mediaPackage.value).filter { it.isNotBlank() }.joinToString(" • ").ifBlank { "Grant notification access to detect players" }, color = Muted, fontSize = 11.sp)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedButton(onClick = { controlMedia("previous") }, modifier = Modifier.weight(1f)) { Text("Previous") }
                                        Button(onClick = { controlMedia("toggle") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text(if (mediaPlaying.value) "Pause" else "Play") }
                                        OutlinedButton(onClick = { controlMedia("next") }, modifier = Modifier.weight(1f)) { Text("Next") }
                                    }
                                }
                            }
                        }

                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(18.dp),
                                colors = CardDefaults.cardColors(containerColor = Panel)
                            ) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Phone & notification activity", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    Text(latestPhoneEvent.value, color = Muted, fontSize = 12.sp)
                                    if (!callControlsEnabled.value) {
                                        OutlinedButton(
                                            onClick = {
                                                callPermissionLauncher.launch(
                                                    arrayOf(
                                                        Manifest.permission.READ_PHONE_STATE,
                                                        Manifest.permission.ANSWER_PHONE_CALLS
                                                    )
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Enable handlebar call controls") }
                                    } else {
                                        Text("Call-state monitoring and handlebar answer/end enabled", color = Mint, fontSize = 11.sp)
                                    }
                                }
                            }
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Nearby devices", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                                    Text("${devices.size} device(s) discovered", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }

                        if (devices.isEmpty()) {
                            item {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(18.dp),
                                    colors = CardDefaults.cardColors(containerColor = Panel)
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(22.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text("No devices found", fontWeight = FontWeight.SemiBold)
                                        Text("Tap scan to search nearby.", color = Muted, fontSize = 12.sp)
                                    }
                                }
                            }
                        } else {
                            items(devices, key = { it.address }) { device ->
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(18.dp),
                                    colors = CardDefaults.cardColors(containerColor = Panel)
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(11.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                Text(device.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(device.deviceType, color = Accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                                Text(device.address, color = Muted, fontSize = 11.sp)
                                                if (device.details.isNotBlank()) {
                                                    Text(device.details, color = Muted, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                            Text(
                                                "${device.rssi} dBm",
                                                color = if (device.rssi > -65) Mint else Muted,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                if (hasPermissions()) {
                                                    probe.stopScan()
                                                    val serviceIntent = Intent(this@MainActivity, BikeBleForegroundService::class.java).apply {
                                                        action = BikeBleForegroundService.ACTION_CONNECT
                                                        putExtra(BikeBleForegroundService.EXTRA_ADDRESS, device.address)
                                                        putExtra(BikeBleForegroundService.EXTRA_NAME, device.name)
                                                    }
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                        ContextCompat.startForegroundService(this@MainActivity, serviceIntent)
                                                    } else startService(serviceIntent)
                                                    status.value = "Starting background connection to ${device.name}…"
                                                } else launcher.launch(permissions())
                                            },
                                            modifier = Modifier.fillMaxWidth().height(44.dp),
                                            shape = RoundedCornerShape(12.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = PanelRaised, contentColor = Color.White)
                                        ) { Text("Connect & inspect", fontWeight = FontWeight.SemiBold) }
                                    }
                                }
                            }
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("GATT diagnostics", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                                }
                                Box(
                                    modifier = Modifier.background(PanelRaised, CircleShape).padding(horizontal = 9.dp, vertical = 5.dp)
                                ) {
                                    Text("${gattLines.size} rows", color = Muted, fontSize = 10.sp)
                                }
                            }
                        }

                        if (gattLines.isEmpty()) {
                            item {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(18.dp),
                                    colors = CardDefaults.cardColors(containerColor = Panel)
                                ) {
                                    Text(
                                        "Connect to a device to view its GATT profile here.",
                                        modifier = Modifier.padding(18.dp),
                                        color = Muted,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        } else {
                            items(gattLines) { line ->
                                val isService = line.startsWith("SERVICE")
                                Text(
                                    line,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(
                                            if (isService) PanelRaised else Panel,
                                            RoundedCornerShape(if (isService) 10.dp else 7.dp)
                                        )
                                        .padding(horizontal = 12.dp, vertical = if (isService) 11.dp else 8.dp),
                                    color = if (isService) Accent else Color(0xFFCBD2DC),
                                    fontSize = if (isService) 12.sp else 10.sp,
                                    fontWeight = if (isService) FontWeight.Bold else FontWeight.Normal,
                                    lineHeight = 15.sp
                                )
                            }
                        }

                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (navigationReceiverRegistered) {
            try { unregisterReceiver(navigationReceiver) } catch (_: IllegalArgumentException) { }
            navigationReceiverRegistered = false
        }
        if (::probe.isInitialized) probe.close()
        super.onDestroy()
    }
}
