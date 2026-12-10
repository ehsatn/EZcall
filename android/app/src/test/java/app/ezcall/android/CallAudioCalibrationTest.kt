package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioCalibrationTest {
    @Test fun armedCalibrationAcceptsOnlyAnIncomingCallFromTheSelectedReceiver() {
        val calibration = CallAudioCalibration()
        calibration.arm("receiver-a")
        assertTrue(calibration.accepts("receiver-a", incoming = true))
        assertFalse(calibration.accepts("receiver-b", incoming = true))
        assertFalse(calibration.accepts("receiver-a", incoming = false))
        calibration.cancel()
        assertFalse(calibration.accepts("receiver-a", incoming = true))
    }
    private val first = CallAudioCalibration.Route(true, CallMedia.GATT)
    private val second = CallAudioCalibration.Route(false, CallMedia.WIFI)

    @Test fun savesOnlyWhenTheCurrentCandidateHasEarlyAndLatePlaybackAndOutgoingVoice() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, second))
        test.active("call", 1_000)
        assertFalse(test.played("wrong-call", 7_000))
        assertFalse(test.played("call", 4_999))
        assertFalse(test.played("call", 5_000))
        test.speak("call")
        assertFalse(test.reached("call", 12_999))
        assertFalse(test.reached("call", 13_000))
        assertNull(test.confirm())
        assertTrue(test.played("call", 14_000))
        assertEquals(first, test.confirm())
        assertEquals(CallAudioCalibration.Phase.PASSED, test.phase)
        assertNull(test.callId)
    }

    @Test fun earlyAudioAloneDoesNotCarryOverToTheNextPath() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, first, second))
        test.active("call", 0)
        test.played("call", 5_000)
        test.advance()
        assertEquals(second, test.route)
        test.active("call", 40_000)
        test.speak("call")
        assertFalse(test.played("call", 53_000))
        assertFalse(test.reached("call", 54_000))
        assertNull(test.confirm())
        test.advance()
        assertEquals(CallAudioCalibration.Phase.FAILED, test.phase)
        assertNull(test.route)
    }

    @Test fun unsupportedRedirectIsOmittedAndEachTransportRoundTripsInTheStoredProfile() {
        val media = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        assertEquals(media.map { CallAudioCalibration.Route(true, it) },
            CallAudioCalibration.candidates(media, normalFirst = false, redirect = false))
        val routes = CallAudioCalibration.candidates(media, normalFirst = false, redirect = true)
        assertEquals(6, routes.size)
        assertEquals(CallAudioCalibration.Route(false, CallMedia.COC), routes.first())
        routes.forEach { assertEquals(it, CallAudioCalibration.decode(it.encode())) }
        assertNull(CallAudioCalibration.decode("redirect|unknown"))
    }

    @Test fun redmiNote9ProComparesBothModesBeforeChangingTransport() {
        val firmware = SenderFirmware.profile("Redmi Note 9 Pro", "1796278719")
        val modes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.WIFI),
            normalFirst = true, redirect = true, compareModesPerTransport = firmware.compareCalibrationModesPerTransport)
        assertEquals(listOf(first, first.copy(normal = false), second.copy(normal = true), second), modes)
        assertFalse(SenderFirmware.profile("Redmi Note 9 Pro", "other").compareCalibrationModesPerTransport)
    }

    @Test fun unisocStallProfileComparesBothModesOnEachAvailableTransportOnTheAffectedBuild() {
        val affectedBuild = "A15.0.33.0.VGWMIXM"
        val media = listOf(CallMedia.GATT, CallMedia.WIFI)
        val expected = listOf(first, first.copy(normal = false), second.copy(normal = true), second)
        for (model in listOf("25028RN03A", "25028PC03G")) {
            val firmware = SenderFirmware.profile(model, affectedBuild)
            assertEquals(SenderFirmware.UNISOC_UPLINK_STALL_CALIBRATION, firmware)
            assertEquals(expected, CallAudioCalibration.candidates(media, normalFirst = true, redirect = true,
                compareModesPerTransport = firmware.compareCalibrationModesPerTransport))
            assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile(model, "A15.0.31.0.VGWMIXM"))
        }
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("25028PC03F", affectedBuild))
    }

    @Test fun uplinkProfilesKeepTheTransportForTheNextTrialOnlyWhenUplinkIsMissing() {
        val alternate = first.copy(normal = false)
        val otherTransport = second.copy(normal = true)
        val candidates = listOf(first, otherTransport, alternate, second)
        val affectedBuilds = listOf(
            "SM-S918B" to "S918BXXUAGZIF", "SM-A566B" to "A566BXXSFDZK1",
            "SM-A736B" to "A736BXXSCGZH1", "SM-F926B" to "F926BXXSJJZH3",
            "23129RAA4G" to "OS2.0.213.0.VNGMIXM"
        )
        for ((model, build) in affectedBuilds) {
            val firmware = SenderFirmware.profile(model, build)
            assertTrue(firmware.tryOtherCalibrationModeOnMissingUplink)
            assertFalse(SenderFirmware.profile(model, "other").tryOtherCalibrationModeOnMissingUplink)
            assertFalse(SenderFirmware.profile("other", build).tryOtherCalibrationModeOnMissingUplink)
            for (playbackObserved in listOf(false, true)) {
                val test = CallAudioCalibration()
                test.arm()
                test.bind("call", candidates, firmware.tryOtherCalibrationModeOnMissingUplink)
                test.active("call", 0)
                test.speak("call")
                if (playbackObserved) test.played("call", CallAudioCalibration.SPEAK_AT_MS)
                test.advance()
                assertEquals(if (playbackObserved) alternate else otherTransport, test.route)
                if (playbackObserved) {
                    test.active("call", 0)
                    test.speak("call")
                    test.played("call", CallAudioCalibration.SPEAK_AT_MS)
                    test.advance()
                    assertEquals(otherTransport, test.route)
                }
            }
        }
    }

    @Test fun unavailableTelephonyAudioStopsThisTestAndAllowsAUserRetry() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, second))
        test.fail("call", audioUnavailable = true)
        assertEquals(CallAudioCalibration.Phase.AUDIO_UNAVAILABLE, test.phase)
        assertNull(test.route)
        assertFalse(test.running)
        test.arm()
        test.bind("next-call", listOf(first, second))
        assertEquals(first, test.route)
    }
}
