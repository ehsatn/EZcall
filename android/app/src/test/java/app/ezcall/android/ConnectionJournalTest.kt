package app.ezcall.android

import app.ezcall.android.ConnectionJournal.Code
import app.ezcall.android.ConnectionJournal.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionJournalTest {
    @Test fun modemAndBluetoothDiagnosticsStayInSavedFiles() {
        val base = "attempt=1 stage=route_lost route=normal received_ms=300 voiced_ms=0"
        val fields = "root_process=true port_permission=true rx_ports=1 tx_ports=2 input_type=18 " +
            "capture_silenced=false rx_matched=true tx_matched=false end_mode=2 tx_input_peak_rms=185"
        val local = checkNotNull(AudioDiagnostics.attempt("$base $fields"))
        assertEquals(2, local["tx_ports"])
        assertEquals(false, local["tx_matched"])
        assertEquals(AudioDiagnostics.attempt(base), AudioDiagnostics.forUpload(local))
        assertNull(AudioDiagnostics.attempt("$base input_type=phone"))
        assertNull(AudioDiagnostics.attempt("$base rx_ports=-1"))
        assertNull(AudioDiagnostics.attempt("$base capture_silenced=unrecognized"))
        val entries = listOf(Entry(10, Code.BLE_DROPPED, "Incoming frame failed: IOException"),
            Entry(11, Code.BLE_LINK_ENDED, "Outgoing frame failed: private"))
        val saved = ConnectionJournal.reportEvents(entries, 0, localFile = true)
        assertEquals(listOf("in", "out"), saved.map { it["frame_direction"] })
        assertEquals(listOf("io", "other"), saved.map { it["frame_error"] })
        assertTrue(ConnectionJournal.reportEvents(entries, 0).none { "frame_error" in it || "frame_direction" in it })
    }

    @Test fun callDirectionIsOnlyInLocalAttemptDetails() {
        val entries = listOf("in", "out", "private").map {
            Entry(12, Code.AUDIO_ATTEMPT, "route=normal, guided=false, attempt=4, selection=manual_normal, call_dir=$it")
        }
        val local = ConnectionJournal.reportEvents(entries, 10, localFile = true)
        assertEquals(listOf("in", "out", null), local.map { it["call_direction"] })
        assertEquals(listOf(null, null, null), ConnectionJournal.reportEvents(entries, 10).map { it["call_direction"] })
    }

    @Test fun liveTestActionsAndLevelsKeepOnlyFixedValues() {
        val event = ConnectionJournal.reportEvents(listOf(Entry(10, Code.LIVE_TEST_ACTION,
            "attempt=7, action=next, media=gatt, extra=private")), 5).single()
        assertEquals(mapOf("code" to "LIVE_TEST_ACTION", "elapsed_ms" to 5L, "attempt" to 7,
            "action" to "next", "media" to "gatt"), event)
        val detail = "attempt=7 route=normal stage=ended received_ms=1000 voiced_ms=500"
        val levels = AudioDiagnostics.localLevels.joinToString(" ") { "$it=123" }
        val local = AudioDiagnostics.attempt("$detail $levels")!!
        assertEquals(123, local["rx_sent_peak_rms"])
        assertEquals(AudioDiagnostics.attempt(detail), local - AudioDiagnostics.localLevels)
        assertNull(AudioDiagnostics.attempt("$detail tx_output_peak_rms=32769"))
    }

    @Test fun cellularEndExportsOnlyNumericCauseAndReceiverRequest() {
        val events = ConnectionJournal.reportEvents(listOf(
            Entry(10, Code.RECEIVER_END_REQUEST),
            Entry(12, Code.CELLULAR_ENDED, "disconnect_code=1, reason=private"),
            Entry(13, Code.CELLULAR_ENDED, "disconnect_code=private")), 10)
        assertEquals("RECEIVER_END_REQUEST", events.first()["code"])
        assertEquals(mapOf("code" to "CELLULAR_ENDED", "elapsed_ms" to 2L, "disconnect_code" to 1), events[1])
        assertNull(events[2]["disconnect_code"])
    }

    @Test fun handshakeAndAudioStallsExportOnlyFixedFields() {
        val events = ConnectionJournal.reportEvents(listOf(
            Entry(10, Code.BLE_HANDSHAKE_TIMEOUT, "subscribed=true, hello=false, name=private"),
            Entry(11, Code.BLE_HANDSHAKE_TIMEOUT, "subscribed=private, hello=unknown")), 10)
        assertEquals(true, events[0]["subscribed"])
        assertEquals(false, events[0]["hello"])
        assertNull(events[0]["name"])
        assertEquals(setOf("elapsed_ms", "code"), events[1].keys)
        val prefix = "attempt=1 stage=inject_stalled route=normal voiced_ms=10 received_ms=10 stall="
        assertEquals("write_zero", AudioDiagnostics.attempt(prefix + "write_zero")?.get("stall"))
        assertNull(AudioDiagnostics.attempt(prefix + "private"))
    }

    @Test fun internetAudioDoesNotClaimBluetoothDelivery() {
        val path = ConnectionJournal.audioPath(CallMedia.GATT, true, "gatt_completed")
        assertEquals("path=internet, media=webrtc, stage=webrtc_queued", path)
        assertEquals("path=internet, media=webrtc, stage=authenticated",
            ConnectionJournal.audioPath(CallMedia.GATT, true, "authenticated"))
        assertEquals("path=bluetooth, media=gatt, stage=gatt_completed",
            ConnectionJournal.audioPath(CallMedia.GATT, false, "gatt_completed"))
        assertEquals("path=wifi, media=wifi, stage=udp_submitted",
            ConnectionJournal.audioPath(CallMedia.WIFI, false, "udp_submitted"))
        val report = ConnectionJournal.reportEvents(listOf(
            Entry(10, Code.AUDIO_TRANSPORT, "$path, direction=downlink_sent, attempt=1")), 10).single()
        assertNull(report["path"])
        assertNull(report["media"])
        assertEquals("downlink_sent", report["direction"])
    }

    @Test fun channelCloseAndHandoverOnlyExportKnownLabels() {
        val events = ConnectionJournal.reportEvents(listOf(
            Entry(456000, Code.AUDIO_TRANSPORT, "path=bluetooth, media=coc, source=peer, coc_close=write_timeout"),
            Entry(456010, Code.AUDIO_TRANSPORT, "media=gatt, fallback=true, handover=confirmed, attempt=5"),
            Entry(456020, Code.AUDIO_TRANSPORT, "source=private, coc_close=raw, handover=arbitrary")
        ), since = 456000)
        assertEquals("write_timeout", events[0]["coc_close"])
        assertEquals("peer", events[0]["source"])
        assertEquals("confirmed", events[1]["handover"])
        assertEquals(setOf("code", "elapsed_ms"), events[2].keys)
    }

    @Test fun audioFailureRetainsAttemptAfterLongMessageWithoutExportingTheMessage() {
        val failure = Entry(10, Code.AUDIO_FAILED, "a".repeat(160) + ", attempt=4, routeFailed=true, route=redirect")
        val stored = requireNotNull(ConnectionJournal.decode(ConnectionJournal.encode(failure)))
        assertEquals(mapOf("code" to "AUDIO_FAILED", "elapsed_ms" to 0L, "attempt" to 4, "route_failed" to true,
            "route" to "redirect"), ConnectionJournal.reportEvents(listOf(stored), 10).single())
    }

    @Test fun comparisonKeepsSuccessAcrossStopAndOnlyExportsKnownRouteEvidence() {
        val common = "diagnostic_id=10000000-0000-4000-8000-000000000001, attempt=2, mode=redirect, " +
            "media=coc, active_mode=redirect, downlink_played=true, uplink_reached=true, state="
        val result = ConnectionJournal.reportCalibration(listOf(
            Entry(10, Code.AUDIO_CALIBRATION, common + "passed"),
            Entry(20, Code.AUDIO_CALIBRATION, common + "ended")))
        assertEquals("passed", result.single()["state"])
        val events = ConnectionJournal.reportEvents(listOf(
            Entry(10, Code.AUDIO_ATTEMPT, "selection=manual_redirect, media=gatt"),
            Entry(20, Code.UPLINK_CHECK, "result=REACHED, direct=NONE"),
            Entry(30, Code.UPLINK_CHECK, "direct=raw, media=private")), 10)
        assertEquals("manual_redirect", events[0]["selection"])
        assertEquals("none", events[1]["direct"])
        assertEquals(setOf("code", "elapsed_ms"), events[2].keys)
    }

    @Test fun encodesAndDecodesEntries() {
        val entry = Entry(1_700_000_000_000, Code.BLE_DROPPED, "Gatt closed by stack, status=8")
        assertEquals(entry, ConnectionJournal.decode(ConnectionJournal.encode(entry)))
        assertNull(ConnectionJournal.decode("not a line"))
        assertNull(ConnectionJournal.decode("12\tNO_SUCH_CODE\tx"))
    }

    @Test fun cleanKeepsShortPlainDetails() {
        assertEquals("route=normal, downlink=40ms", ConnectionJournal.clean("route=normal, downlink=40ms"))
        assertEquals("tabnewline", ConnectionJournal.clean("tab\tnew\nline"))
        assertEquals(96, ConnectionJournal.clean("x".repeat(200)).length)
    }

    @Test fun summarizesDropsAgainstConnectedTime() {
        val hour = 3_600_000L
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.RELAY_START),
            Entry(0, Code.BLE_AUTHENTICATED),
            Entry(hour, Code.BLE_DROPPED, "Gatt closed by stack, status=8"),
            Entry(hour + 1_000, Code.BLE_HANDSHAKE_TIMEOUT),
            Entry(hour + 2_000, Code.BLE_AUTHENTICATED),
            Entry(2 * hour + 2_000, Code.BLE_DROPPED, "Gatt closed by stack, status=19"),
            Entry(2 * hour + 3_000, Code.RELAY_UNCLEAN_RESTART, "process ended"),
            Entry(2 * hour + 4_000, Code.RELAY_UNCLEAN_RESTART, "after reboot")
        ))
        assertEquals(2, summary.drops)
        assertEquals(2 * hour, summary.connectedMs)
        assertEquals(1.0, summary.dropsPerHour!!, 0.001)
        assertEquals(1, summary.handshakeTimeouts)
        assertEquals(1, summary.uncleanRestarts)
        assertEquals(1, summary.reboots)
        assertEquals(listOf("Gatt closed by stack" to 2), summary.dropReasons)
    }

    @Test fun keepsConnectedTimeWhileAnyReceiverStaysLinked() {
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.BLE_AUTHENTICATED),
            Entry(1_000, Code.BLE_AUTHENTICATED),
            Entry(2_000, Code.BLE_DROPPED, "Bluetooth link lost"),
            Entry(120_000, Code.BLE_SERVER_RESTART, "Reconnecting Bluetooth.")
        ))
        assertEquals(120_000, summary.connectedMs)
        assertEquals(1, summary.serverRestarts)
    }

    @Test fun countsAudioOutcomes() {
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.AUDIO_OFFERED), Entry(1, Code.AUDIO_FAILED, "Android route failed, routeFailed=true"),
            Entry(2, Code.AUDIO_ROUTE_SWITCH, "to=normal"), Entry(3, Code.AUDIO_OFFERED), Entry(4, Code.AUDIO_ACTIVE)
        ))
        assertEquals(2, summary.audioOffered)
        assertEquals(1, summary.audioActive)
        assertEquals(1, summary.routeSwitches)
        assertEquals(listOf("Android route failed" to 1), summary.audioFailures)
        assertNull(summary.dropsPerHour)
    }

    @Test fun exportsOnlyStructuredEvidenceForDropsAndAudio() {
        val entries = listOf(
            Entry(5_000, Code.BLE_DROPPED, "Gatt closed by stack, status=8, screen_on=false, relay_running=true"),
            Entry(5_080, Code.BLE_LINK_ENDED, "Incoming frame failed: local-only details"),
            Entry(5_120, Code.AUDIO_TRANSPORT, "route=normal, path=bluetooth, direction=downlink_sent, " +
                "media=coc, stage=coc_write_completed, fallback=true"),
            Entry(5_100, Code.AUDIO_GUIDED_RESULT, "route=REDIRECT, guided=true, result=RECEIVER_ONLY")
        )
        val transportEntry = entries[2]
        assertEquals(transportEntry, ConnectionJournal.decode(ConnectionJournal.encode(transportEntry)))
        val events = ConnectionJournal.reportEvents(entries, since = 5_000)
        assertEquals(listOf(
            mapOf("code" to "BLE_DROPPED", "elapsed_ms" to 0L, "reason" to "stack_disconnected",
                "source" to "stack", "status" to 8, "screen_on" to false, "relay_running" to true),
            mapOf("code" to "BLE_LINK_ENDED", "elapsed_ms" to 80L, "reason" to "frame_failed", "source" to "sender"),
            mapOf("code" to "AUDIO_TRANSPORT", "elapsed_ms" to 120L, "route" to "normal", "path" to "bluetooth",
                "direction" to "downlink_sent", "fallback" to true, "media" to "coc"),
            mapOf("code" to "AUDIO_GUIDED_RESULT", "elapsed_ms" to 120L, "route" to "redirect", "guided" to true,
                "result" to "receiver_only")
        ), events)
        assertEquals(1, ConnectionJournal.summarize(entries).drops)
    }

    @Test fun retainsBoundedAudioSummariesWithoutRawDetails() {
        val detail = AudioDiagnostics.encode("attempt" to 4, "trial" to 2, "stage" to "inject",
            "route" to "normal", "active_route" to "normal", "duration_ms" to 5_000,
            "received_ms" to 800, "voiced_ms" to 500, "written_receiver_bytes" to 76_800L,
            "write_error" to -6, "microphone_muted" to true,
            "playback" to "muted", "rx_hz" to 16_000, "tx_hz" to 8_000)
        val entries = (1..9).map { Entry(5_000 + it.toLong(), Code.AUDIO_EVIDENCE, detail) } +
            Entry(5_010, Code.AUDIO_EVIDENCE, "$detail audio=private")
        val persisted = entries.mapNotNull { ConnectionJournal.decode(ConnectionJournal.encode(it)) }
        val reports = ConnectionJournal.reportAudioAttempts(persisted, 5_000)
        assertEquals(8, reports.size)
        assertEquals(2L, reports.first()["elapsed_ms"])
        assertEquals(4, reports.last()["attempt"])
        assertEquals(500, reports.last()["voiced_ms"])
        assertEquals(76_800L, reports.last()["written_receiver_bytes"])
        assertEquals(-6, reports.last()["write_error"])
        assertEquals(true, reports.last()["microphone_muted"])
        assertEquals("muted", reports.last()["playback"])
        assertEquals(16_000, reports.last()["rx_hz"])
        assertEquals(8_000, reports.last()["tx_hz"])
        val extra = " direct=none handset_method=mute uplink_check=reached mic_trial=false" +
            " telephony_rx=true telephony_tx=true interceptable=true"
        assertEquals("none", AudioDiagnostics.attempt(detail + extra)?.get("direct"))
        assertEquals(260, AudioDiagnostics.attempt("$detail downlink_voiced_ms=260")?.get("downlink_voiced_ms"))
        assertNull(AudioDiagnostics.attempt("$detail downlink_voiced_ms=-1"))
        assertNull(AudioDiagnostics.attempt("$detail direct=raw"))
        assertNull(AudioDiagnostics.attempt("$detail handset_method=private"))
        assertNull(AudioDiagnostics.attempt("$detail uplink_check=false"))
        val digital = "$detail$extra tap_hz=16000 tap_state=matched tap_score=8 reply_score=0"
        assertEquals(8, AudioDiagnostics.attempt(digital)?.get("tap_score"))
        assertNull(AudioDiagnostics.attempt("$detail tap_state=private"))
        assertNull(AudioDiagnostics.attempt("$detail reply_score=10"))
        assertNull(AudioDiagnostics.attempt(detail.replace("playback=muted", "playback=private")))
        assertNull(AudioDiagnostics.attempt(detail.replace("tx_hz=8000", "tx_hz=8888")))
        assertNull(AudioDiagnostics.attempt("$detail attempt=5"))
        assertNull(AudioDiagnostics.attempt(detail.replace("voiced_ms=500", "voiced_ms=900")))
    }

    @Test fun exportsOnlyKnownComponentFields() {
        val prefix = AudioDiagnostics.COMPONENT_PREFIX
        val detail = "identity=shell bridge=44 telephony_tx=true call_audio_interception=false"
        assertEquals(mapOf("identity" to "shell", "bridge" to 44, "telephony_tx" to true,
            "call_audio_interception" to false), AudioDiagnostics.component("header\n$prefix$detail\nraw log"))
        assertNull(AudioDiagnostics.component("$prefix$detail uid=2000"))
        assertNull(AudioDiagnostics.component("older helper diagnostic"))
    }
}
