package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class A32CallAudioTest {
    @Test fun txGraphAndPerRateResultsSurviveLocalJournalOnly() {
        val trace = A32TxTrace()
        trace.snapshot("before") { A32TxTrace.Snapshot(0, 0, 1, 1, 0, 1) }
        trace.snapshot("before") { error("must not replace initial evidence") }
        trace.snapshot("capture") { throw SecurityException("restricted") }
        trace.snapshot("redirect") { A32TxTrace.Snapshot(0, 1, 1) }
        trace.snapshot("playing") { A32TxTrace.Snapshot(1, 1, 1, 1, 1, 0) }
        trace.snapshot("end") { A32TxTrace.Snapshot(0, 0) }
        for (rate in listOf(16000, 8000, 48000)) {
            trace.trial(false, rate, 1, 1, false, 1, "wrong")
            trace.trial(true, rate, 0, null, null, 2, "wrong", 0, 0)
        }
        trace.trial(true, 48000, 0, 0, true, 18, "matched", 1, 1)
        val detail = AudioDiagnostics.encode("attempt" to 9, "stage" to "uplink_open", "route" to "redirect",
            "received_ms" to 0, "voiced_ms" to 0, "a32_tx" to trace.encode())
        val entry = ConnectionJournal.Entry(100L, ConnectionJournal.Code.AUDIO_EVIDENCE, detail)
        val decoded = ConnectionJournal.decode(ConnectionJournal.encode(entry))!!
        assertEquals(detail, decoded.detail)
        val local = ConnectionJournal.reportAudioAttempts(listOf(decoded), 0L).single()
        val fields = local["a32_tx"] as Map<*, *>
        fun row(key: String) = fields[key] as Map<*, *>
        assertEquals(11, fields.size)
        assertEquals(0, row("before")["public_tx"])
        assertEquals(1, row("before")["native_tx"])
        assertNull(row("capture")["raw_tx"])
        assertEquals(false, row("direct16")["preferred"])
        assertEquals(2, row("policy8")["output_type"])
        assertEquals(1, row("policy48")["late_public_tx"])
        assertEquals("matched", row("policy48")["result"])
        assertFalse(DeviceProfile.json(local).contains("restricted"))
        assertFalse("a32_tx" in AudioDiagnostics.forUpload(local))
    }

    @Test fun txTraceRejectsUnrecognizedFieldsAndValues() {
        for (bad in listOf("name:0:0:1:0:0:0", "before:0:0:300:0:0:0",
            "policy16:0:0:unset:1:unknown:0:0", "direct8:0:0:yes:18:matched:0:0",
            "before:0:0:0:0:0:0,before:0:0:0:0:0:0")) assertNull(A32TxTrace.decode(bad))
    }

    @Test fun redirectRequiresRootAndFullIsolation() {
        for (uid in listOf(0, 2000, 10100)) for (sim in SimPath.entries)
            for (method in HandsetMethod.entries) for (flags in 0..7) {
                val expected = uid == 0 && flags == 3 && method == HandsetMethod.MUTE && sim == SimPath.SYSTEM
                assertEquals(expected, A32CallAudio.allowsRedirect(uid, sim, flags and 1 != 0,
                    flags and 2 != 0, method, flags and 4 != 0))
            }
        val parsed = AudioDiagnostics.attempt("attempt=1 stage=uplink_open route=redirect received_ms=0 voiced_ms=0 a32_probe=redirect_tx")!!
        assertEquals("redirect_tx", parsed["a32_probe"])
        assertFalse("a32_probe" in AudioDiagnostics.forUpload(parsed))
    }

    @Test fun restrictedToTheReportedRootedRomInNormalIsolatedMode() {
        assertTrue(A32CallAudio.matches(33, "SM-A325F", "A325FXXSCDYB2"))
        assertFalse(A32CallAudio.matches(34, "SM-A325F", "A325FXXSCDYB2"))
        assertFalse(A32CallAudio.matches(33, "SM-A325F", "A325FXXSCDYB3"))
        assertFalse(A32CallAudio.matches(33, "SM-A326B", "A325FXXSCDYB2"))
        for (sim in SimPath.entries) for (uid in listOf(0, 2000, 10100))
            for (method in HandsetMethod.entries) for (flags in 0..7) {
                val expected = uid == 0 && flags == 3 && method == HandsetMethod.MUTE &&
                    sim in listOf(SimPath.RX, SimPath.CALL_RX)
                assertEquals(expected, A32CallAudio.allows(uid, sim, flags and 1 != 0,
                    flags and 2 != 0, method, flags and 4 != 0))
            }
    }

    @Test fun missingTxAllowsOnlyAProbeAndNeverAuthorizesSpeech() {
        assertTrue(Samsung13Recorder.canProbe(true, 1, 0, true))
        assertTrue(Samsung13Recorder.canProbe(true, 1, 1, true))
        assertFalse(Samsung13Recorder.canProbe(false, 1, 0, true))
        assertFalse(Samsung13Recorder.canProbe(true, 1, 0, false))
        for (bad in listOf(null, 2)) {
            assertFalse(Samsung13Recorder.canProbe(true, bad, 0, true))
            assertFalse(Samsung13Recorder.canProbe(true, 1, bad, true))
        }
        for (path in listOf(SimPath.RX, SimPath.CALL_RX)) {
            assertFalse(path.acceptsOutput(0, null, null, false))
            assertFalse(path.acceptsOutput(1, null, 2, false))
            assertFalse(path.matchesPort(2, 3, true))
            assertTrue(path.matchesPort(2, 2, true))
        }
    }

    @Test fun calibrationTriesRootBeforeUnavailableSystemAndSavesTheConfirmedRoute() {
        val test = CallAudioCalibration()
        val base = CallAudioCalibration.Route(true, CallMedia.COC)
        for (live in listOf(true, false)) {
            test.arm("receiver", liveConversation = live, guidedNumber = !live)
            test.bind("call", listOf(base), autoMinimum = true, samsungRecorder = true)
            assertEquals(base.copy(method = HandsetMethod.MUTE, sim = SimPath.RX), test.route)
            test.advance()
            if (live) {
                test.active("call", 0, attempt = 2, readiness = 1)
                val saved = test.saveLive(test.liveStep!!)!!
                assertEquals(base.copy(method = HandsetMethod.MUTE, sim = SimPath.CALL_RX), saved)
                assertEquals(saved, CallAudioCalibration.decode(saved.encode()))
                assertEquals(SimPath.SYSTEM, saved.simFor(true, CallMedia.WIFI))
                val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true, method = saved.method, sim = saved.sim)
                assertEquals(request, AudioBridge.CallStart.decode(request.encode()))
            } else assertEquals(base, test.route)
        }
        test.arm("receiver", guidedNumber = true)
        test.bind("call", listOf(base), autoMinimum = true)
        assertEquals(base, test.route)
    }

    @Test fun probeEvidenceStaysLocal() {
        val prefix = "attempt=1 stage=uplink_open route=normal received_ms=0 voiced_ms=0 a32_probe="
        val parsed = AudioDiagnostics.attempt(prefix + "wrong_output")!!
        assertEquals("wrong_output", parsed["a32_probe"])
        assertFalse("a32_probe" in AudioDiagnostics.forUpload(parsed))
        assertNull(AudioDiagnostics.attempt(prefix + "ignored"))
    }
}
