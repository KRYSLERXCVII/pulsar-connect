package dev.pulsarconnect

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.Intent

class GoogleMapsNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        activeNotifications?.forEach { onNotificationPosted(it) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val notification = sbn.notification ?: return
        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.map { it.toString() }?.filter { it.isNotBlank() }.orEmpty()
        val body = listOf(text, bigText).firstOrNull { it.isNotBlank() }
            ?: textLines.joinToString(" · ").takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty()
        val raw = listOf(title, body).filter { it.isNotBlank() }.joinToString(" • ")

        if (sbn.packageName == GOOGLE_MAPS_PACKAGE) {
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.joinToString(" ") { it.toString() }
            val primaryInfo = extras.getCharSequence("android.ongoingActivityNoti.primaryInfo")?.toString()
                ?: extras.getCharSequence("android.ongoingActivityNoti.nowbarPrimaryInfo")?.toString()
                ?: extras.getCharSequence("android.ongoingActivityNoti.chipExpandedText")?.toString()
            val secondaryInfo = extras.getCharSequence("android.ongoingActivityNoti.secondaryInfo")?.toString()
                ?: extras.getCharSequence("android.ongoingActivityNoti.nowbarSecondaryInfo")?.toString()
            val parsed = GoogleMapsStepParser.parse(
                title,
                text.ifBlank { primaryInfo },
                subText ?: secondaryInfo,
                listOfNotNull(bigText, lines, primaryInfo, secondaryInfo).joinToString(" ")
            )
            if (notification.category == Notification.CATEGORY_NAVIGATION || parsed != null ||
                extras.containsKey("android.ongoingActivityNoti.primaryInfo")) {
                if (parsed != null) sendNavigation(parsed)
            }
            return
        }

        if (sbn.packageName in WHATSAPP_PACKAGES) {
            val missedWhatsAppCall = raw.contains("missed", ignoreCase = true) &&
                (raw.contains("voice call", ignoreCase = true) || raw.contains("video call", ignoreCase = true) ||
                    raw.contains("call", ignoreCase = true))
            val whatsappCall = isWhatsAppCallNotification(sbn)
            when {
                missedWhatsAppCall -> sendEvent(
                    ACTION_MISSED_CALL, title.ifBlank { "Missed WhatsApp call" }, body, "WhatsApp", false
                )
                whatsappCall -> {
                    val incoming = raw.contains("incoming", ignoreCase = true) ||
                        raw.contains("calling", ignoreCase = true) ||
                        notification.flags and Notification.FLAG_ONGOING_EVENT == 0
                    sendEvent(
                        ACTION_CALL_STATE,
                        title.ifBlank { "WhatsApp call" },
                        body,
                        if (incoming) "Incoming WhatsApp call" else "WhatsApp call active",
                        false,
                        callState = if (incoming) OtcTbtPacketBuilder.CallState.INCOMING else OtcTbtPacketBuilder.CallState.ACTIVE
                    )
                }
                title.isNotBlank() -> sendEvent(ACTION_MESSAGE_ALERT, title, body, "WhatsApp", true)
            }
            return
        }
        if (sbn.packageName in SMS_PACKAGES) {
            if (title.isNotBlank() && body.isNotBlank()) sendEvent(ACTION_MESSAGE_ALERT, title, body, "SMS", true)
            return
        }
        if (sbn.packageName in CALL_PACKAGES || notification.category == Notification.CATEGORY_CALL) {
            val missed = notification.category == Notification.CATEGORY_MISSED_CALL ||
                raw.contains("missed call", ignoreCase = true)
            when {
                missed -> sendEvent(ACTION_MISSED_CALL, title.ifBlank { "Missed call" }, body, "Missed call", false)
                notification.category == Notification.CATEGORY_CALL -> {
                    val incoming = raw.contains("incoming", ignoreCase = true) ||
                        raw.contains("calling", ignoreCase = true) ||
                        notification.flags and Notification.FLAG_ONGOING_EVENT == 0
                    sendEvent(ACTION_CALL_STATE, title.ifBlank { "Unknown caller" }, body,
                        if (incoming) "Incoming call" else "Call active", false,
                        callState = if (incoming) OtcTbtPacketBuilder.CallState.INCOMING else OtcTbtPacketBuilder.CallState.ACTIVE)
                }
            }
            return
        }

