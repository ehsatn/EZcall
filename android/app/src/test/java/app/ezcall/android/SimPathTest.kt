package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class SimPathTest {
    @Test fun extendedPathsDoNotCollideWithRateMonitoringOrAcceptUnknownFlags() {
        for (sim in listOf(SimPath.TX_48, SimPath.TX_8, SimPath.CALL_RX, SimPath.TX_16)) {
            val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true,
                method = HandsetMethod.MUTE, sim = sim, monitorRate = true)
            assertEquals(3, request.encode().size)
            assertEquals(request, AudioBridge.CallStart.decode(request.encode()))
            assertNull(AudioBridge.CallStart.decode(request.encode().also { it[2] = 0 }))
            assertNull(AudioBridge.CallStart.decode(request.encode().also { it[2] = 2 }))
        }
        assertEquals(2, AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true,
            method = HandsetMethod.MUTE, sim = SimPath.TX).encode().size)
    }

    private val base = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE)

    @Test fun onlyIndependentEndpointsCanOperateWithoutTheInterceptionApi() {
        for (path in SimPath.entries) {
            assertEquals(path == SimPath.BOTH, path.canOpen(false, true, true, true, true))
            assertFalse(path.canOpen(null, true, true, true, true))
            if (path == SimPath.SYSTEM) continue
            assertEquals(!path.rx, path.canOpen(true, false, true, true, true))
            assertEquals(!path.tx, path.canOpen(true, true, null, true, true))
            assertFalse(path.canOpen(true, true, true, false, true))
            assertFalse(path.canOpen(true, true, true, true, false))
            assertTrue(path.canOpen(true, true, true, true, true))
        }
    }

    @Test fun portMustMatchTheSelectedModemAndType() {
        assertFalse(SimPath.SYSTEM.acceptsOutput(0, null, null, false, requireReportedOutput = true))
        assertTrue(SimPath.SYSTEM.acceptsOutput(1, null, 18, true, requireReportedOutput = true))
        assertFalse(SimPath.SYSTEM.acceptsOutput(1, null, 2, false, requireReportedOutput = true))
        assertTrue(SimPath.RX.matchesPort(9, 9, true))
        assertFalse(SimPath.RX.matchesPort(9, 10, true))
        assertFalse(SimPath.TX.matchesPort(9, null, false))
        assertFalse(SimPath.TX.matchesPort(9, 9, false))
        assertFalse(SimPath.BOTH.matchesPort(null, null, true))
    }

    @Test fun preferencesDoNotCrossMediaModesOrIsolationMethods() {
        for (path in SimPath.entries) {
            val route = base.copy(sim = path)
            assertEquals(route, CallAudioCalibration.decode(route.encode()))
            assertEquals(path, route.simFor(true, CallMedia.COC))
            assertEquals(SimPath.SYSTEM, route.simFor(false, CallMedia.COC))
            assertEquals(SimPath.SYSTEM, route.simFor(true, CallMedia.WIFI))
            if (path == SimPath.SYSTEM) continue
            assertNull(CallAudioCalibration.decode(route.copy(normal = false).encode()))
            assertNull(CallAudioCalibration.decode(route.copy(method = HandsetMethod.LOW).encode()))
        }
        assertEquals(base, CallAudioCalibration.decode("normal|coc|1"))
        assertNull(CallAudioCalibration.decode("normal|coc|1|other"))
    }

    @Test fun protocolRequiresNormalFullMuteForEveryPortTrial() {
        for (path in SimPath.entries) {
            val req = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, true, true, method = HandsetMethod.MUTE, sim = path)
            assertEquals(req, AudioBridge.CallStart.decode(req.encode()))
            if (path == SimPath.SYSTEM) continue
            for (bad in listOf(req.copy(mode = AudioBridge.MODE_REDIRECT), req.copy(isolateHandset = false),
                req.copy(micTrial = true), req.copy(method = HandsetMethod.DEFAULT), req.copy(method = HandsetMethod.GAIN))) {
                assertNull(AudioBridge.CallStart.decode(bad.encode()))
            }
        }
        assertNull(AudioBridge.CallStart.decode(byteArrayOf(AudioBridge.MODE_IN_CALL.toByte(), -1)))
    }

    @Test fun comparisonCanSaveAnIsolatedPortTrialOnlyAfterBothDirections() {
        val c = CallAudioCalibration()
        c.arm("receiver", compare = true)
        c.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC), true, true), testPorts = true)
        val seen = mutableListOf<CallAudioCalibration.Route>()
        while (c.route != null) {
            val current = checkNotNull(c.route)
            assertTrue(current !in seen)
            seen.add(current)
            c.active("call", 0)
            c.played("call", 5_000)
            c.speak("call")
            c.played("call", 13_000)
            assertFalse(c.verifiedCandidate())
            if (current.sim == SimPath.TX || current.sim == SimPath.SYSTEM) {
                val direct = if (current.sim == SimPath.TX) DirectCallPaths.NONE else DirectCallPaths.BOTH
                assertTrue(c.reached("call", 14_000, direct))
                assertTrue(c.verifiedCandidate())
            }
            c.advance()
        }
        assertEquals(7, seen.size)
        assertEquals(base.copy(sim = SimPath.TX), c.confirm())
    }

    @Test fun microphoneTrialAndCancelledCallsNeverRunPortComparisons() {
        val c = CallAudioCalibration()
        c.arm("receiver", micTrial = true, compare = true)
        c.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC), true, true), testPorts = true)
        assertEquals(SimPath.SYSTEM, c.route?.sim)
        c.advance()
        assertNull(c.route)
        c.arm("receiver")
        c.bind("call", listOf(base), testPorts = true)
        c.advance()
        assertEquals(SimPath.RX, c.route?.sim)
        c.cancel()
        assertNull(c.route)
        assertFalse(c.running)
    }

    @Test fun reportAndLegacyPayloadAllowlist() {
        val prefix = "attempt=1 stage=ended route=normal voiced_ms=0 received_ms=0 sim_path="
        assertEquals("rx", AudioDiagnostics.attempt(prefix + "rx")?.get("sim_path"))
        assertNull(AudioDiagnostics.attempt(prefix + "device")?.get("sim_path"))
        assertTrue("sim_path" in AudioDiagnostics.extendedFields)
    }

    @Test fun portRatesFavorReportedFormatsWithoutLosingFallbacks() {
        assertEquals(listOf(16000, 48000, 8000), TelephonyPcm.portRates(null))
        assertEquals(listOf(48000, 16000, 8000), TelephonyPcm.portRates(intArrayOf(48000, 44100)))
        assertEquals(listOf(16000, 8000, 48000), TelephonyPcm.portRates(intArrayOf(8000, 16000)))
    }

    @Test fun savedPortFailureUsesSystemBeforeChangingAutomaticModeAndPreservesManualMode() {
        for (auto in listOf(false, true)) {
            val original = CallAudioRoute("call", normal = true, canSwitch = auto, canRemember = false)
            val system = checkNotNull(original.afterFailure(SimPath.BOTH))
            assertTrue(system.normal && system.useSystem)
            val other = system.afterFailure(SimPath.SYSTEM)
            if (auto) {
                assertFalse(checkNotNull(other).normal)
                assertNull(other.afterFailure(SimPath.SYSTEM))
            } else assertNull(other)
        }
    }
}
