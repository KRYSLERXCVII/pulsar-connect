package dev.pulsarconnect

import java.util.Locale

data class NavigationInstruction(
    val maneuver: String,
    val distance: String,
    val street: String,
    val raw: String,
    val distanceMeters: Int = 0,
    val totalDistanceMeters: Int = 0,
    val etaMinutes: Int = 0,
    val maneuverOpcode: Int = 71
) {
    companion object {
        const val ACTION_UPDATED = "dev.pulsarconnect.action.NAVIGATION_UPDATED"
    }
}

object GoogleMapsStepParser {
    private val distancePattern = Regex("(?i)(\\d+(?:[.,]\\d+)?)\\s*(km|mi|ft|yd|m)\\b")
    private val etaPattern = Regex("(?i)(\\d+)\\s*(?:min|mins|minute|minutes|hr|hrs|hour|hours)")

    fun parse(title: String?, text: String?, subText: String?, bigText: String?): NavigationInstruction? {
        val parts = listOf(title, text, subText, bigText)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
        if (parts.isEmpty()) return null

        val raw = parts.joinToString(" • ")
        val lower = raw.lowercase(Locale.ROOT)
        val (maneuver, opcode) = when {
            "u-turn" in lower || "uturn" in lower -> "U-turn" to if ("right" in lower) 80 else 79
            "sharp left" in lower -> "Sharp left" to 69
            "sharp right" in lower -> "Sharp right" to 70
            "slight left" in lower || "bear left" in lower -> "Slight left" to 67
            "slight right" in lower || "bear right" in lower -> "Slight right" to 68
            "keep left" in lower -> "Keep left" to 90
            "keep right" in lower -> "Keep right" to 88
            "turn left" in lower || "left onto" in lower || "take a left" in lower -> "Turn left" to 73
            "turn right" in lower || "right onto" in lower || "take a right" in lower -> "Turn right" to 74
            "roundabout" in lower || "rotary" in lower -> "Roundabout" to if ("left" in lower) 85 else 78
            "merge" in lower -> "Merge" to 86
            "exit" in lower || "ramp" in lower -> if ("left" in lower) "Exit left" to 75 else "Exit right" to 76
            "destination" in lower || "arrived" in lower -> "Destination" to 72
            "continue" in lower || "straight" in lower -> "Continue straight" to 71
            else -> return null
        }

        val distanceMatch = parts.asSequence()
            .flatMap { distancePattern.findAll(it).asSequence() }
            .firstOrNull()
        val amount = distanceMatch?.groupValues?.getOrNull(1)?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
        val unit = distanceMatch?.groupValues?.getOrNull(2)?.lowercase(Locale.ROOT)
        val meters = when (unit) {
            "km" -> (amount * 1000).toInt()
            "mi" -> (amount * 1609.344).toInt()
            "ft" -> (amount * 0.3048).toInt()
            "yd" -> (amount * 0.9144).toInt()
            "m" -> amount.toInt()
            else -> 0
        }
        val eta = etaPattern.findAll(raw).sumOf {
            val value = it.groupValues[1].toIntOrNull() ?: 0
            if (it.value.contains("h", true)) value * 60 else value
        }.coerceAtMost(24 * 60)

        val street = parts.firstOrNull { part ->
            part != title && !distancePattern.containsMatchIn(part) &&
                !etaPattern.containsMatchIn(part) &&
                !part.equals("Google Maps", ignoreCase = true) &&
                !part.contains("arriv", ignoreCase = true)
        }.orEmpty()

        return NavigationInstruction(
            maneuver = maneuver,
            distance = distanceMatch?.value.orEmpty(),
            street = street,
            raw = raw,
            distanceMeters = meters,
            totalDistanceMeters = meters,
            etaMinutes = eta,
            maneuverOpcode = opcode
        )
    }
}
