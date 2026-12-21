package app.ezcall.receiver

import app.ezcall.android.HotspotCredentials
import app.ezcall.android.HotspotOffer
import app.ezcall.android.HotspotOfferState
import app.ezcall.android.HotspotPolicy
import app.ezcall.android.HotspotReport
import app.ezcall.android.LocalHotspotProtocol
import app.ezcall.android.LocalHotspotRetryTiming
import app.ezcall.android.ReceiverHotspotJoinController
import app.ezcall.android.ReceiverJoinAction
import app.ezcall.android.ReceiverJoinPhase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class ReceiverLocalHotspotTest {
    private fun creds(label: String = "a") = HotspotCredentials("EZcall-$label", "Secret-$label-12345", "wpa2")
    private fun ready(revision: Int = 1, label: String = "a", hosts: List<String> = listOf("192.168.43.1")) =
        HotspotOffer(revision, HotspotOfferState.READY, creds(label), hosts)

    @Test fun protocolRoundTripsReadyOffersAndRejectsMalformedValues() {
        val offer = ready(3, "b", listOf("192.168.43.1", "10.1.2.3"))
        val packet = offer.write(JSONObject().put("type", LocalHotspotProtocol.MESSAGE))
        val parsed = requireNotNull(HotspotOffer.read(packet))
        assertEquals(offer, parsed)
        assertFalse(parsed.toString().contains("Secret-b-12345"))
        assertFalse(parsed.toString().contains("EZcall-b"))

        val withFutureFields = JSONObject(packet.toString()).put("future_field", true)
            .put("future_object", JSONObject().put("value", 1))
        assertEquals(offer, HotspotOffer.read(withFutureFields)) // Unknown fields in the envelope are ignored.
        val nonReady = HotspotOffer(4, HotspotOfferState.STOPPED, reason = "stopped")
        assertEquals(nonReady, HotspotOffer.read(nonReady.write(JSONObject())))
        val redacted = HotspotCredentials("ssid-secret", "password-secret", "wpa2").toString()
        assertFalse(redacted.contains("ssid-secret"))
        assertFalse(redacted.contains("password-secret"))

        assertNull(HotspotOffer.read(JSONObject().put("revision", 0).put("state", "ready")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "unknown")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "x".repeat(33)).put("password", "12345678").put("security", "wpa2")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "bad\nname").put("password", "12345678").put("security", "wpa2")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "EZcall-a").put("password", "short").put("security", "wpa2")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "EZcall-a").put("password", "12345678").put("security", "open")))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "EZcall-a").put("password", "12345678").put("security", "wpa2")
            .put("hosts", JSONArray(listOf("8.8.8.8")))))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "ready")
            .put("ssid", "EZcall-a").put("password", "12345678").put("security", "wpa2")
            .put("hosts", JSONArray(listOf("192.168.1.1", "192.168.1.2", "192.168.1.3", "192.168.1.4", "192.168.1.5")))))
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "unavailable")
            .put("reason", "bad reason with spaces")))
        assertTrue(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "unavailable")
            .put("reason", "wifi_off"))!!.reason == "wifi_off")
        assertNull(HotspotOffer.read(JSONObject().put("revision", 1).put("state", "stopped")
            .put("ssid", "EZcall-a").put("password", "12345678").put("security", "wpa2")))
        val location = listOf(android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(location, ReceiverHotspotPermissions.required(29).toList())
        assertEquals(location, ReceiverHotspotPermissions.required(32).toList())
        assertEquals(listOf(android.Manifest.permission.NEARBY_WIFI_DEVICES),
            ReceiverHotspotPermissions.required(33).toList())
        assertFalse(ReceiverHotspotPermissions.locationServicesRequired(28))
        assertTrue(ReceiverHotspotPermissions.locationServicesRequired(29))
        assertTrue(ReceiverHotspotPermissions.locationServicesRequired(32))
        assertFalse(ReceiverHotspotPermissions.locationServicesRequired(33))
        assertEquals(ReceiverHotspotPermissions.Availability.PERMISSION_MISSING,
            ReceiverHotspotPermissions.availability(runtimeGranted = false, locationEnabled = false))
        assertEquals(ReceiverHotspotPermissions.Availability.LOCATION_DISABLED,
            ReceiverHotspotPermissions.availability(runtimeGranted = true, locationEnabled = false))
        assertEquals(ReceiverHotspotPermissions.Availability.READY,
            ReceiverHotspotPermissions.availability(runtimeGranted = true, locationEnabled = true))
    }

    @Test fun manifestDeclaresBothLegacyLocationPermissionsForAndroid12() {
        val manifest = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("receiver/src/main/AndroidManifest.xml"),
        ).first { it.isFile }.readText()
        assertTrue(Regex("android.permission.ACCESS_FINE_LOCATION\"\\s+android:maxSdkVersion=\"32\"").containsMatchIn(manifest))
        assertTrue(Regex("android.permission.ACCESS_COARSE_LOCATION\"\\s+android:maxSdkVersion=\"32\"").containsMatchIn(manifest))
        assertTrue(manifest.contains("android.permission.NEARBY_WIFI_DEVICES"))
    }

    @Test fun credentialsAndGeneratedValuesStayWithinWireBounds() {
        assertTrue(creds().valid)
        assertTrue(HotspotCredentials("é".repeat(16), "12345678", "wpa2").valid)
        assertFalse(HotspotCredentials("é".repeat(17), "12345678", "wpa2").valid)
        assertFalse(HotspotCredentials("name", "1234567", "wpa2").valid)
        assertTrue(HotspotCredentials("name", "12345678", "wpa2").valid)
        assertTrue(HotspotCredentials("name", "x".repeat(63), "wpa3").valid)
        assertFalse(HotspotCredentials("name", "x".repeat(64), "wpa3").valid)
        assertFalse(HotspotCredentials("name", "1234\t678", "wpa2").valid)
        val first = HotspotPolicy.generateCredentials(SecureRandom(byteArrayOf(1)))
        val second = HotspotPolicy.generateCredentials(SecureRandom(byteArrayOf(2)))
        assertTrue(first.valid)
        assertTrue(second.valid)
        assertFalse(first.ssid == second.ssid)
        assertEquals(24, first.password.length)
        assertFalse(first.toString().contains(first.password))
        assertFalse(HotspotPolicy.mayExposeCredentials(false, true, true))
        assertFalse(HotspotPolicy.mayExposeCredentials(true, false, true))
        assertFalse(HotspotPolicy.mayExposeCredentials(true, true, false))
        assertTrue(HotspotPolicy.mayExposeCredentials(true, true, true))
        assertEquals("ready", HotspotPolicy.redactForStatus(ready()))
        assertEquals("none", HotspotPolicy.redactForStatus(null))
    }

    @Test fun reportsValidateOutcomeAndRevision() {
        val report = HotspotReport(5, LocalHotspotProtocol.OUTCOME_AUTH_FAILED)
        assertEquals(report, HotspotReport.read(report.write(JSONObject())))
        assertNull(HotspotReport.read(JSONObject().put("revision", 0).put("outcome", "joined")))
        assertNull(HotspotReport.read(JSONObject().put("revision", 2).put("outcome", "other")))
        assertNull(HotspotReport.read(JSONObject().put("outcome", "joined")))
    }

    @Test fun joinerWaitsForNeedThenJoinsAndReleases() {
        val controller = ReceiverHotspotJoinController()
        controller.setPermission(true, 0)
        controller.setWifiAvailable(true, 0)
        assertTrue(controller.onOffer(ready(1), 10).isEmpty())
        assertEquals(ReceiverJoinPhase.WAITING_NEED, controller.snapshot().phase)
        val open = controller.setNeed("call", true, 20)
        assertEquals(1, open.size)
        val request = open.single() as ReceiverJoinAction.Open
        assertEquals(creds(), request.credentials)
        assertEquals(1, request.revision)
        assertEquals(ReceiverJoinPhase.CONNECTING, controller.snapshot().phase)

        val joined = controller.onAvailable(30)
        assertEquals(ReceiverJoinAction.Report(1, "joined"), joined.single())
        assertEquals(ReceiverJoinPhase.CONNECTED, controller.snapshot().phase)
        assertEquals(1, controller.snapshot().joinedRevision)

        // A second reason keeps the link until both are released.
        assertTrue(controller.setNeed("transfer", true, 40).isEmpty())
        assertTrue(controller.setNeed("call", false, 50).isEmpty())
        assertTrue(controller.snapshot().connected)
        val released = controller.setNeed("transfer", false, 60)
        assertEquals(ReceiverJoinAction.Report(1, "left"), released[0])
        assertEquals(ReceiverJoinAction.Close, released[1])
        assertEquals(ReceiverJoinPhase.WAITING_NEED, controller.snapshot().phase)
    }

    @Test fun permissionAndWifiGateJoiningAndRecoverAutomatically() {
        val controller = ReceiverHotspotJoinController()
        controller.setPermission(false, 0)
        controller.setWifiAvailable(true, 0)
        controller.onOffer(ready(2), 0)
        assertTrue(controller.setNeed("call", true, 10).isEmpty())
        assertEquals(ReceiverJoinPhase.WAITING_PERMISSION, controller.snapshot().phase)
        assertTrue(controller.snapshot().permissionRequired)

        val allowed = controller.setPermission(true, 20)
        assertTrue(allowed.single() is ReceiverJoinAction.Open)
        val offline = controller.setWifiAvailable(false, 30)
        assertEquals(ReceiverJoinAction.Close, offline.single())
        assertEquals(ReceiverJoinPhase.WAITING_WIFI, controller.snapshot().phase)
        assertTrue(controller.setWifiAvailable(false, 40).isEmpty())
        val back = controller.setWifiAvailable(true, 50)
        assertTrue(back.single() is ReceiverJoinAction.Open)
    }

    @Test fun joinFailuresUseBoundedBackoffAndEscalateRepeatedAuthFailures() {
        val controller = ReceiverHotspotJoinController(
            initialBackoffMs = 1_000, maxBackoffMs = 4_000, maxFastAttempts = 3, slowRetryMs = 20_000
        )
        controller.onOffer(ready(1), 0)
        val first = controller.setNeed("call", true, 10).single() as ReceiverJoinAction.Open
        assertEquals(1, first.revision)
        val delays = mutableListOf<Long>()
        var now = 10L
        for (attempt in 1..5) {
            val failed = controller.onUnavailable(now)
            val report = failed.filterIsInstance<ReceiverJoinAction.Report>().single()
            assertEquals(if (attempt in 2..3) "auth_failed" else "failed", report.outcome)
            assertEquals(1, report.revision)
            val at = failed.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
            delays += at - now
            assertTrue(controller.tick(at - 1).isEmpty())
            val retry = controller.tick(at)
            assertTrue(retry.single() is ReceiverJoinAction.Open)
            now = at
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 20_000L, 20_000L), delays)
        assertEquals(6, controller.snapshot().attempts)

        // A new offer resets the failure streak and tries immediately.
        val restart = controller.onOffer(ready(2, "rotated"), now + 100)
        assertEquals(ReceiverJoinAction.Close, restart.first())
        val open = restart.filterIsInstance<ReceiverJoinAction.Open>().single()
        assertEquals(2, open.revision)
        assertEquals(creds("rotated"), open.credentials)
        assertEquals(1, controller.snapshot().attempts)

        // Manual retry resets a waiting/backoff state without waiting for the long timer.
        controller.onUnavailable(now + 200)
        controller.manualRetry(now + 300)
        assertEquals(ReceiverJoinPhase.CONNECTING, controller.snapshot().phase)
        assertEquals(1, controller.snapshot().attempts)
    }

    @Test fun losesLinkAndReconnectsWithBackoff() {
        val controller = ReceiverHotspotJoinController(initialBackoffMs = 1_000)
        controller.onOffer(ready(4), 0)
        controller.setNeed("call", true, 10)
        controller.onAvailable(20)
        val lost = controller.onLost(30)
        assertEquals(ReceiverJoinAction.Report(4, "lost"), lost[0])
        val schedule = lost.filterIsInstance<ReceiverJoinAction.Schedule>().single()
        assertEquals(1_030L, schedule.at)
        assertEquals(ReceiverJoinPhase.BACKOFF, controller.snapshot().phase)
        assertTrue(controller.tick(1_029).isEmpty())
        assertTrue(controller.tick(1_030).single() is ReceiverJoinAction.Open)
    }

    @Test fun staleOffersAreIgnoredAndRotationOrDropRejoins() {
        val controller = ReceiverHotspotJoinController()
        controller.onOffer(ready(3, "a"), 0)
        val first = controller.setNeed("call", true, 10).single() as ReceiverJoinAction.Open
        assertEquals(3, first.revision)
        controller.onAvailable(20)
        // Older revisions cannot replace the active connection.
        assertTrue(controller.onOffer(ready(2, "old"), 30).isEmpty())
        assertEquals(3, controller.snapshot().revision)
        // Same credentials with a newer revision (for example after address refresh) stay connected.
        val same = ready(4, "a", listOf("10.0.0.2"))
        val refresh = controller.onOffer(same, 40)
        assertEquals(ReceiverJoinAction.Report(4, "joined"), refresh.single())
        assertEquals(4, controller.snapshot().joinedRevision)
        assertEquals(ReceiverJoinPhase.CONNECTED, controller.snapshot().phase)
        // Rotated credentials close the old request and immediately join the new network.
        val rotated = controller.onOffer(ready(5, "b"), 50)
        assertEquals(ReceiverJoinAction.Close, rotated[0])
        val open = rotated[1] as ReceiverJoinAction.Open
        assertEquals(5, open.revision)
        assertEquals(creds("b"), open.credentials)
        // A hotspot stop releases the network; the next ready offer reopens it.
        controller.onAvailable(60)
        val stopped = controller.onOffer(HotspotOffer(6, HotspotOfferState.STOPPED, reason = "stopped"), 70)
        assertEquals(ReceiverJoinAction.Report(5, "left"), stopped[0])
        assertEquals(ReceiverJoinAction.Close, stopped[1])
        assertTrue(controller.snapshot().phase == ReceiverJoinPhase.WAITING_OFFER)
        val reopened = controller.onOffer(ready(7, "c"), 80)
        assertTrue(reopened.single() is ReceiverJoinAction.Open)
    }

    @Test fun senderReconnectNeedsAFreshAuthenticatedOffer() {
        val controller = ReceiverHotspotJoinController()
        controller.onOffer(ready(9, "a"), 0)
        controller.setNeed("call", true, 10)
        controller.onAvailable(20)
        val gone = controller.onSenderDisconnected(30)
        assertEquals(ReceiverJoinAction.Close, gone.single())
        assertEquals(ReceiverJoinPhase.WAITING_OFFER, controller.snapshot().phase)
        assertFalse(controller.snapshot().hasOffer)
        // A cached old offer from before disconnect is not used until the new session advertises one.
        assertTrue(controller.onOffer(ready(10, "a"), 40).isEmpty())
        assertTrue(controller.setNeed("call", true, 50).isEmpty())
        assertTrue(controller.onSenderConnected(60).isEmpty())
        val fresh = controller.onOffer(ready(1, "a"), 70)
        assertTrue(fresh.single() is ReceiverJoinAction.Open)
    }

    @Test fun oldSenderWithoutCapabilityNeverJoinsAndKeepsBluetoothPath() {
        val controller = ReceiverHotspotJoinController()
        controller.onSenderDisconnected(0)
        assertTrue(controller.setNeed("call", true, 10).isEmpty())
        assertEquals(ReceiverJoinPhase.WAITING_OFFER, controller.snapshot().phase)
        // An older Sender never sends local_hotspot, so the Receiver stays idle and Bluetooth carries audio.
        assertEquals(ReceiverJoinPhase.WAITING_OFFER, controller.snapshot().phase)
        assertFalse(controller.snapshot().connected)
    }

    @Test fun unsupportedPlatformAndMissingOfferDoNotLoop() {
        val controller = ReceiverHotspotJoinController()
        controller.setNeed("call", true, 0)
        assertTrue(controller.snapshot().phase == ReceiverJoinPhase.WAITING_OFFER)
        controller.setNeed("call", false, 1)
        controller.onUnsupported(2)
        controller.setNeed("call", true, 3)
        assertEquals(ReceiverJoinPhase.UNSUPPORTED, controller.snapshot().phase)
        assertTrue(controller.tick(1_000_000).isEmpty())
        assertTrue(controller.onOffer(ready(1), 4).isEmpty())
        // Manual retry still respects the platform limitation.
        assertTrue(controller.manualRetry(5).isEmpty())
        assertEquals(ReceiverJoinPhase.UNSUPPORTED, controller.snapshot().phase)
    }

    @Test fun timeoutsReportFailedWhileImmediateAuthFailuresEscalate() {
        val controller = ReceiverHotspotJoinController(
            initialBackoffMs = 1_000, maxBackoffMs = 4_000, maxFastAttempts = 3, slowRetryMs = 20_000
        )
        controller.onOffer(ready(1), 0)
        controller.setNeed("call", true, 10)
        var now = 10L
        // First timeout reports failed and backs off, not auth_failed.
        val first = controller.onUnavailable(now, timeout = true)
        assertEquals("failed", first.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
        val at1 = first.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
        controller.tick(at1)
        now = at1
        // Even the second fast attempt is a timeout, so it must still report failed.
        val second = controller.onUnavailable(now, timeout = true)
        assertEquals("failed", second.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
        val at2 = second.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
        controller.tick(at2)
        now = at2
        // An immediate (non-timeout) second attempt is an authentication failure.
        val auth = controller.onUnavailable(now, timeout = false)
        assertEquals("auth_failed", auth.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
    }

    @Test fun flappingLinkUsesBoundedExponentialLossLadder() {
        val controller = ReceiverHotspotJoinController(
            initialBackoffMs = 1_000, maxBackoffMs = 30_000, slowRetryMs = 60_000
        )
        controller.onOffer(ready(1), 0)
        controller.setNeed("call", true, 10)
        controller.onAvailable(20)
        val delays = mutableListOf<Long>()
        var now = 20L
        for (cycle in 0..5) {
            val lost = controller.onLost(now)
            assertEquals("lost", lost.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
            val at = lost.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
            delays += at - now
            assertTrue(controller.tick(at - 1).isEmpty())
            val retry = controller.tick(at)
            assertTrue(retry.single() is ReceiverJoinAction.Open)
            // A successful reconnect must not reset the flapping penalty.
            assertTrue(controller.onAvailable(at).single() is ReceiverJoinAction.Report)
            now = at
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 60_000L), delays)
    }

    @Test fun lossRecoveryReportsFailedNotAuthAndFreshCredentialsResetLadder() {
        val controller = ReceiverHotspotJoinController(initialBackoffMs = 1_000, slowRetryMs = 60_000)
        controller.onOffer(ready(1, "a"), 0)
        controller.setNeed("call", true, 10)
        controller.onAvailable(20)
        controller.onLost(30)
        controller.tick(1_030)
        // Attempt 2 after a loss is an immediate refusal, not a fresh credential authentication failure.
        val failure = controller.onUnavailable(2_000, timeout = false)
        assertEquals("failed", failure.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
        val at = failure.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
        controller.tick(at)
        controller.onAvailable(at)
        controller.onLost(at + 10)
        // New rotated credentials are a fresh failure mode and reset the loss ladder.
        val rotated = controller.onOffer(ready(2, "b"), at + 20)
        assertTrue(rotated.any { it is ReceiverJoinAction.Open })
        controller.onAvailable(at + 30)
        val lost = controller.onLost(at + 40)
        assertEquals(1_000L, lost.filterIsInstance<ReceiverJoinAction.Schedule>().single().at - (at + 40))
    }

    @Test fun unchangedPermissionWifiLocationAndNeedAreNoOps() {
        val controller = ReceiverHotspotJoinController()
        val initial = controller.snapshot()
        assertTrue(controller.setPermission(true, 0).isEmpty())
        assertTrue(controller.setWifiAvailable(true, 0).isEmpty())
        assertTrue(controller.setLocationAvailable(true, 0).isEmpty())
        assertTrue(controller.setNeed("call", false, 1).isEmpty())
        assertEquals(initial, controller.snapshot())
        controller.onOffer(ready(1), 2)
        controller.setNeed("call", true, 3)
        val before = controller.snapshot()
        assertTrue(controller.setNeed("call", true, 4).isEmpty())
        assertEquals(before, controller.snapshot())
    }

    @Test fun locationServicesGateAndRestrictedStateRequireEnvironmentOrManualRetry() {
        val controller = ReceiverHotspotJoinController()
        controller.onOffer(ready(1), 0)
        controller.setNeed("call", true, 10)
        assertEquals(ReceiverJoinPhase.CONNECTING, controller.snapshot().phase)
        val locationOff = controller.setLocationAvailable(false, 20)
        assertEquals(ReceiverJoinAction.Close, locationOff.first())
        assertEquals(ReceiverJoinPhase.WAITING_LOCATION, controller.snapshot().phase)
        assertTrue(controller.snapshot().locationRequired)
        assertNull(controller.tick(1_000_000).filterIsInstance<ReceiverJoinAction.Open>().firstOrNull())
        val restored = controller.setLocationAvailable(true, 30)
        assertTrue(restored.single() is ReceiverJoinAction.Open)

        val restricted = controller.onRestricted("restricted")
        assertTrue(restricted.contains(ReceiverJoinAction.Close))
        assertEquals("failed", restricted.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
        assertEquals(ReceiverJoinPhase.UNAVAILABLE, controller.snapshot().phase)
        assertEquals("restricted", controller.snapshot().reason)
        assertTrue(controller.tick(10_000_000).isEmpty())
        val manual = controller.manualRetry(40)
        assertTrue(manual.single() is ReceiverJoinAction.Open)
    }

    @Test fun rejectedNetworkRequestIsRetriedAsJoinFailureNotUnsupported() {
        val controller = ReceiverHotspotJoinController()
        controller.onOffer(ready(1), 0)
        controller.setNeed("call", true, 10)
        val failed = controller.onUnavailable(20)
        assertEquals("failed", failed.filterIsInstance<ReceiverJoinAction.Report>().single().outcome)
        assertEquals(ReceiverJoinPhase.BACKOFF, controller.snapshot().phase)
        assertTrue(failed.any { it is ReceiverJoinAction.Schedule })
    }

    @Test fun retrySchedulingClampReschedulesFromNextWakeAt() {
        assertTrue(LocalHotspotRetryTiming.stillPending(60_000, 120_000))
        assertFalse(LocalHotspotRetryTiming.stillPending(120_000, 120_000))
        assertFalse(LocalHotspotRetryTiming.stillPending(120_000, null))
        val controller = ReceiverHotspotJoinController(
            initialBackoffMs = 1_000, maxFastAttempts = 0, slowRetryMs = 120_000
        )
        controller.onOffer(ready(1), 0)
        controller.setNeed("call", true, 10)
        val failed = controller.onUnavailable(100)
        val at = failed.filterIsInstance<ReceiverJoinAction.Schedule>().single().at
        assertEquals(120_100L, at)
        val first = LocalHotspotRetryTiming.clampedDelay(100, at)
        assertEquals(60_000L, first)
        val early = controller.tick(100 + first)
        assertTrue(early.isEmpty())
        assertTrue(LocalHotspotRetryTiming.stillPending(100 + first, controller.nextWakeAt()))
        assertEquals(60_000L, LocalHotspotRetryTiming.clampedDelay(100 + first, controller.nextWakeAt()!!))
        val due = controller.tick(at)
        assertTrue(due.single() is ReceiverJoinAction.Open)
    }
}
