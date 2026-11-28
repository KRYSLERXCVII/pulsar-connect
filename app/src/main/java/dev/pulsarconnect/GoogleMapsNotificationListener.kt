package dev.pulsarconnect

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.Intent

class GoogleMapsNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != GOOGLE_MAPS_PACKAGE) return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString(" ") { it.toString() }

        val parsed = GoogleMapsStepParser.parse(title, text, subText, listOfNotNull(bigText, lines).joinToString(" "))
        val raw = listOfNotNull(title, text, subText, bigText, lines)
            .map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(" • ")
        val looksLikeNavigation = notification.category == Notification.CATEGORY_NAVIGATION ||
            parsed != null || raw.contains("destination", ignoreCase = true)

        if (!looksLikeNavigation) return
        val output = parsed ?: NavigationInstruction("Navigation update", "", "", raw)
        sendBroadcast(
            Intent(NavigationInstruction.ACTION_UPDATED).setPackage(packageName).apply {
                putExtra("active", true)
                putExtra("maneuver", output.maneuver)
                putExtra("distance", output.distance)
                putExtra("street", output.street)
                putExtra("raw", output.raw)
            }
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != GOOGLE_MAPS_PACKAGE) return
        sendBroadcast(
            Intent(NavigationInstruction.ACTION_UPDATED).setPackage(packageName).apply {
                putExtra("active", false)
            }
        )
    }

    companion object {
        private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
    }
}
