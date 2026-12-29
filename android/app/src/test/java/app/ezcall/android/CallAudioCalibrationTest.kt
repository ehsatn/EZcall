package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioCalibrationTest {
    @Test fun a14Dzk1StartsWithDirectTxAndCanSaveLiveAudio() {
        val firmware = SenderFirmware.profile("SM-A145P", "A145PXXSFDZK1")
        assertTrue(firmware.supportsLiveTest)
        assertFalse(firmware.supportsLiveMicTrial)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A145P", "A145PXXSFDZK2"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A145F", "A145PXXSFDZK1"))
        assertDirectTransmitFirst(firmware)
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true)
        test.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI),
            false, true), testPorts = true, prioritizeTx = firmware.prioritizeTx)
        test.active("call", 0, attempt = 1, readiness = 1)
        val saved = test.saveLive(test.liveStep!!)!!
        assertEquals(CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE, SimPath.TX), saved)
        assertEquals(saved, CallAudioCalibration.decode(saved.encode()))
    }

    @Test fun liveMicTrialIsLimitedToOptInDiagnosticBuilds() {
        assertTrue(SenderFirmware.profile("M2007J3SG", "5b283f610a").supportsLiveMicTrial)
        assertTrue(SenderFirmware.profile("A142", "2612031127").supportsLiveMicTrial)
        assertFalse(SenderFirmware.profile("M2007J3SG", "5b283f610b").supportsLiveMicTrial)
        assertFalse(SenderFirmware.profile("SM-A736B", "A736BXXSCGZL5").supportsLiveMicTrial)
    }

    @Test fun nothingLiveMicIsOneTemporarySystemRouteAndCannotBeSaved() {
        val test = CallAudioCalibration()
        val paths = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), false, true)
        test.arm("receiver", liveConversation = true, micTrial = true)
        test.bind("call", paths, testPorts = true)
        assertTrue(test.micTrial)
        assertEquals(CallAudioCalibration.Route(true, CallMedia.GATT), test.route)
        test.active("call", 0, attempt = 1, readiness = 1)
        val step = test.liveStep!!
        assertFalse(step.hasNext)
        assertNull(test.saveLive(step))
        test.advance()
        assertFalse(test.running || test.micTrial)
        assertNull(test.route)
        test.arm("receiver", liveConversation = true)
        test.bind("next", paths, testPorts = true)
        assertFalse(test.micTrial)
        assertEquals(HandsetMethod.DEFAULT, test.route?.method)
    }

    @Test fun consentedLiveMinimumVolumeIsBoundToTestedTransport() {
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true, minimumVolume = true)
        test.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), false, true),
            testPorts = true)
        assertFalse(test.micTrial || test.guidedNumber)
        test.active("call", 0, attempt = 1, readiness = 1)
        val chosen = test.saveLive(test.liveStep!!)!!
        assertEquals(HandsetMethod.LOW, chosen.methodFor(true, CallMedia.GATT))
        assertEquals(HandsetMethod.DEFAULT, chosen.methodFor(true, CallMedia.COC))
        assertEquals(HandsetMethod.DEFAULT, chosen.methodFor(true, CallMedia.GATT, true))
        assertEquals(chosen, CallAudioCalibration.decode(chosen.encode()))
    }

    @Test fun nothingRxTriesNarrowerSystemInjectionWithFallbackOnlyOnReportedFirmware() {
        val device = SenderFirmware.profile("A142", "2612031127")
        assertEquals(listOf(16000, 48000, 8000), device.systemUplinkRates(SimPath.RX))
        assertEquals(TelephonyPcm.rates, device.systemUplinkRates(SimPath.SYSTEM))
        assertEquals(TelephonyPcm.rates, SenderFirmware.profile("A142", "2611121938").systemUplinkRates(SimPath.RX))
    }

    @Test fun liveConversationUsesRealAudioUntilTheCurrentMethodIsSaved() {
        val test = CallAudioCalibration()
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), true, true)
        test.arm("receiver", liveConversation = true, guidedNumber = true, requireMic = true)
        assertTrue(test.accepts("receiver", true))
        assertFalse(test.accepts("other", true))
        assertFalse(test.accepts("receiver", false))
        test.bind("call", routes, testPorts = true)
        assertFalse(test.guidedNumber || test.requireMic || test.tonesOnly || test.micTrial)
        assertNull(test.guidedCall)
        assertNull(test.liveStep)
        test.active("call", 0, attempt = 1, readiness = 1)
        val first = test.progress()!!.liveStep!!
        assertTrue(first.hasNext)
        test.speak("call")
        assertFalse(test.played("call", 130_000))
        assertFalse(test.reached("call", 130_000))
        assertNull(test.confirm())
        assertEquals(routes.first(), test.route)
        test.advance()
        assertNull(test.saveLive(first))
        test.active("call", 140_000, attempt = 2, readiness = 1)
        val stale = test.liveStep!!
        test.active("call", 141_000, attempt = 2, readiness = 2)
        assertNull(test.saveLive(stale))
        val current = test.liveStep!!
        val rx = routes.first().copy(method = HandsetMethod.MUTE, sim = SimPath.RX)
        assertEquals(rx, test.saveLive(current))
        assertEquals(rx, CallAudioCalibration.decode(test.route!!.encode()))
        assertEquals(CallAudioCalibration.Outcome.MANUAL, test.progress()!!.finished.last().outcome)
        assertFalse(test.running || test.liveConversation || test.directionsVerified)
        assertNull(test.saveLive(current))
    }

    @Test fun nothingLiveModeHonorsCancellationAndDoesNotCarryIntoGuidedCalls() {
        assertTrue(SenderFirmware.profile("A142", "2612031127").supportsLiveTest)
        assertFalse(SenderFirmware.profile("SM-S908E", "S908EXXSEGZK5").supportsLiveTest)
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true)
        test.bind("call", listOf(CallAudioCalibration.Route(true, CallMedia.GATT)))
        test.active("call", 0, attempt = 1, readiness = 1)
        val step = test.liveStep!!
        assertFalse(step.hasNext)
        test.cancel()
        assertNull(test.saveLive(step))
        test.arm("receiver", guidedNumber = true)
        assertTrue(test.guidedNumber)
        assertFalse(test.liveConversation)
    }

    @Test fun a52sKeepsNormalCaptureAndTriesDirectTxBeforeRedirectOnReportedBuildOnly() {
        val firmware = SenderFirmware.profile("SM-A528B", "A528BXXSBGYI3")
        assertEquals(SenderFirmware.GALAXY_A52S_AUDIO, firmware)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A528B", "A528BXXSBGYI4"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A525F", "A528BXXSBGYI3"))
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.WIFI), false, true)
        val test = CallAudioCalibration()
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
            deferRedirect = firmware.deferRedirect)
        val attempts = generateSequence { test.route?.also { test.advance() } }.toList()
        assertEquals(CallAudioCalibration.Route(true, CallMedia.GATT, HandsetMethod.MUTE, SimPath.TX), attempts.first())
        assertEquals(SimPath.BOTH, attempts[1].sim)
        assertEquals(10, attempts.distinct().size)
        assertTrue(attempts.dropLast(2).all { it.normal })
        assertEquals(routes.filterNot { it.normal }, attempts.takeLast(2))
    }

    @Test fun a73Gzl5UsesDirectTxFirstInGuidedAndLiveTests() {
        val firmware = SenderFirmware.profile("SM-A736B", "A736BXXSCGZL5")
        assertTrue(firmware.supportsLiveTest)
        assertEquals(SenderFirmware.UPLINK_CALIBRATION, SenderFirmware.profile("SM-A736B", "A736BXXSCGZH1"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A736B", "A736BXXSCGZL6"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A736U", "A736BXXSCGZL5"))
        val media = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        val routes = CallAudioCalibration.candidates(media, normalFirst = false, redirect = true)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", guidedNumber = !live, liveConversation = live)
            test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
                deferRedirect = firmware.deferRedirect)
            val attempts = generateSequence { test.route?.also { test.advance() } }.toList()
            assertEquals(CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE, SimPath.TX), attempts.first())
            assertEquals(attempts.first().copy(sim = SimPath.BOTH), attempts[1])
            assertEquals(15, attempts.distinct().size)
            assertTrue(attempts.dropLast(3).all { it.normal })
            assertEquals(routes.filterNot { it.normal }, attempts.takeLast(3))
        }
    }

    @Test fun mi10TProTriesDirectTransmitOnlyOnReportedFirmware() {
        val firmware = SenderFirmware.profile("M2007J3SG", "5b283f610a")
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("M2007J3SG", "V14.0.4.0.SJDMIXM"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("M2007J3SY", "5b283f610a"))
        assertTrue(firmware.supportsLiveTest)
        assertEquals(listOf(16000, 48000, 8000), firmware.systemUplinkRates(SimPath.RX))
        assertEquals(TelephonyPcm.rates, firmware.systemUplinkRates(SimPath.SYSTEM))
        assertEquals(TelephonyPcm.rates, SenderFirmware.STANDARD.systemUplinkRates(SimPath.RX))
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), true, true,
            firmware.compareCalibrationModesPerTransport)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", guidedNumber = !live, liveConversation = live)
            test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
                earlyRx = firmware == SenderFirmware.XIAOMI_MI_10T_PRO_AUDIO)
            for (port in listOf(SimPath.TX, SimPath.RX, SimPath.BOTH)) {
                assertEquals(routes.first().copy(method = HandsetMethod.MUTE, sim = port), test.route)
                if (live && port == SimPath.RX) {
                    test.active("call", 0, attempt = 2, readiness = 1)
                    val saved = test.saveLive(test.liveStep!!)!!
                    assertEquals(SimPath.RX, CallAudioCalibration.decode(saved.encode())!!.sim)
                    break
                }
                test.advance()
            }
            if (!live) {
                assertEquals(routes.first(), test.route)
                test.advance()
                assertEquals(routes.first().copy(normal = false), test.route)
            }
        }
    }

    @Test fun silentS22TriesDirectTransmitBeforeTransportChangesWithSystemFallback() {
        val firmware = SenderFirmware.profile("SM-S908E", "S908EXXSEGZK5")
        assertEquals(SenderFirmware.GALAXY_S22_ULTRA_SILENT_UPLINK, firmware)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-S908B", "S908EXXSEGZK5"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-S908E", "S908EXXSEGZK6"))
        assertDirectTransmitFirst(firmware)
    }

    private fun assertDirectTransmitFirst(firmware: SenderFirmware) {
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), true, true)
        val test = CallAudioCalibration()
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx)
        for (port in listOf(SimPath.TX, SimPath.BOTH)) {
            assertEquals(routes.first().copy(method = HandsetMethod.MUTE, sim = port), test.route)
            test.advance()
        }
        assertEquals(routes.first(), test.route)
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, prioritizeTx = firmware.prioritizeTx)
        assertEquals(routes.first(), test.route)
    }

    @Test fun guidedMicTrialNeverRetriesOrSwitchesToAnotherPort() {
        val test = CallAudioCalibration()
        test.arm("receiver", micTrial = true, guidedNumber = true)
        test.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), false, true),
            testPorts = true, prioritizeTx = true)
        assertTrue(test.guidedNumber)
        assertTrue(test.micTrial)
        assertEquals(CallAudioCalibration.Route(true, CallMedia.COC), test.route)
        test.retryNumberOnce()
        test.advance()
        assertNull(test.route)
        assertFalse(test.micTrial)
    }

    @Test fun microphoneTrialIsLimitedToOneNormalAttemptAndRequiresFreshConsent() {
        val test = CallAudioCalibration()
        val normal = CallAudioCalibration.Route(true, CallMedia.COC)
        val routes = listOf(normal.copy(normal = false), normal, first)
        test.arm("receiver", micTrial = true)
        test.bind("call", routes)
        assertEquals(normal, test.route)
        test.active("call", 0)
        test.played("call", 5_000)
        test.speak("call")
        test.played("call", 13_000)
        test.reached("call", 14_000)
        assertEquals(normal, test.confirm())
        assertTrue(test.passedMicTrial)
        assertFalse(test.micTrial)
        test.arm("receiver")
        assertFalse(test.micTrial)
        assertFalse(test.passedMicTrial)
        test.bind("next", routes)
        assertEquals(routes.first(), test.route)
        test.cancel()
        test.arm("receiver", micTrial = true)
        test.bind("failed", routes)
        test.advance()
        assertNull(test.route)
    }

    @Test fun microphoneTrialRequiresExplicitFlagCalibrationAndSupportedIsolation() {
        val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true, micTrial = true)
        assertEquals(request, AudioBridge.CallStart.decode(request.encode()))
        assertTrue(request.allowsMicTrial(true, isolationSupported = true))
        assertFalse(request.allowsMicTrial(false, isolationSupported = true))
        assertFalse(request.allowsMicTrial(true, isolationSupported = false))
        assertFalse(request.copy(micTrial = false).allowsMicTrial(true, isolationSupported = true))
        assertFalse(request.copy(isolateHandset = false).allowsMicTrial(true, isolationSupported = true))
        assertNull(AudioBridge.CallStart.decode(request.copy(mode = AudioBridge.MODE_REDIRECT).encode()))
    }

    @Test fun liveCheckOfferEndsOnCancellationFailureOrUnsupportedRoute() {
        val test = CallAudioCalibration()
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        assertTrue(test.offersTestTo("a"))
        assertFalse(test.offersTestTo("b"))
        test.bind("one", listOf(first))
        assertTrue(test.offersTestTo("a"))
        test.fail("one", audioUnavailable = true)
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        test.cancel()
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        test.bind("two", emptyList())
        assertFalse(test.offersTestTo("a"))
    }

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
            "SM-S908E" to "S908EXXSEGZH4",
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
                test.bind("call", candidates)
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

    @Test fun shortCallOnlyPromotesAnEligibleAlternateForTheSameReceiver() {
        val normal = CallAudioCalibration.Route(true, CallMedia.COC)
        val redirect = normal.copy(normal = false)
        val routes = listOf(normal, first, redirect)
        fun retry(receiver: String, available: List<CallAudioCalibration.Route>, played: Boolean = true): CallAudioCalibration.Route? {
            val test = CallAudioCalibration()
            test.arm("a")
            test.bind("one", routes)
            test.active("one", 0)
            test.speak("one")
            if (played) test.played("one", 16_000)
            test.fail("one")
            assertEquals(CallAudioCalibration.Phase.FAILED, test.phase)
            test.dismissResult()
            test.arm(receiver)
            test.bind("two", available)
            assertFalse(test.directionsVerified)
            return test.route
        }
        assertEquals(redirect, retry("a", routes))
        assertEquals(normal, retry("b", routes))
        assertEquals(normal, retry("a", listOf(normal, first)))
        assertEquals(normal, retry("a", routes, played = false))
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
