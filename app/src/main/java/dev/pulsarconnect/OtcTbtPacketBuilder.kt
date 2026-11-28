package dev.pulsarconnect

import java.nio.charset.StandardCharsets
import java.util.Calendar

/**
 * OTC cluster display packet encoders based on publicly documented/reverse-engineered
 * PulsarNav protocol research. These frames are not an official Bajaj API.
 *
 * Writes are limited to the dedicated navigation, general-status, alert and missed-call
 * characteristics. Never use these encoders for vehicle-control characteristics.
 */
object OtcTbtPacketBuilder {
    const val SERVICE_UUID = "0010676e-6972-6565-6e69-676e4543544f"
    const val NAVIGATION_UUID = "0110676e-6972-6565-6e69-676e4543544f"
    const val GENERAL_UUID = "0210676e-6972-6565-6e69-676e4543544f"
    const val MISSED_CALLS_UUID = "0310676e-6972-6565-6e69-676e4543544f"
    const val ALERTS_UUID = "0410676e-6972-6565-6e69-676e4543544f"
    const val PLAYLIST_UUID = "0510676e-6972-6565-6e69-676e4543544f"
    const val MEDIA_UUID = "0610676e-6972-6565-6e69-676e4543544f"
    const val FAVOURITES_UUID = "0910676e-6972-6565-6e69-676e4543544f"
    const val HANDLEBAR_UUID = "0a10676e-6972-6565-6e69-676e4543544f"
    const val RECENT_CALLS_UUID = "0b10676e-6972-6565-6e69-676e4543544f"

    enum class CallState(val value: Int) { NONE(0), INCOMING(1), OUTGOING(2), ACTIVE(3), ENDED(4) }

    private var heartbeatCounter = 0

    fun build(instruction: NavigationInstruction): ByteArray {
        val stepMeters = instruction.distanceMeters.coerceAtLeast(0)
        val totalMeters = instruction.totalDistanceMeters.coerceAtLeast(0)
        val step = formatDistance(stepMeters.toDouble())
        val total = formatDistance(totalMeters.toDouble())
        val bytes = ByteArray(48)

        var flags = 1 or ((step[0].toInt() and 1) shl 4)
        val eta = Calendar.getInstance().apply {
            if (instruction.etaHour !in 1..12 && instruction.etaMinutes > 0) add(Calendar.MINUTE, instruction.etaMinutes)
        }
        val etaIsAm = if (instruction.etaHour in 1..12) instruction.etaIsAm else eta.get(Calendar.AM_PM) == Calendar.AM
        if (!etaIsAm) flags = flags or 0x80
        bytes[0] = flags.toByte()

        var icon = instruction.maneuverOpcode.coerceIn(66, 90)
        if (stepMeters in 0..99 && icon != 72 && icon < 98) icon += 32
        bytes[1] = icon.toByte()
        bytes[2] = step[4]
        bytes[3] = step[3]
        bytes[4] = step[2]
        bytes[5] = step[1]
        bytes[6] = (if (instruction.etaHour in 1..12) instruction.etaMinute else eta.get(Calendar.MINUTE)).coerceIn(0, 59).toByte()
        val hour = if (instruction.etaHour in 1..12) instruction.etaHour else eta.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        bytes[7] = ((hour and 0x0F) or ((instruction.roundaboutExit.coerceIn(0, 8) and 0x0F) shl 4)).toByte()

        bytes[8] = total[4]
        bytes[9] = total[3]
        bytes[10] = total[2]
        bytes[11] = total[1]
        bytes[12] = ((total[0].toInt() and 1) or (1 shl 2)).toByte()
        bytes[13] = 0

        val street = cleanAscii(instruction.street.ifBlank { instruction.maneuver }, 31)
        val text = street.toByteArray(StandardCharsets.US_ASCII)
        bytes[14] = text.size.toByte()
        text.copyInto(bytes, destinationOffset = 15, endIndex = text.size)
        bytes[46] = 0
        bytes[47] = checksum(bytes, 47)
        return bytes
    }

    fun stop(): ByteArray {
        val bytes = ByteArray(48)
        bytes[47] = checksum(bytes, 47)
        return bytes
    }

