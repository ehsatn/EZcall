package app.ezcall.android

import app.ezcall.android.DeviceProfile.Support
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {
    @Test fun reportNameStartsWithASafeModelAndSeparatesRepeatedReports() {
        val time = java.time.LocalDateTime.of(2026, 12, 30, 8, 1, 2)
        assertEquals("SM-A315F-EZcall-20261230-080102.json", DeviceProfile.reportFileName("SM-A315F", time))
        assertEquals("Redmi-Note-9-Pro-EZcall-20261230-080103.json",
            DeviceProfile.reportFileName("../Redmi Note 9 Pro", time.plusSeconds(1)))
        assertEquals("Android-EZcall-20261230-080102.json", DeviceProfile.reportFileName(".../", time))
    }

    @Test fun previousServerKeepsTheOriginalSetupAndAttemptWithoutNewRecoveryFields() {
        val events = listOf(mapOf("code" to "BLE_HANDSHAKE_TIMEOUT", "elapsed_ms" to 3, "subscribed" to true, "hello" to false))
        val attempts = listOf(mapOf("attempt" to 1, "stage" to "inject_stalled", "stall" to "write_zero", "rx_hz" to 16000))
        val report = mapOf("audio_setup" to mapOf("state" to "live", "last_shizuku_issue" to "bind_timeout"),
            "event_details" to events, "audio_attempts" to attempts)
        val payload = DeviceProfile.payload(report, events, emptyList(), attempts)
        val previous = checkNotNull(payload.previous)().decodeToString()
        val legacy = payload.legacy().decodeToString()
        for (field in listOf("last_shizuku_issue", "write_zero", "subscribed", "hello")) {
            assertTrue(field in payload.current.decodeToString())
            assertTrue(field !in previous && field !in legacy)
        }
        assertTrue("audio_setup" in previous && "rx_hz" in previous && "inject_stalled" in previous)
        assertTrue("audio_setup" !in legacy && "rx_hz" !in legacy)
    }

    @Test fun shizukuFailuresDoNotIncludeExceptionText() {
        assertEquals(AudioSetupDiagnostics.ShizukuIssue.BIND_TIMEOUT,
            AudioSetupDiagnostics.launchIssue(java.util.concurrent.TimeoutException()))
        assertEquals(AudioSetupDiagnostics.ShizukuIssue.DENIED, AudioSetupDiagnostics.launchIssue(SecurityException()))
        assertEquals(AudioSetupDiagnostics.ShizukuIssue.COMPONENT_NOT_READY,
            AudioSetupDiagnostics.launchIssue(CallAudio.Setup.ComponentNotReady()))
        assertEquals(AudioSetupDiagnostics.ShizukuIssue.LAUNCH_FAILED, AudioSetupDiagnostics.launchIssue(Exception("private")))
    }

    @Test fun reportSchemaFallbackPreservesOriginalDiagnosticsWithoutNewFields() {
        val audio = listOf(mapOf("code" to "AUDIO_ATTEMPT", "elapsed_ms" to 0, "selection" to "manual_redirect",
            "media" to "coc", "direct" to "none"),
            mapOf("code" to "AUDIO_TRANSPORT", "elapsed_ms" to 10, "coc_close" to "read", "source" to "sender"),
            mapOf("code" to "AUDIO_TRANSPORT", "elapsed_ms" to 20, "handover" to "restart"))
        val attempts = listOf(mapOf("attempt" to 1, "direct" to "none", "handset_method" to "mute",
            "interceptable" to true, "mic_trial" to false, "rx_hz" to 48000, "playback" to "muted",
            "telephony_tx" to false, "uplink_check" to "reached"))
        val report = mapOf("schema" to 1, "audio_setup" to mapOf("state" to "live"), "audio_details" to audio,
            "event_details" to audio, "audio_attempts" to attempts, "audio_component" to mapOf("telephony_tx" to true))
        val payload = DeviceProfile.payload(report, audio, audio, attempts)
        assertNull(payload.previous)
        assertEquals(DeviceProfile.json(report), payload.current.decodeToString())
        val old = payload.legacy().decodeToString()
        assertTrue("coc_close" !in old && "handover" !in old)
        assertTrue("manual_redirect" !in old && "audio_setup" !in old && "media" !in old && "direct" !in old)
        assertTrue(old.contains("\"audio_attempts\":[{\"attempt\":1}]"))
        assertTrue(old.contains("\"audio_component\":{\"telephony_tx\":true}"))
    }

    @Test fun cacheAndWirelessErrorsAreBounded() {
        assertTrue(AudioSetupDiagnostics.fresh(0, true))
        assertTrue(!AudioSetupDiagnostics.fresh(-1, true))
        assertTrue(!AudioSetupDiagnostics.fresh(86_400_000, true))
        assertTrue(!AudioSetupDiagnostics.fresh(1, false))
        assertEquals(AudioSetupDiagnostics.Failure.PORT_NOT_FOUND, AudioSetupDiagnostics.classify(LocalAdb.PortNotFound()))
        assertEquals(AudioSetupDiagnostics.Failure.IDENTITY_UNVERIFIED, AudioSetupDiagnostics.classify(AdbIdentity.Unverified()))
        assertEquals(AudioSetupDiagnostics.Failure.OTHER, AudioSetupDiagnostics.classify(Exception("private data")))
        assertEquals("unknown", DeviceProfile.buildLabel(" "))
        assertEquals(64, DeviceProfile.buildLabel("a".repeat(90)).length)
        assertEquals("OEM_1_", DeviceProfile.buildLabel("OEM#1\n"))
    }

    @Test fun largeReceiverAttachmentsKeepRecentAudioWithinTheServerLimit() {
        val attempts = (1..8).map { mapOf("attempt" to it, "fixture" to "x".repeat(700)) }
        val report = mapOf("audio_attempts" to attempts, "receiver_reports" to List(2) { "r".repeat(7100) },
            "connection_test" to "c".repeat(4000), "audio_tests" to List(6) { "t".repeat(220) })
        val result = DeviceProfile.encodeCloudReport(report, emptyList(), emptyList())
        assertTrue(result.size <= 16 * 1024)
        assertTrue(result.decodeToString().contains("\"attempt\":8"))
        assertTrue(result.decodeToString().contains("\"receiver_reports\""))
    }

    @Test fun relaySupportNeedsBluetoothOnToJudgeAdvertising() {
        assertEquals(Support.UNSUPPORTED, DeviceProfile.relaySupport(false, null, null).support)
        assertEquals(Support.UNKNOWN, DeviceProfile.relaySupport(true, false, null).support)
        assertEquals(Support.UNSUPPORTED, DeviceProfile.relaySupport(true, true, false).support)
        assertEquals(Support.READY, DeviceProfile.relaySupport(true, true, true).support)
    }

    @Test fun recorderSetupKeepsRealDiagnosticState() {
        val paired = mapOf("state" to "unreachable", "wireless_paired" to true)
        val local = DeviceProfile.audioSetupForReport(paired, localFile = true, sdk = 31)
        assertEquals("unreachable", local["state"])
        assertEquals("unsupported_android", DeviceProfile.audioSetupForReport(paired, true, 29)["state"])
        assertEquals(true, local["wireless_paired"])
        assertEquals(paired, DeviceProfile.audioSetupForReport(paired, localFile = false, sdk = 31))
        assertEquals(paired, DeviceProfile.audioSetupForReport(paired, localFile = true, sdk = 33))
    }

    @Test fun callAudioSupportSeparatesFirmwareLimitsFromSetup() {
        assertEquals(Support.UNSUPPORTED, DeviceProfile.callAudioSupport(36, false, "ROOT", true).support)
        assertEquals(Support.UNKNOWN, DeviceProfile.callAudioSupport(32, true, "ROOT", null).support)
        assertEquals(Support.UNKNOWN, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", false).support)
        assertEquals(Support.NEEDS_SETUP, DeviceProfile.callAudioSupport(34, true, null, null).support)
        assertEquals(Support.NEEDS_SETUP, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", null).support)
        assertEquals(Support.READY, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", true).support)
    }

    @Test fun listsBackgroundRisks() {
        assertEquals(emptyList<String>(), DeviceProfile.backgroundRisks(true, false, 10, false, true))
        val risks = DeviceProfile.backgroundRisks(false, true, 45, true, false)
        assertEquals(5, risks.size)
        assertTrue(risks.first().startsWith("battery optimization"))
    }

    @Test fun readsInterceptableFromComponentDiagnostics() {
        assertEquals(true, DeviceProfile.interceptable("Device: x\nInterceptable: true mode=0 telephony tx=true rx=true"))
        assertEquals(false, DeviceProfile.interceptable("Interceptable: false mode=0"))
        assertNull(DeviceProfile.interceptable(null))
        assertNull(DeviceProfile.interceptable("no component line"))
        assertNull(DeviceProfile.interceptable("Interceptable: null mode=2 telephony tx=false rx=true"))
    }

    @Test fun namesExitReasons() {
        assertEquals("low_memory", DeviceProfile.exitReason(3))
        assertEquals("user_requested", DeviceProfile.exitReason(10))
        assertEquals("package_updated", DeviceProfile.exitReason(16))
        assertEquals("reason_99", DeviceProfile.exitReason(99))
    }

    @Test fun writesJson() {
        val json = DeviceProfile.json(linkedMapOf(
            "text" to "a\"b\\c\nd", "n" to 3, "ok" to true, "none" to null,
            "list" to listOf(1L, "x"), "nested" to mapOf("k" to "v")
        ))
        assertEquals("""{"text":"a\"b\\c\nd","n":3,"ok":true,"none":null,"list":[1,"x"],"nested":{"k":"v"}}""", json)
    }

    @Test fun oversizedReportsKeepAudioAttemptsAndTrimOlderEvents() {
        val audio = List(40) { index -> mapOf("code" to "AUDIO_TRANSPORT", "elapsed_ms" to index,
            "attempt" to 10, "path" to "bluetooth", "route" to "redirect", "direction" to "uplink_received") }
        val events = List(40) { index -> mapOf("code" to "BLE_DROPPED", "elapsed_ms" to index,
            "reason" to "gatt_indication_timeout", "source" to "sender", "status" to 100,
            "screen_on" to true, "relay_running" to true) }
        val attempts = List(8) { index -> mapOf("attempt" to index + 1, "elapsed_ms" to index,
            "stage" to "capture_stalled", "route" to "redirect", "active_route" to "redirect",
            "duration_ms" to Int.MAX_VALUE, "received_ms" to Int.MAX_VALUE, "voiced_ms" to Int.MAX_VALUE,
            "missing_ms" to Int.MAX_VALUE, "downlink_ms" to Int.MAX_VALUE, "written_receiver_bytes" to 1_000_000_000_000L,
            "overflow_frames" to Int.MAX_VALUE, "expired_frames" to Int.MAX_VALUE, "output_type" to 18,
            "first_pcm_ms" to Int.MAX_VALUE, "underruns" to Int.MAX_VALUE, "microphone_muted" to true,
            "mute_requested" to true, "trial" to index, "read_error" to -6) }
        val device = listOf("manufacturer", "brand", "model", "device", "incremental", "release", "security_patch", "soc")
            .associateWith { "گوشی".repeat(32) }
        val report = mapOf("profile" to mapOf("device" to device), "event_details" to events,
            "recent_events" to List(40) { "AUDIO_TRANSPORT" }, "audio_details" to audio, "audio_attempts" to attempts)
        assertTrue(DeviceProfile.json(report).toByteArray().size > 16 * 1024)
        val result = DeviceProfile.encodeCloudReport(report, events, audio)
        assertTrue(result.size <= 16 * 1024)
        assertTrue(result.decodeToString().contains("\"audio_attempts\":${DeviceProfile.json(attempts)}"))
        assertTrue(result.decodeToString().contains("\"audio_details\":${DeviceProfile.json(audio)}"))
    }
}
