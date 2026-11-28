package dev.pulsarconnect

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Restores the saved bike connection after a phone reboot and when Bluetooth is enabled.
 * Android may still restrict startup after the user force-stops the app; in that case
 * the app must be opened manually once.
 */
class BikeAutoConnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val shouldRestore = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> true
            BluetoothAdapter.ACTION_STATE_CHANGED ->
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
            else -> false
        }
        if (!shouldRestore) return

        val prefs = context.getSharedPreferences("pulsar_connect_service", Context.MODE_PRIVATE)
        val address = prefs.getString(BikeBleForegroundService.EXTRA_ADDRESS, null)
        if (address.isNullOrBlank()) return

        val serviceIntent = Intent(context, BikeBleForegroundService::class.java).apply {
            this.action = BikeBleForegroundService.ACTION_RESTORE
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (_: Exception) {
            // The service can be restored next time Bluetooth is enabled or the app is opened.
        }
    }
}
