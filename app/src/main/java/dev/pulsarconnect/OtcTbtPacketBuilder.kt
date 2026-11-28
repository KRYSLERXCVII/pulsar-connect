package dev.pulsarconnect

import java.nio.charset.StandardCharsets
import java.util.Calendar

/**
 * Clean-room encoder for the documented/reverse-engineered OTC 48-byte TBT frame.
 * This encoder is only used for the dedicated navigation characteristic.
 */
object OtcTbtPacketBuilder {
    const val SERVICE_UUID = "0010676e-6972-6565-6e69-676e4543544f"
    const val NAVIGATION_UUID = "0110676e-6972-6565-6e69-676e4543544f"
    const val ALERTS_UUID = "0410676e-6972-6565-6e69-676e4543544f"
    const val FRAME_SIZE = 48

    fun build(instruction: NavigationInstruction): ByteArray {
        val bytes = ByteArray(FRAME_SIZE)
        val stepMeters = instruction.distanceMeters.coerceAtLeast(0)
        val totalMeters = instruction.totalDistanceMeters.coerceAtLeast(0)
        val step = formatDistance(stepMeters)
        val total = formatDistance(totalMeters)
        val opcode = instruction.maneuverOpcode.coerceIn(66, 90)
        bytes[1] = (if (stepMeters in 0..99 && opcode != 72) opcode + 32 else opcode).toByte()
        bytes[2] = step[4]
        bytes[3] = step[3]
        bytes[4] = step[2]
        bytes[5] = step[1]

        val calendar = Calendar.getInstance().apply {
            if (instruction.etaMinutes > 0) add(Calendar.MINUTE, instruction.etaMinutes)
        }
        val isAm = calendar.get(Calendar.AM_PM) == Calendar.AM
        bytes[0] = (((step[0].toInt() and 1) shl 4) or 1 or (if (isAm) 0 else 0x80)).toByte()
        var hour = calendar.get(Calendar.HOUR)
        if (hour == 0) hour = 12
        bytes[6] = calendar.get(Calendar.MINUTE).toByte()
        bytes[7] = hour.toByte()

        bytes[8] = total[4]
        bytes[9] = total[3]
        bytes[10] = total[2]
        bytes[11] = total[1]
        bytes[12] = ((total[0].toInt() and 1) or (1 shl 2)).toByte()

        val street = instruction.street.ifBlank { instruction.maneuver }
            .replace(Regex("[^0-9a-zA-Z.]"), " ")
            .trim()
            .take(31)
        val text = street.toByteArray(StandardCharsets.US_ASCII)
        bytes[14] = text.size.toByte()
        text.copyInto(bytes, destinationOffset = 15, endIndex = text.size)

        var checksum = 0
        for (i in 0 until 47) checksum = (checksum + (bytes[i].toInt() and 0xFF)) and 0xFF
        bytes[47] = checksum.toByte()
        return bytes
    }

    fun buildWhatsAppAlert(sender: String): ByteArray {
        val packet = ByteArray(44)
        packet[0] = 2
        val safeName = sender.replace(Regex("[^\\x20-\\x7E]"), " ").trim().take(32)
        val name = safeName.toByteArray(StandardCharsets.US_ASCII)
        packet[1] = name.size.toByte()
        name.copyInto(packet, destinationOffset = 2)
        val epoch = System.currentTimeMillis() / 1000L
        packet[34] = ((epoch shr 24) and 0xFF).toByte()
        packet[35] = ((epoch shr 16) and 0xFF).toByte()
        packet[36] = ((epoch shr 8) and 0xFF).toByte()
        packet[37] = (epoch and 0xFF).toByte()
        return packet
    }

    fun stop(): ByteArray {
        val bytes = ByteArray(FRAME_SIZE)
        var checksum = 0
        for (i in 0 until 47) checksum = (checksum + (bytes[i].toInt() and 0xFF)) and 0xFF
        bytes[47] = checksum.toByte()
        return bytes
    }

    private fun formatDistance(meters: Int): ByteArray {
        val value = if (meters < 1000) meters.toDouble() else meters / 1000.0
        val unit = if (meters < 1000) 1 else 0
        val integer = value.toInt()
        val fraction = ((value - integer) * 100).toInt()
        return byteArrayOf(
            unit.toByte(),
            ((integer shr 8) and 0xFF).toByte(),
            (integer and 0xFF).toByte(),
            ((fraction shr 8) and 0xFF).toByte(),
            (fraction and 0xFF).toByte()
        )
    }
}
