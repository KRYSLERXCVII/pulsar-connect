package dev.pulsarconnect

import java.util.Calendar
import java.util.Locale

data class NavigationInstruction(
    val maneuver: String,
    val distance: String,
    val street: String,
    val raw: String,
    val distanceMeters: Int = 0,
    val totalDistanceMeters: Int = 0,
    val etaMinutes: Int = 0,
    val maneuverOpcode: Int = 71,
    val roundaboutExit: Int = 0,
    val etaHour: Int = 0,
    val etaMinute: Int = 0,
    val etaIsAm: Boolean = true
) {
    companion object {
        const val ACTION_UPDATED = "dev.pulsarconnect.action.NAVIGATION_UPDATED"
    }
}

object GoogleMapsStepParser {
    private val distancePattern = Regex("(?i)(\\d+(?:[.,]\\d+)?)\\s*(km|mi|ft|yd|m)\\b")
    private val durationPattern = Regex("(?i)(\\d+)\\s*(min|mins|minute|minutes|hr|hrs|hour|hours)")
    private val clockPattern = Regex("(?i)(\\d{1,2}):(\\d{2})\\s*([ap]m)?")
    private val exitPattern = Regex("(?i)(?:take\\s+(?:the\\s+)?)?(\\d+)(?:st|nd|rd|th)?\\s+exit|exit\\s+(\\d+)")

    fun parse(title: String?, text: String?, subText: String?, bigText: String?): NavigationInstruction? {
        val parts = listOf(title, text, subText, bigText)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
        if (parts.isEmpty()) return null
        val raw = parts.joinToString(" • ")
        val lower = raw.lowercase(Locale.ROOT)
        val stepSource = listOf(title, text, bigText).filterNotNull().firstOrNull { distancePattern.containsMatchIn(it) }
        val stepMatch = stepSource?.let { distancePattern.find(it) }
        val stepMeters = stepMatch?.let(::distanceToMeters) ?: 0
        val totalSource = subText?.takeIf { distancePattern.containsMatchIn(it) }
            ?: parts.firstOrNull { it != stepSource && distancePattern.containsMatchIn(it) }
        val totalMatch = totalSource?.let { distancePattern.find(it) }
        val totalMeters = totalMatch?.let(::distanceToMeters) ?: 0

        val (maneuver, opcode) = when {
            ("you have arrived" in lower || "you've arrived" in lower || "arrived at destination" in lower ||
                "welcome to your destination" in lower) || (("destination" in lower || "arrived" in lower) && stepMeters <= 25) -> "Destination" to 72
            "roundabout" in lower || "rotary" in lower -> if ("left" in lower || "counterclockwise" in lower) "Roundabout left" to 85 else "Roundabout right" to 78
            "u-turn" in lower || "uturn" in lower -> if ("right" in lower) "U-turn right" to 80 else "U-turn left" to 79
            "sharp left" in lower -> "Sharp left" to 69
            "sharp right" in lower -> "Sharp right" to 70
            "slight left" in lower || "bear left" in lower -> "Slight left" to 67
            "slight right" in lower || "bear right" in lower -> "Slight right" to 68
            "keep left" in lower -> "Keep left" to 90
            "keep right" in lower -> "Keep right" to 88
            "fork" in lower && "left" in lower -> "Fork left" to 81
            "fork" in lower && "right" in lower -> "Fork right" to 82
            "turn left" in lower || "left onto" in lower || "take a left" in lower || "exit left" in lower -> "Turn left" to 73
            "turn right" in lower || "right onto" in lower || "take a right" in lower || "exit right" in lower -> "Turn right" to 74
            "ramp" in lower && "left" in lower -> "Ramp left" to 75
            "ramp" in lower && "right" in lower -> "Ramp right" to 76
            "merge" in lower -> "Merge" to 86
            "head north" in lower || "head south" in lower || "head east" in lower || "head west" in lower ||
                "head toward" in lower || "continue" in lower || "straight" in lower || "stay on" in lower -> "Continue straight" to 71
            else -> return null
        }

        val etaDuration = durationPattern.findAll(raw).fold(0) { total, match ->
            val value = match.groupValues[1].toIntOrNull() ?: 0
            total + if (match.groupValues[2].startsWith("h", true)) value * 60 else value
        }.coerceAtMost(24 * 60)
        val clock = parts.asSequence().mapNotNull { clockPattern.find(it) }.firstOrNull()
        val now = Calendar.getInstance().apply { if (etaDuration > 0) add(Calendar.MINUTE, etaDuration) }
        var etaHour = now.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        var etaMinute = now.get(Calendar.MINUTE)
        var etaIsAm = now.get(Calendar.AM_PM) == Calendar.AM
        if (clock != null) {
            etaHour = clock.groupValues[1].toIntOrNull()?.coerceIn(1, 12) ?: etaHour
            etaMinute = clock.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: etaMinute
            etaIsAm = when (clock.groupValues.getOrNull(3)?.lowercase(Locale.ROOT)) {
                "am" -> true
                "pm" -> false
                else -> etaIsAm
            }
        }

        val exitMatch = exitPattern.find(raw)
        val roundaboutExit = (exitMatch?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.toIntOrNull() ?: 0)
            .coerceIn(0, 8)
        val streetCandidate = subText?.takeIf { it != totalSource && !durationPattern.containsMatchIn(it) }
            ?: listOfNotNull(text, bigText).firstOrNull { it != stepSource && !distancePattern.containsMatchIn(it) }
            ?: ""
        val street = streetCandidate
            .replace(Regex("(?i)^(?:head (?:north|south|east|west|toward)|turn (?:left|right|sharp left|sharp right|slight left|slight right)|keep (?:left|right)|continue (?:onto|on|straight)?|take a (?:left|right))\\s*(?:on|onto|toward|at)?\\s*"), "")
            .replace(Regex("[^0-9a-zA-Z. ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim().take(18)

        return NavigationInstruction(
            maneuver = maneuver,
            distance = stepMatch?.value.orEmpty(),
            street = street,
            raw = raw,
            distanceMeters = stepMeters,
            totalDistanceMeters = totalMeters,
            etaMinutes = etaDuration,
            maneuverOpcode = opcode,
            roundaboutExit = roundaboutExit,
            etaHour = etaHour,
            etaMinute = etaMinute,
            etaIsAm = etaIsAm
        )
    }

    private fun distanceToMeters(match: MatchResult): Int {
        val amount = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return 0
        return when (match.groupValues[2].lowercase(Locale.ROOT)) {
            "km" -> (amount * 1000).toInt()
            "mi" -> (amount * 1609.344).toInt()
            "ft" -> (amount * 0.3048).toInt()
            "yd" -> (amount * 0.9144).toInt()
            else -> amount.toInt()
        }.coerceAtLeast(0)
    }
}
