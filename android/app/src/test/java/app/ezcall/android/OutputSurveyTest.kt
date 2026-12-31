package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class OutputSurveyTest {
    @Test fun mixerKeepsModemSelectorsAndNoRawNames() {
        val text = """m 0 42 Speech_MD1_UL_Switch 1 -
            |m 0 51 PCM_2_MUX e I2S_3_Modem
            |m 0 54 BT_SCO_Playback 0 -
            |m 0 55 SecretPersonalName 1 -
            |s 0 ok
            |s 1 denied
            |done""".trimMargin()
        val mixer = OutputSurvey.controls("ok", text)
        assertTrue(mixer.contains("c0.n42.speech.md1.ul.switch.on"))
        assertTrue(mixer.contains("c0.n51.pcm.mux.selected.i2s.modem"))
        assertTrue(mixer.contains("c0.n54.bt.sco.playback.off"))
        assertTrue(mixer.contains("c1.denied"))
        assertFalse(mixer.contains("SecretPersonalName", ignoreCase = true))
        assertNotNull(OutputSurvey.decode("phase:redirect/mixer:$mixer"))
        assertEquals("unavailable,n0", OutputSurvey.controls("ok", "done"))
        assertEquals("timeout,n0", OutputSurvey.controls("timeout", ""))
    }

    @Test fun onlyPlaybackDevicesAndStatesAreExposed() {
        val value = OutputSurvey.playback("""
            00-03: Audio_DL1 : private-text : playback 1 : capture 1
            00-04: Voice_UL : test : capture 1
            01-07: MD2_Voice : SIM : playback 1
        """.trimIndent()) { c, d -> if (c == 1 && d == 7) "running" else "closed" }
        assertEquals("c1.p7.running.md2.voice,c0.p3.closed.dl1", value)
    }

    @Test fun outputMentionsRemainDistinctFromLiveRoutes() {
        val dump = OutputSurvey.dump("ok", """
            Audio HAL dump
            Device: AUDIO_DEVICE_OUT_TELEPHONY_TX address: sensitive
            Output device(s): 0x00000002
            package: secret.client 0987654321
        """.trimIndent())
        assertTrue(dump.contains("telephony.tx"))
        assertTrue(dump.contains("x00000002"))
        assertFalse(dump.contains("sensitive"))
        assertFalse(dump.contains("0987654321"))
        assertEquals("denied", OutputSurvey.dump("denied", "AUDIO_DEVICE_OUT_TELEPHONY_TX"))
        val detail = AudioDiagnostics.encode("attempt" to 4, "stage" to "uplink_open", "route" to "normal",
            "received_ms" to 0, "voiced_ms" to 0, "a32_tx" to "before:0:0:0:0:0:0",
            "output_survey" to "phase:playing/public:t1,t2/raw:x1,x2/patches:mix.x2/pcm:unavailable/flinger:$dump")
        val line = ConnectionJournal.Entry(100L, ConnectionJournal.Code.AUDIO_EVIDENCE, detail)
        val entry = ConnectionJournal.decode(ConnectionJournal.encode(line))!!
        val report = ConnectionJournal.reportAudioAttempts(listOf(entry), 0L).single()
        val survey = report["output_survey"] as Map<*, *>
        assertEquals(listOf("mix.x2"), survey["patches"])
        val cloud = AudioDiagnostics.forUpload(report)
        assertFalse("output_survey" in cloud || "a32_tx" in cloud)
        assertTrue("stage" in cloud)
    }

    @Test fun boundedControlsKeepVoiceRoutesFirstAndRejectInvalidInput() {
        val lines = (1..1000).joinToString("\n") { "m 0 $it Speaker_Switch 1 -" }
        val value = OutputSurvey.controls("ok", lines + "\nm 0 1001 Voice_TX 1 -\ns 0 ok\ndone")
        assertTrue(value.length <= 1600 && value.endsWith("limit"))
        assertTrue(value.contains("n1001.voice.tx.on"))
        assertNotNull(OutputSurvey.decode("phase:before/mixer:$value"))
        for (invalid in listOf("phase:before/public:private", "phase:playing/phone:n11",
            "phase:before/pcm:123456789", "phase:playing/phase:before", "phase:before/raw:x123456789")) {
            assertNull(OutputSurvey.decode(invalid))
        }
    }
}
