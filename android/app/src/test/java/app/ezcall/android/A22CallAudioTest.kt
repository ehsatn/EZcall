package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class A22CallAudioTest {
    @Test fun onlyReportedFirmwareAndIsolatedShellCanProbe() {
        assertTrue(A22CallAudio.matches(34, "SM-N950F", "eng.ivanme.20240619.135600"))
        assertFalse(A22CallAudio.matches(34, "SM-N950F", "other"))
        assertFalse(A22CallAudio.matches(33, "SM-N950F", "eng.ivanme.20240619.135600"))
        assertTrue(A22CallAudio.matches(33, "SM-A226B", "A226BXXSBDZC3"))
        assertTrue(A22CallAudio.matches(34, "SM-A045F", "A045FXXSGEZH2"))
        assertFalse(A22CallAudio.matches(33, "SM-A045F", "A045FXXSGEZH2"))
        assertFalse(A22CallAudio.matches(34, "SM-A045F", "A045FXXS4CWK2"))
        assertFalse(A22CallAudio.matches(34, "SM-A226B", "A226BXXSBDZC3"))
        assertFalse(A22CallAudio.matches(33, "SM-A226B", "A226BXXSBDZC4"))
        assertFalse(A22CallAudio.matches(33, "SM-A225F", "A226BXXSBDZC3"))
        assertFalse(A22CallAudio.matches(33, "SM-A325F", "A325FXXSCDYB2"))
        for (uid in listOf(0, 2000, 10100)) for (sim in SimPath.entries)
            for (method in HandsetMethod.entries) for (flags in 0..7) {
                val expected = uid == 2000 && flags == 3 && method == HandsetMethod.MUTE &&
                    sim in listOf(SimPath.RX, SimPath.CALL_RX)
                assertEquals(expected, A22CallAudio.allows(uid, sim, flags and 1 != 0,
                    flags and 2 != 0, method, flags and 4 != 0))
            }
    }

    @Test fun missingTxAtAnswerCanStartDiscoveryButCannotCarrySpeech() {
        assertTrue(Samsung13Recorder.canProbe(true, 1, 0, true))
        assertFalse(Samsung13Recorder.canProbe(true, 1, 0, false))
        assertFalse(Samsung13Recorder.canProbe(true, 1, 2, true))
        val test = CallAudioCalibration()
        val base = CallAudioCalibration.Route(true, CallMedia.COC)
        test.arm("receiver", liveConversation = true)
        test.bind("call", listOf(base), samsungRecorder = true, autoMinimum = true)
        for (sim in listOf(SimPath.RX, SimPath.CALL_RX)) {
            val route = test.route!!
            assertEquals(base.copy(method = HandsetMethod.MUTE, sim = sim), route)
            val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true, method = route.method, sim = route.sim)
            val decoded = AudioBridge.CallStart.decode(request.encode())!!
            assertTrue(A22CallAudio.allows(2000, decoded.sim, decoded.mode == AudioBridge.MODE_IN_CALL,
                decoded.isolateHandset, decoded.method, decoded.micTrial))
            assertFalse(sim.acceptsOutput(0, null, null, false))
            assertFalse(sim.matchesPort(null, null, true))
            assertFalse(sim.matchesPort(3, 4, true))
            assertFalse(sim.matchesPort(3, 3, false))
            assertTrue(sim.matchesPort(3, 3, true))
            test.advance()
        }
        assertEquals(base, test.route)
    }

    @Test fun redirectRequiresIsolatedShellAndCannotEnablePortOrMicTrials() {
        for (uid in listOf(0, 2000, 10100)) for (sim in SimPath.entries)
            for (method in HandsetMethod.entries) for (flags in 0..7) {
                val expected = uid == 2000 && flags == 3 && method == HandsetMethod.MUTE && sim == SimPath.SYSTEM
                assertEquals(expected, A22CallAudio.allowsRedirect(uid, sim, flags and 1 != 0,
                    flags and 2 != 0, method, flags and 4 != 0))
            }
    }

    @Test fun liveRedirectFollowsNormalRecordersAndStaysOnTheConfirmedTransport() {
        for (media in CallMedia.entries) {
            val base = CallAudioCalibration.Route(true, media)
            val test = CallAudioCalibration()
            test.arm("receiver", liveConversation = true)
            test.bind("call", listOf(base), samsungRecorder = true, samsungRedirect = true, autoMinimum = true)
            for (sim in listOf(SimPath.RX, SimPath.CALL_RX)) {
                assertEquals(base.copy(method = HandsetMethod.MUTE, sim = sim), test.route)
                test.advance()
            }
            val redirect = base.copy(normal = false, method = HandsetMethod.MUTE)
            assertEquals(redirect, test.route)
            assertNull(test.liveStep)
            test.active("call", 0, attempt = 3, readiness = 1)
            val saved = test.saveLive(test.liveStep!!)!!
            assertEquals(redirect, CallAudioCalibration.decode(saved.encode()))
            for (other in CallMedia.entries) assertEquals(other == media, Samsung13Recorder.savedRedirect(saved, other))
            assertFalse(Samsung13Recorder.savedRedirect(base, media))
            assertFalse(Samsung13Recorder.savedRedirect(saved.copy(method = HandsetMethod.DEFAULT), media))
            val request = AudioBridge.CallStart(AudioBridge.MODE_REDIRECT, false, true, method = saved.method)
            assertEquals(request, AudioBridge.CallStart.decode(request.encode()))
        }
    }

    @Test fun redirectExcludedFromInternetGuidedAndOtherFirmwareTrials() {
        val base = CallAudioCalibration.Route(true, CallMedia.GATT)
        for (flags in 0..6) {
            val live = flags and 1 != 0
            val test = CallAudioCalibration()
            test.arm("receiver", liveConversation = live, guidedNumber = !live)
            test.bind("call", listOf(base), samsungRecorder = true, samsungRedirect = flags and 2 != 0,
                internet = flags and 4 == 0)
            while (test.route != null) {
                assertTrue(test.route!!.normal)
                test.advance()
            }
        }
    }

    @Test fun diagnosticsStayLocal() {
        val prefix = "attempt=1 stage=uplink_open route=normal received_ms=0 voiced_ms=0 a22_probe="
        for (result in listOf("policy", "late_tx", "raw_tx", "unreported", "ambiguous", "wrong_output",
            "redirect_request", "redirect_rx", "redirect_tx", "redirect_refused")) {
            val parsed = AudioDiagnostics.attempt(prefix + result)!!
            assertEquals(result, parsed["a22_probe"])
            assertFalse("a22_probe" in AudioDiagnostics.forUpload(parsed))
        }
        assertNull(AudioDiagnostics.attempt(prefix + "unknown"))
    }
}
