package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class LiveCallHealthTest {
    @Test fun halfHourCallWithMuteAndHandoverOnlyLearnsFromFreshPlayback() {
        for (w in 1..600) {
            val now = 1_000L + w * 3_000L
            if (w == 300) health.transportChanged(now - 100)
            val muted = w in 130..160
            assertNull(health.report(7, 2, w, now, true, !muted, w % 5 == 0,
                if (muted) 0 else now - 20, !muted))
        }
        assertTrue(health.recentPlayback(1_801_100L))
        assertFalse(health.recentPlayback(1_808_000L))
        assertNull(report(601, received = false))
        assertFalse(health.recentPlayback(1_804_100L))
        assertEquals(LiveCallHealth.Gap.DOWNLINK, report(602, received = false))
    }

    private val health = LiveCallHealth(7, 2, 1_000L)
    private fun report(window: Int, received: Boolean = true, sending: Boolean = false,
                       played: Boolean = false, decoded: Long = 0L, session: Int = 7, ready: Int = 2,
                       now: Long = 1_000L + 3_000L * window) =
        health.report(session, ready, window, now, received, sending, played, decoded)

    @Test fun muteAndSilenceAreNotFailuresOrProofOfSpeech() {
        for (window in 1..30) assertNull(report(window))
        assertFalse(health.playbackObserved)
        assertNull(report(31, played = true))
        assertTrue(health.playbackObserved)
    }

    @Test fun reportsFromOldAttemptsAndBeforePauseCannotTriggerRecoveryOrLearning() {
        assertNull(report(1, played = true, session = 6))
        assertNull(report(1, played = true, ready = 1))
        assertNull(report(1, received = false, played = true))
        assertNull(report(1, played = true))
        assertFalse(health.playbackObserved)
        assertNull(report(2, received = false, ready = 1))
        assertNull(report(2))
    }

    @Test fun onlyConsecutiveMissingDownlinkWindowsConfirmLoss() {
        assertNull(report(1, received = false))
        assertNull(report(2))
        assertNull(report(3, received = false))
        assertEquals(LiveCallHealth.Gap.DOWNLINK, report(4, received = false))
    }

    @Test fun uplinkRequiresRepeatedReceiverActivityAndNoDecodedFrames() {
        assertNull(report(1, sending = true))
        assertNull(report(2, sending = true, decoded = 5_000))
        assertNull(report(3, sending = true, decoded = 5_000))
        assertNull(report(4))
        assertNull(report(5, sending = true))
        assertEquals(LiveCallHealth.Gap.UPLINK, report(6, sending = true))
    }

    @Test fun delayedBatchedOrMixedFailuresDoNotChangeRoute() {
        assertNull(report(1, received = false))
        assertNull(report(3, received = false))
        assertNull(report(4, received = false, now = 10_010))
        assertNull(report(5, received = false))
        assertNull(report(6, sending = true))
        assertNull(report(7, received = false))
    }

    @Test fun oneLateTxRetryAndTwoMediaRepairsPerCallEvenWithSuccessfulLocalWrites() {
        val budget = RelayService.AudioRetryBudget(2)
        assertTrue(budget.retryLateTx("a"))
        assertTrue(budget.repairMedia("a"))
        budget.routeActive("a", 9_000)
        budget.downlink("a", 10_000)
        assertFalse(budget.retryLateTx("a"))
        assertTrue(budget.repairMedia("a"))
        assertFalse(budget.repairMedia("a"))
        assertTrue(budget.retryLateTx("b"))
        assertTrue(budget.repairMedia("b"))
        budget.stop("b")
        assertFalse(budget.repairMedia("b"))
        assertFalse(budget.retryLateTx("b"))
    }

    @Test fun aZeroTimestampMeansNoDecodedPacketsEvenAtClockOrigin() {
        val fresh = LiveCallHealth(1, 1, 0)
        fun tick(w: Int) = fresh.report(1, 1, w, w * 3000L, true, false, true, 0, true)
        assertNull(tick(1))
        assertEquals(LiveCallHealth.Gap.UPLINK, tick(2))
    }

    @Test fun aFrozenUnmutedMicTriggersRecoveryEvenWithNoPackets() {
        fun sample(w: Int, expected: Boolean?, decoded: Long = 0) = health.report(7, 2, w, 1000L + w * 3000L,
            received = true, sending = false, played = true, lastDecodedAt = decoded, micExpected = expected)
        assertNull(sample(1, true))
        assertNull(sample(2, false))
        assertNull(sample(3, null))
        assertNull(sample(4, true, 12500))
        assertNull(sample(5, true, 12500))
        assertEquals(LiveCallHealth.Gap.UPLINK, sample(6, true, 12500))
        assertNull(sample(7, true, 21500))
    }

    @Test fun handoverResetsGapAndRequiresFreshEvidenceFromBothDirections() {
        report(1, played = true)
        report(2, received = false)
        health.transportChanged(7100)
        assertFalse(health.playbackObserved)
        assertNull(report(3, received = false))
        assertNull(report(4, played = false))
        assertNull(report(5, played = false))
        assertFalse(health.verifiedSince(7100, 17000, 16000))
        report(6, played = true, sending = true, decoded = 18500)
        assertTrue(health.verifiedSince(7100, 19100, 18500))
        assertFalse(health.verifiedSince(7100, 19100, 9000))
        assertFalse(health.verifiedSince(7100, 25000, 24800))
        assertNull(report(5, received = false))
    }

    @Test fun explicitMuteWinsOverQueuedPacketsAndBreaksFailureStreak() {
        for (w in 1..5) assertNull(health.report(7, 2, w, 1000L + w * 3000L,
            received = true, sending = true, played = false, lastDecodedAt = 0, micExpected = false))
        assertNull(report(6, sending = true))
        assertEquals(LiveCallHealth.Gap.UPLINK, report(7, sending = true))
    }
}
