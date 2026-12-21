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
        assertEquals(listOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
            SenderHotspotPermissions.required(28).toList())
        assertEquals(listOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
            SenderHotspotPermissions.required(32).toList())
        assertEquals(listOf(android.Manifest.permission.NEARBY_WIFI_DEVICES),
            SenderHotspotPermissions.required(33).toList())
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
}
