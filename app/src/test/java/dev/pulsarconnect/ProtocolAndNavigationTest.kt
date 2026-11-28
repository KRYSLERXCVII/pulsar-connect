package dev.pulsarconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolAndNavigationTest {
    @Test
    fun navigationFrameHasExpectedLengthAndChecksum() {
        val instruction = NavigationInstruction(
            maneuver = "Turn left",
            distance = "250 m",
            street = "MG Road",
            raw = "Turn left in 250 m",
            distanceMeters = 250,
            totalDistanceMeters = 12_000,
            maneuverOpcode = 73
        )
        val frame = OtcTbtPacketBuilder.build(instruction)
        assertEquals(48, frame.size)
        assertEquals(checksum(frame, 47), frame[47].toInt() and 0xFF)
        assertEquals(1, frame[0].toInt() and 1)
        assertEquals(73, frame[1].toInt() and 0xFF)
    }

    @Test
    fun navigationStopFrameClearsActiveFlagAndHasChecksum() {
        val frame = OtcTbtPacketBuilder.stop()
        assertEquals(48, frame.size)
        assertEquals(0, frame[0].toInt() and 1)
        assertEquals(checksum(frame, 47), frame[47].toInt() and 0xFF)
    }

    @Test
    fun alertAndMissedCallPacketsHaveDocumentedLengths() {
        assertEquals(44, OtcTbtPacketBuilder.buildAlert("Test sender", true).size)
        assertEquals(44, OtcTbtPacketBuilder.buildAlert("Test sender", false).size)
        assertEquals(63, OtcTbtPacketBuilder.buildMissedCall("Test caller", "+911234567890").size)
    }

    @Test
    fun parserExtractsTurnDistanceRouteDistanceAndEta() {
        val step = GoogleMapsStepParser.parse(
            title = "Turn left in 250 m",
            text = "onto MG Road",
            subText = "12 km • 18 min",
            bigText = null
        )
        assertNotNull(step)
        assertEquals(73, step!!.maneuverOpcode)
        assertEquals(250, step.distanceMeters)
        assertEquals(12_000, step.totalDistanceMeters)
        assertEquals(18, step.etaMinutes)
        assertTrue(step.street.contains("MG Road"))
    }

    @Test
    fun parserRecognizesRoundaboutExit() {
        val step = GoogleMapsStepParser.parse(
            title = "At the roundabout, take the 2nd exit",
            text = "onto Park Street in 300 m",
            subText = "5 km • 12 min",
            bigText = null
        )
        assertNotNull(step)
        assertEquals(78, step!!.maneuverOpcode)
        assertEquals(2, step.roundaboutExit)
    }

    private fun checksum(bytes: ByteArray, count: Int): Int {
        var sum = 0
        for (i in 0 until count) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
        return sum
    }
}