        // Ignore unrelated notifications (YouTube, social feeds, system status, etc.).
        // Only explicitly recognised calls and message notifications are surfaced.
        if (notification.category == Notification.CATEGORY_MESSAGE ||
            sbn.packageName in OTHER_MESSAGING_PACKAGES) {
            if (title.isNotBlank() && body.isNotBlank()) {
                sendEvent(ACTION_MESSAGE_ALERT, title, body, appLabel(sbn.packageName), true)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        when {
            sbn.packageName == GOOGLE_MAPS_PACKAGE -> {
                sendBroadcast(Intent(NavigationInstruction.ACTION_UPDATED).setPackage(packageName).apply {
                    putExtra("active", false)
                })
            }
            sbn.packageName in CALL_PACKAGES || (sbn.packageName in WHATSAPP_PACKAGES && isWhatsAppCallNotification(sbn)) -> {
                val anotherCallNotification = activeNotifications?.any {
                    (it.packageName in CALL_PACKAGES && it.notification.category == Notification.CATEGORY_CALL) ||
                        (it.packageName in WHATSAPP_PACKAGES && isWhatsAppCallNotification(it))
                } == true
                if (!anotherCallNotification) sendEvent(
                    ACTION_CALL_STATE, "", "", "Call ended", false,
                    callState = OtcTbtPacketBuilder.CallState.NONE
                )
            }
        }
    }

    private fun appLabel(packageName: String): String = when (packageName) {
        "org.telegram.messenger" -> "Telegram"
        "com.facebook.orca", "com.facebook.mlite" -> "Messenger"
        "org.thoughtcrime.securesms", "com.signal" -> "Signal"
        "com.discord" -> "Discord"
        "com.microsoft.teams" -> "Teams"
        "com.skype.raider" -> "Skype"
        "com.instagram.android" -> "Instagram"
        else -> "Message"
    }

    private fun isWhatsAppCallNotification(sbn: StatusBarNotification): Boolean {
        val notification = sbn.notification ?: return false
        if (notification.category == Notification.CATEGORY_MISSED_CALL) return false
        if (notification.category == Notification.CATEGORY_CALL) return true
        val extras = notification.extras
        val raw = listOf(
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        ).joinToString(" ")
        if (raw.contains("missed", ignoreCase = true)) return false
        return raw.contains("incoming voice call", ignoreCase = true) ||
            raw.contains("incoming video call", ignoreCase = true) ||
            raw.contains("voice call", ignoreCase = true) ||
            raw.contains("video call", ignoreCase = true) ||
            raw.contains("calling", ignoreCase = true)
    }

    private fun sendNavigation(instruction: NavigationInstruction) {
        sendBroadcast(Intent(NavigationInstruction.ACTION_UPDATED).setPackage(packageName).apply {
            putExtra("active", true)
            putExtra("maneuver", instruction.maneuver)
            putExtra("distance", instruction.distance)
            putExtra("street", instruction.street)
            putExtra("raw", instruction.raw)
        })
    }

    private fun sendEvent(
        action: String,
        title: String,
        body: String,
        source: String,
        forwardToBike: Boolean,
        callState: OtcTbtPacketBuilder.CallState? = null
    ) {
        sendBroadcast(Intent(action).setPackage(packageName).apply {
            putExtra("title", title)
            putExtra("body", body)
            putExtra("source", source)
            putExtra("forward", forwardToBike)
            callState?.let { putExtra("callState", it.value) }
        })
    }

    companion object {
        const val ACTION_MESSAGE_ALERT = "dev.pulsarconnect.action.MESSAGE_ALERT"
        const val ACTION_CALL_STATE = "dev.pulsarconnect.action.CALL_STATE"
        const val ACTION_MISSED_CALL = "dev.pulsarconnect.action.MISSED_CALL"
        const val ACTION_ACTIVITY_EVENT = "dev.pulsarconnect.action.ACTIVITY_EVENT"

        private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"
        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val SMS_PACKAGES = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.samsung.android.messaging"
        )
        private val OTHER_MESSAGING_PACKAGES = setOf(
            "org.telegram.messenger",
            "com.facebook.orca",
            "com.facebook.mlite",
            "org.thoughtcrime.securesms",
            "com.signal",
            "com.discord",
            "com.microsoft.teams",
            "com.skype.raider",
            "com.instagram.android"
        )
        private val CALL_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.android.phone"
        )
    }
}
