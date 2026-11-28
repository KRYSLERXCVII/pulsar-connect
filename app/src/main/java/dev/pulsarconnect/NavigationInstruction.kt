package dev.pulsarconnect

import java.util.Locale

data class NavigationInstruction(
    val maneuver: String,
    val distance: String,
    val street: String,
    val raw: String
) {
    companion object {
        const val ACTION_UPDATED = "dev.pulsarconnect.action.NAVIGATION_UPDATED"
    }
}

object GoogleMapsStepParser {
    private val distancePattern = Regex("(?i)(\\d+(?:[.,]\\d+)?)\\s*(km|mi|ft|yd|m)\\b")

    fun parse(title: String?, text: String?, subText: String?, bigText: String?): NavigationInstruction? {
        val parts = listOf(title, text, subText, bigText)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
        if (parts.isEmpty()) return null

        val raw = parts.joinToString(" • ")
        val lower = raw.lowercase(Locale.ROOT)
        val maneuver = when {
            "u-turn" in lower || "uturn" in lower -> "U-turn"
            "sharp left" in lower -> "Sharp left"
            "sharp right" in lower -> "Sharp right"
            "slight left" in lower || "bear left" in lower -> "Slight left"
            "slight right" in lower || "bear right" in lower -> "Slight right"
            "keep left" in lower -> "Keep left"
            "keep right" in lower -> "Keep right"
            "turn left" in lower || "left onto" in lower || "take a left" in lower -> "Turn left"
            "turn right" in lower || "right onto" in lower || "take a right" in lower -> "Turn right"
            "roundabout" in lower || "rotary" in lower -> "Roundabout"
            "merge" in lower -> "Merge"
            "exit" in lower || "ramp" in lower -> if ("left" in lower) "Exit left" else "Exit right"
            "destination" in lower || "arrived" in lower -> "Destination"
            "continue" in lower || "straight" in lower -> "Continue straight"
            else -> return null
        }

        val distance = distancePattern.find(raw)?.value.orEmpty()
        val street = parts.firstOrNull {
            it != title && it != distance && !it.equals("Google Maps", ignoreCase = true) &&
                !it.contains(" min", ignoreCase = true) && !it.contains("arriv", ignoreCase = true)
        }.orEmpty()

        return NavigationInstruction(maneuver, distance, street, raw)
    }
}