    fun buildGeneralPacket(
        batteryPercent: Int,
        callState: CallState = CallState.NONE,
        callerName: String? = null,
        missedCallCount: Int = 0,
        legacy: Boolean = false
    ): ByteArray {
        heartbeatCounter = (heartbeatCounter + 1) and 0xFF
        val bytes = ByteArray(if (legacy) 55 else 89)
        bytes[0] = 0xC8.toByte() // volume 8 + OTC marker
        val bars = if (legacy) when {
            batteryPercent >= 80 -> 4
            batteryPercent >= 60 -> 3
            batteryPercent >= 40 -> 2
            batteryPercent >= 20 -> 1
            else -> 0
        } else when {
            batteryPercent >= 75 -> 3
            batteryPercent >= 50 -> 2
            batteryPercent >= 25 -> 1
            else -> 0
        }
        bytes[1] = (((bars and (if (legacy) 7 else 3)) shl (if (legacy) 3 else 4)) or callState.value).toByte()
        bytes[2] = 4
        if (legacy) {
            bytes[3] = if (callState == CallState.ACTIVE) 1 else 0
            bytes[4] = if (callState == CallState.ACTIVE) 0 else 1
        }
        bytes[13] = missedCallCount.coerceIn(0, 255).toByte()
        val hasCaller = callState == CallState.INCOMING || callState == CallState.ACTIVE
        if (hasCaller && !callerName.isNullOrBlank()) {
            bytes[18] = 1
            var name = cleanAscii(callerName, if (legacy) 30 else 32)
            if (name.length <= 6) name += "   "
            val encoded = name.toByteArray(StandardCharsets.UTF_8)
            if (legacy) {
                bytes[20] = encoded.size.coerceAtMost(30).toByte()
                encoded.copyInto(bytes, 21, endIndex = encoded.size.coerceAtMost(30))
            } else {
                bytes[19] = encoded.size.coerceAtMost(32).toByte()
                encoded.copyInto(bytes, 20, endIndex = encoded.size.coerceAtMost(32))
            }
        }
        if (legacy) {
            bytes[53] = heartbeatCounter.toByte()
        } else {
            bytes[54] = heartbeatCounter.toByte()
            val model = cleanAscii(android.os.Build.MODEL ?: "Android", 32).toByteArray(StandardCharsets.UTF_8)
            bytes[55] = model.size.toByte()
            model.copyInto(bytes, 56, endIndex = model.size)
            bytes[88] = checksum(bytes, 88)
        }
        return bytes
    }

    fun buildAlert(sender: String, isWhatsApp: Boolean): ByteArray {
        val bytes = ByteArray(44)
        bytes[0] = if (isWhatsApp) 2 else 1
        val name = cleanAscii(sender, 32).toByteArray(StandardCharsets.UTF_8)
        bytes[1] = name.size.toByte()
        name.copyInto(bytes, 2, endIndex = name.size)
        val epoch = System.currentTimeMillis() / 1000L
        bytes[34] = (epoch shr 24).toByte()
        bytes[35] = (epoch shr 16).toByte()
        bytes[36] = (epoch shr 8).toByte()
        bytes[37] = epoch.toByte()
        return bytes
    }

    fun buildMissedCall(callerName: String, callerNumber: String = ""): ByteArray {
        val bytes = ByteArray(63)
        bytes[0] = 1
        val name = cleanAscii(callerName, 32).toByteArray(StandardCharsets.UTF_8)
        bytes[1] = name.size.toByte()
        name.copyInto(bytes, 2, endIndex = name.size)
        val phone = callerNumber.filter { it.isDigit() || it == '+' }.take(18)
            .toByteArray(StandardCharsets.US_ASCII)
        bytes[34] = phone.size.toByte()
        phone.copyInto(bytes, 35, endIndex = phone.size)
        val epoch = System.currentTimeMillis() / 1000L
        bytes[53] = (epoch shr 24).toByte()
        bytes[54] = (epoch shr 16).toByte()
        bytes[55] = (epoch shr 8).toByte()
        bytes[56] = epoch.toByte()
        return bytes
    }

    private fun formatDistance(meters: Double): ByteArray {
        val value = if (meters < 1000.0) meters.toInt().toDouble() else meters / 1000.0
        val unit = if (meters < 1000.0) 1 else 0
        val integer = value.toInt()
        val fraction = ((value - integer) * 100.0).toInt()
        return byteArrayOf(
            unit.toByte(),
            ((integer shr 8) and 0xFF).toByte(),
            (integer and 0xFF).toByte(),
            ((fraction shr 8) and 0xFF).toByte(),
            (fraction and 0xFF).toByte()
        )
    }

    private fun cleanAscii(value: String, max: Int): String =
        value.replace(Regex("[^0-9a-zA-Z.]"), " ").trim().take(max)

    private fun checksum(bytes: ByteArray, count: Int): Byte {
        var sum = 0
        for (i in 0 until count) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
        return sum.toByte()
    }
}
