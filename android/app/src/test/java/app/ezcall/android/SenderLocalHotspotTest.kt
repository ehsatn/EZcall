package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderLocalHotspotTest {
    private fun credentials(label: String = "a") = HotspotCredentials("EZcall-$label", "Passw0rd-$label-1234", "wpa2")

    private fun started(coordinator: SenderHotspotCoordinator, now: Long = 100L, label: String = "a"): HotspotOffer {
        val actions = coordinator.setDesired(true, now)
        assertTrue(actions.any { it is SenderHotspotAction.Start })
        val started = coordinator.onStarted(credentials(label), listOf("192.168.43.1"), now + 10)
        return (started.single() as SenderHotspotAction.Advertise).offer
    }

    @Test fun permissionRequirementsFollowAndroidVersions() {
        val location = listOf(android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(location, SenderHotspotPermissions.required(26).toList())
        assertEquals(location, SenderHotspotPermissions.required(28).toList())
        assertEquals(location, SenderHotspotPermissions.required(29).toList())
        assertEquals(location, SenderHotspotPermissions.required(32).toList())
        assertEquals(listOf(android.Manifest.permission.NEARBY_WIFI_DEVICES),
            SenderHotspotPermissions.required(33).toList())
        assertFalse(SenderHotspotPermissions.locationServicesRequired(28))
        assertTrue(SenderHotspotPermissions.locationServicesRequired(29))
        assertTrue(SenderHotspotPermissions.locationServicesRequired(32))
        assertFalse(SenderHotspotPermissions.locationServicesRequired(33))
        assertEquals(SenderHotspotPermissions.Availability.PERMISSION_MISSING,
            SenderHotspotPermissions.availability(runtimeGranted = false, locationEnabled = false))
        assertEquals(SenderHotspotPermissions.Availability.LOCATION_DISABLED,
            SenderHotspotPermissions.availability(runtimeGranted = true, locationEnabled = false))
        assertEquals(SenderHotspotPermissions.Availability.READY,
            SenderHotspotPermissions.availability(runtimeGranted = true, locationEnabled = true))
    }

    @Test fun manifestDeclaresBothLegacyLocationPermissionsForAndroid12() {
        val manifest = listOf(
            java.io.File("src/main/AndroidManifest.xml"),
            java.io.File("app/src/main/AndroidManifest.xml"),
        ).first { it.isFile }.readText()
        assertTrue(Regex("android.permission.ACCESS_FINE_LOCATION\"\\s+android:maxSdkVersion=\"32\"").containsMatchIn(manifest))
        assertTrue(Regex("android.permission.ACCESS_COARSE_LOCATION\"\\s+android:maxSdkVersion=\"32\"").containsMatchIn(manifest))
        assertTrue(manifest.contains("android.permission.NEARBY_WIFI_DEVICES"))
    }

    @Test fun startsAndStopsWithFreshRevisionAndNoCredentialInStatus() {
        val coordinator = SenderHotspotCoordinator()
        val initial = coordinator.setDesired(true, 0)
        assertEquals(2, initial.size)
        assertTrue(initial[0] is SenderHotspotAction.Advertise)
        assertTrue(initial[1] is SenderHotspotAction.Start)
        val starting = (initial[0] as SenderHotspotAction.Advertise).offer
        assertEquals(HotspotOfferState.STARTING, starting.state)
        assertNull(starting.credentials)

        val ready = (coordinator.onStarted(credentials(), listOf("192.168.43.1"), 60)
            .single() as SenderHotspotAction.Advertise).offer
        assertEquals(HotspotOfferState.READY, ready.state)
        assertNotNull(ready.credentials)
        assertEquals(credentials(), ready.credentials)
        assertTrue(ready.revision > starting.revision)
        val snapshot = coordinator.snapshot(60)
        assertEquals(LocalHotspotStatus.ACTIVE, snapshot.status)
        assertEquals("wpa2", snapshot.security)
        assertFalse(snapshot.toString().contains(credentials().ssid))
        assertFalse(snapshot.toString().contains(credentials().password))
        assertFalse(coordinator.currentOffer()!!.toString().contains(credentials().password))
        assertFalse(coordinator.currentOffer()!!.toString().contains(credentials().ssid))

        val stopped = coordinator.setDesired(false, 70)
        val stop = stopped.first() as SenderHotspotAction.Stop
        assertNotNull(stop)
        val stoppedOffer = (stopped.last() as SenderHotspotAction.Advertise).offer
        assertEquals(HotspotOfferState.STOPPED, stoppedOffer.state)
        assertNull(stoppedOffer.credentials)
        assertTrue(stoppedOffer.revision > ready.revision)
        assertEquals(LocalHotspotStatus.OFF, coordinator.snapshot(80).status)
        assertNull(coordinator.currentOffer())
        assertTrue(coordinator.setDesired(false, 90).isEmpty())
    }

    @Test fun permissionPromptDegradesAndStartsAfterGrant() {
        val coordinator = SenderHotspotCoordinator()
        coordinator.setDesired(true, 0)
        val missing = coordinator.onPermissionMissing()
        assertTrue(missing.any { it is SenderHotspotAction.Stop })
        val unavailable = (missing.filterIsInstance<SenderHotspotAction.Advertise>().single()).offer
        assertEquals(HotspotOfferState.UNAVAILABLE, unavailable.state)
        assertEquals("permission", unavailable.reason)
        assertEquals(LocalHotspotStatus.PERMISSION_REQUIRED, coordinator.snapshot(1).status)
        assertEquals(LocalHotspotStatus.PERMISSION_REQUIRED, coordinator.snapshot(1).status)
        assertTrue(coordinator.onStartFailed("failed", 2).isEmpty())
        assertTrue(coordinator.tick(100_000).isEmpty())

        val granted = coordinator.onPermissionGranted(10)
        assertTrue(granted.any { it is SenderHotspotAction.Start })
        val ready = coordinator.onStarted(credentials(), listOf("192.168.43.1"), 20)
        assertEquals(HotspotOfferState.READY, (ready.single() as SenderHotspotAction.Advertise).offer.state)
    }

    @Test fun startFailuresUseBoundedBackoffThenSlowRetry() {
        val coordinator = SenderHotspotCoordinator(
            maxStartFailures = 3, initialBackoffMs = 1_000, maxBackoffMs = 4_000, slowRetryMs = 20_000
        )
        coordinator.setDesired(true, 0)
        val failures = listOf("failed", "incompatible", "no_channel")
        val delays = mutableListOf<Long>()
        var now = 0L
        for (reason in failures) {
            val actions = coordinator.onStartFailed(reason, now)
            val offer = (actions.filterIsInstance<SenderHotspotAction.Advertise>().single()).offer
            assertEquals(HotspotOfferState.UNAVAILABLE, offer.state)
            assertEquals(reason, offer.reason)
            val next = coordinator.nextWakeAt()!!
            delays += next - now
            now = next
            assertTrue(coordinator.tick(now - 1).isEmpty())
            val retry = coordinator.tick(now)
            assertTrue(retry.any { it is SenderHotspotAction.Start })
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L), delays)
        // After the threshold, another failure waits for the slower retry interval.
        coordinator.onStartFailed("failed", now)
        assertEquals(LocalHotspotStatus.UNAVAILABLE, coordinator.snapshot(now).status)
        assertEquals(20_000L, coordinator.nextWakeAt()!! - now)
        assertTrue(coordinator.tick(now + 19_999).isEmpty())
        assertTrue(coordinator.tick(now + 20_000).any { it is SenderHotspotAction.Start })
        // A manual restart clears the failure streak and starts a fresh attempt.
        coordinator.onStartFailed("failed", 50_000)
        val restored = coordinator.onManualRestart(50_001)
        assertTrue(restored.any { it is SenderHotspotAction.Start })
        assertNull(coordinator.nextWakeAt())
        val ready = coordinator.onStarted(credentials("b"), emptyList(), 50_002)
        assertTrue(ready.single() is SenderHotspotAction.Advertise)
    }

    @Test fun unexpectedStopsRestartWithBackoffAndRotateCredentials() {
        val coordinator = SenderHotspotCoordinator(
            restartDelayMs = 500, maxQuickRestarts = 2, maxBackoffMs = 4_000, quickRestartWindowMs = 10_000
        )
        val first = started(coordinator, 0, "a")
        val stop = coordinator.onUnexpectedStop(100)
        assertTrue(stop.first() is SenderHotspotAction.Stop)
        assertEquals(HotspotOfferState.UNAVAILABLE, (stop.last() as SenderHotspotAction.Advertise).offer.state)
        assertEquals(1, coordinator.snapshot(100).restarts)
        assertEquals(600L, coordinator.nextWakeAt())
        assertTrue(coordinator.tick(599).isEmpty())
        val retry1 = coordinator.tick(600)
        assertTrue(retry1.any { it is SenderHotspotAction.Start })
        val second = (coordinator.onStarted(credentials("b"), emptyList(), 700).single() as SenderHotspotAction.Advertise).offer
        assertTrue(second.revision > first.revision)
        assertNotEquals(first.credentials, second.credentials)

        // A second quick stop keeps the short delay; the third increases it instead of creating a storm.
        coordinator.onUnexpectedStop(800)
        assertEquals(1_300L, coordinator.nextWakeAt())
        coordinator.tick(1_300)
        coordinator.onStarted(credentials("c"), emptyList(), 1_400)
        coordinator.onUnexpectedStop(1_500)
        assertEquals(2_500L, coordinator.nextWakeAt())
        // A long quiet period resets the quick-restart history.
        coordinator.tick(2_500)
        coordinator.onStarted(credentials("d"), emptyList(), 2_600)
        coordinator.onUnexpectedStop(20_000)
        assertEquals(20_500L, coordinator.nextWakeAt())
    }

    @Test fun hostsUpdateKeepsRevisionAndRejectsInvalidAddresses() {
        val coordinator = SenderHotspotCoordinator()
        val ready = started(coordinator, 0)
        val update = coordinator.onHostsChanged(
            listOf("192.168.43.1", "10.0.0.1", "not-an-ip", "192.168.43.1"), 50
        )
        val offer = (update.single() as SenderHotspotAction.Advertise).offer
        assertEquals(ready.revision, offer.revision)
        assertEquals(listOf("192.168.43.1", "10.0.0.1"), offer.hosts)
        assertEquals(ready.credentials, offer.credentials)
        assertTrue(coordinator.onHostsChanged(listOf("192.168.43.1", "10.0.0.1"), 60).isEmpty())
        val tooMany = coordinator.onHostsChanged(
            listOf("192.168.1.1", "192.168.1.2", "192.168.1.3", "192.168.1.4", "192.168.1.5"), 70
        )
        assertEquals(4, (tooMany.single() as SenderHotspotAction.Advertise).offer.hosts.size)
    }

    @Test fun repeatedReceiverAuthFailuresRotateWithCooldown() {
        val coordinator = SenderHotspotCoordinator(
            authFailureThreshold = 2, rotationCooldownMs = 10_000, authFailureWindowMs = 30_000
        )
        val ready = started(coordinator, 0)
        // One failure is not enough and the first plain failure is treated as a transient miss.
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "failed"), 100).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 200).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "joined"), 250).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 300).isEmpty())
        val rotated = coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 400)
        assertTrue(rotated.any { it is SenderHotspotAction.Stop })
        assertTrue(rotated.any { it is SenderHotspotAction.Start })
        assertEquals(HotspotOfferState.STARTING, (rotated.filterIsInstance<SenderHotspotAction.Advertise>().single()).offer.state)
        val next = (coordinator.onStarted(credentials("new"), emptyList(), 500)
            .single() as SenderHotspotAction.Advertise).offer
        assertNotEquals(ready.credentials, next.credentials)
        assertTrue(next.revision > ready.revision)

        // Old-revision reports are ignored; rotation during the cooldown is suppressed.
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 600).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(next.revision, "auth_failed"), 700).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(next.revision, "auth_failed"), 800).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(next.revision, "auth_failed"), 900).isEmpty())
        val later = coordinator.onReceiverReport(HotspotReport(next.revision, "auth_failed"), 6_000)
        assertTrue(later.isEmpty()) // still inside cooldown from the last rotation at 400? cooldown is 10s
        val afterCooldown = coordinator.onReceiverReport(HotspotReport(next.revision, "auth_failed"), 11_000)
        assertTrue(afterCooldown.any { it is SenderHotspotAction.Start })
    }

    @Test fun manualRestartRotatesAndStopDuringStartIsSafe() {
        val coordinator = SenderHotspotCoordinator()
        val ready = started(coordinator, 0)
        val manual = coordinator.onManualRestart(100)
        assertTrue(manual.any { it is SenderHotspotAction.Stop })
        assertTrue(manual.any { it is SenderHotspotAction.Start })
        val offer = manual.filterIsInstance<SenderHotspotAction.Advertise>().single().offer
        assertEquals(HotspotOfferState.STARTING, offer.state)
        assertNull(offer.credentials)
        assertTrue(offer.revision > ready.revision)
        val restarted = (coordinator.onStarted(credentials("new"), emptyList(), 200)
            .single() as SenderHotspotAction.Advertise).offer
        assertEquals(HotspotOfferState.READY, restarted.state)
        assertEquals(credentials("new"), restarted.credentials)
        val stopped = coordinator.setDesired(false, 300)
        assertTrue(stopped.any { it is SenderHotspotAction.Stop })
        assertNull(coordinator.currentOffer())
    }

    @Test fun terminalUnsupportedAndDisabledDoNotRetryUntilManualOrEnvironmentChange() {
        for (reason in listOf("unsupported", "disabled", "location", "restricted")) {
            val coordinator = SenderHotspotCoordinator()
            coordinator.setDesired(true, 0)
            val failed = coordinator.onStartFailed(reason, 100)
            assertTrue(failed.any { it is SenderHotspotAction.Stop })
            val offer = failed.filterIsInstance<SenderHotspotAction.Advertise>().single().offer
            assertEquals(HotspotOfferState.UNAVAILABLE, offer.state)
            assertEquals(reason, offer.reason)
            assertEquals(LocalHotspotStatus.UNAVAILABLE, coordinator.snapshot(100).status)
            assertNull(coordinator.nextWakeAt())
            assertTrue(coordinator.tick(10_000_000).isEmpty())

            val manual = coordinator.retryNow(200)
            assertTrue(manual.any { it is SenderHotspotAction.Start })
            assertTrue(coordinator.onStarted(credentials(), emptyList(), 300).single() is SenderHotspotAction.Advertise)
        }
        val coordinator = SenderHotspotCoordinator()
        coordinator.setDesired(true, 0)
        val missing = coordinator.onEnvironmentUnavailable("location")
        assertTrue(missing.any { it is SenderHotspotAction.Stop })
        assertTrue(coordinator.onEnvironmentUnavailable("location").isEmpty())
        assertNull(coordinator.nextWakeAt())
        val restored = coordinator.retryNow(500)
        assertTrue(restored.any { it is SenderHotspotAction.Start })
    }

    @Test fun repeatedGenericFailuresNeverRotateCredentials() {
        val coordinator = SenderHotspotCoordinator(authFailureThreshold = 2)
        val ready = started(coordinator, 0)
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "failed"), 100).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "failed"), 200).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "failed"), 300).isEmpty())
        assertTrue(coordinator.onReceiverReport(HotspotReport(ready.revision, "failed"), 400).isEmpty())
        assertEquals(ready, coordinator.currentOffer())
        val auth = coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 500)
        assertTrue(auth.isEmpty())
        val rotated = coordinator.onReceiverReport(HotspotReport(ready.revision, "auth_failed"), 600)
        assertTrue(rotated.any { it is SenderHotspotAction.Start })
    }

    @Test fun desiredIsNoOpWhenAlreadyDesiredAndBackoffIsPreserved() {
        val coordinator = SenderHotspotCoordinator(
            maxStartFailures = 5, initialBackoffMs = 1_000, maxBackoffMs = 30_000, slowRetryMs = 60_000
        )
        coordinator.setDesired(true, 0)
        val failed = coordinator.onStartFailed("failed", 100)
        assertTrue(failed.any { it is SenderHotspotAction.Advertise })
        val wake = coordinator.nextWakeAt()
        assertTrue(coordinator.setDesired(true, 200).isEmpty())
        assertEquals(wake, coordinator.nextWakeAt())
    }

    @Test fun hotspotPolicyRequiresCallHoldOrOutageNotAnIdleLink() {
        val base = SenderHotspotDemand(configured = true, capableReceiver = true, preferredReceiver = true)
        assertFalse(SenderHotspotPolicy.wanted(base))
        assertTrue(SenderHotspotPolicy.wanted(base.copy(callPhase = LocalHotspotCallPhase.RINGING)))
        assertTrue(SenderHotspotPolicy.wanted(base.copy(callPhase = LocalHotspotCallPhase.ACTIVE)))
        assertTrue(SenderHotspotPolicy.wanted(base.copy(callPhase = LocalHotspotCallPhase.DIALING)))
        assertFalse(SenderHotspotPolicy.wanted(base.copy(manuallySuppressed = true,
            callPhase = LocalHotspotCallPhase.ACTIVE)))
        assertFalse(SenderHotspotPolicy.wanted(base.copy(preferredReceiver = false,
            callPhase = LocalHotspotCallPhase.ACTIVE)))
        // Explicit bounded pre-call hold works even while idle, but only with a capable receiver.
        assertTrue(SenderHotspotPolicy.wanted(base.copy(holdActive = true)))
        assertFalse(SenderHotspotPolicy.wanted(base.copy(holdActive = true, capableReceiver = false)))
        // Bluetooth outage retention is bounded and only covers an active/ringing call.
        assertTrue(SenderHotspotPolicy.wanted(SenderHotspotDemand(configured = true,
            callPhase = LocalHotspotCallPhase.ACTIVE, outageRetained = true)))
        assertFalse(SenderHotspotPolicy.wanted(SenderHotspotDemand(configured = true,
            outageRetained = true)))
        assertFalse(SenderHotspotPolicy.wanted(base.copy(configured = false,
            callPhase = LocalHotspotCallPhase.ACTIVE)))
        assertFalse(SenderHotspotPolicy.wanted(base.copy(stopped = true,
            callPhase = LocalHotspotCallPhase.ACTIVE)))
    }

    @Test fun manualSuppressionFollowsReportedHotspotState() {
        assertFalse(SenderHotspotSuppression.suppressed(null, null))
        assertFalse(SenderHotspotSuppression.suppressed(null, false))
        assertTrue(SenderHotspotSuppression.suppressed(null, true))
        assertFalse(SenderHotspotSuppression.suppressed(false, true))
        assertTrue(SenderHotspotSuppression.suppressed(true, false))
    }

    @Test fun healthCheckDetectsMissingHotspotInterfaceAfterBound() {
        assertEquals(SenderHotspotHealth.STOPPED, SenderHotspotHealthPolicy.check(
            reservationPresent = false, wifiEnabled = true, hosts = listOf("192.168.43.1"), consecutiveMissing = 0))
        assertEquals(SenderHotspotHealth.STOPPED, SenderHotspotHealthPolicy.check(
            reservationPresent = true, wifiEnabled = false, hosts = listOf("192.168.43.1"), consecutiveMissing = 0))
        assertEquals(SenderHotspotHealth.HEALTHY, SenderHotspotHealthPolicy.check(
            reservationPresent = true, wifiEnabled = true, hosts = listOf("192.168.43.1"), consecutiveMissing = 0))
        assertEquals(SenderHotspotHealth.WAITING, SenderHotspotHealthPolicy.check(
            reservationPresent = true, wifiEnabled = true, hosts = emptyList(), consecutiveMissing = 0))
        assertEquals(SenderHotspotHealth.STOPPED, SenderHotspotHealthPolicy.check(
            reservationPresent = true, wifiEnabled = true, hosts = listOf("not-an-ip"), consecutiveMissing = 1))
    }

    @Test fun intentionalStopTrackerNeverSwallowsALaterRealStop() {
        val tracker = HotspotStartTracker()
        val first = tracker.begin()
        assertTrue(tracker.markStarted(first))
        tracker.stopIntentionally(first)
        assertFalse(tracker.consumeIntentional(first).not())
        assertFalse(tracker.isCurrent(first))

        val second = tracker.begin()
        assertTrue(tracker.isCurrent(second))
        assertFalse(tracker.consumeIntentional(second))
        assertTrue(tracker.markStarted(second))
        // A stale stop callback for the old token cannot consume the new reservation.
        assertFalse(tracker.consumeIntentional(first))
        assertTrue(tracker.isCurrent(second))
        tracker.clearActive(second)
    }

    @Test fun localHotspotStateUpdateSkipsUnchangedSnapshots() {
        val previous = RelayState.current
        try {
            RelayState.set(RelayState(running = true, connected = true))
            var changes = 0
            RelayState.listener = { changes++ }
            val snapshot = LocalHotspotSnapshot(status = LocalHotspotStatus.ACTIVE, revision = 7)
            RelayState.setLocalHotspot(snapshot)
            assertEquals(1, changes)
            RelayState.setLocalHotspot(snapshot.copy())
            assertEquals(1, changes)
            RelayState.setLocalHotspot(snapshot.copy(revision = 8))
            assertEquals(2, changes)
        } finally {
            RelayState.listener = null
            RelayState.set(previous)
        }
    }
}
