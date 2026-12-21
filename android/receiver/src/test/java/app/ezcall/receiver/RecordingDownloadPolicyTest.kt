package app.ezcall.receiver

import app.ezcall.android.RecordingLanClientTiming
import app.ezcall.android.RecordingLanTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingDownloadPolicyTest {
    @Test
    fun waitingForOfferUsesBoundedBaseTimeout() {
        val clock = RecordingDownloadClock(startedAt = 10_000L, totalBytes = null)
        assertEquals(RecordingDownloadPolicy.WAIT_TIMEOUT_MS, clock.overallDeadline - clock.startedAt)
        assertFalse(clock.expired(10_000L + RecordingDownloadPolicy.WAIT_TIMEOUT_MS - 1))
        assertTrue(clock.expired(10_000L + RecordingDownloadPolicy.WAIT_TIMEOUT_MS))
    }

    @Test
    fun transferTimeoutScalesByBytesAndCapsAtOverallMaximum() {
        val mib = 1024L * 1024L
        assertEquals(50_000L, RecordingDownloadPolicy.overallTimeoutMs(0L))
        assertEquals(52_000L, RecordingDownloadPolicy.overallTimeoutMs(1L * mib))
        assertEquals(250_000L, RecordingDownloadPolicy.overallTimeoutMs(100L * mib))
        assertEquals(RecordingDownloadPolicy.MAX_TRANSFER_MS,
            RecordingDownloadPolicy.overallTimeoutMs(2_000L * mib))
    }

    @Test
    fun progressExtendsIdleWindowButNotOverallDeadline() {
        val clock = RecordingDownloadClock(startedAt = 1_000L, totalBytes = 1024L * 1024L)
        // Overall: 1_000 + 52_000 = 53_000. Idle from start: 1_000 + 30_000 = 31_000.
        assertTrue(clock.expired(31_000L))
        val progressed = clock.withProgress(20_000L)
        assertFalse(progressed.expired(31_000L))
        assertFalse(progressed.expired(49_999L))
        assertTrue("progress must not extend overall deadline", progressed.expired(53_000L))
        assertTrue(progressed.nextDelay(70_000L) >= 1L)
    }

    @Test
    fun largeTransferIsStillBoundedWhileMakingProgress() {
        val clock = RecordingDownloadClock(startedAt = 0L, totalBytes = 2_000L * 1024 * 1024)
        assertEquals(RecordingDownloadPolicy.MAX_TRANSFER_MS,
            clock.overallDeadline - clock.startedAt)
        var now = 0L
        while (now < clock.overallDeadline - 2_000L) {
            now += 1_000L
            assertFalse(clock.withProgress(now - 1L).expired(now))
        }
        assertTrue(clock.withProgress(clock.overallDeadline).expired(clock.overallDeadline))
    }

    @Test
    fun sharedLanDefaultsAlignWithReceiverPolicy() {
        val timing = RecordingLanTiming()
        val client = RecordingLanClientTiming()
        assertEquals(RecordingDownloadPolicy.WAIT_TIMEOUT_MS, timing.acceptIdleMs)
        assertEquals(RecordingDownloadPolicy.IDLE_TIMEOUT_MS, timing.writeStallMs)
        assertEquals(RecordingDownloadPolicy.BASE_TRANSFER_MS, timing.baseTransferMs)
        assertEquals(RecordingDownloadPolicy.PER_MIB_MS, timing.perMiBMs)
        assertEquals(RecordingDownloadPolicy.MAX_TRANSFER_MS, timing.maxTransferMs)
        assertEquals(RecordingDownloadPolicy.IDLE_TIMEOUT_MS.toInt(), client.readTimeoutMs)
        assertEquals(1_500, client.connectTimeoutMs)
    }

    @Test
    fun deadlineArithmeticSaturatesAtClockExtremes() {
        val huge = RecordingDownloadClock(startedAt = Long.MAX_VALUE - 10L, totalBytes = 1024L * 1024L)
        assertEquals(Long.MAX_VALUE, huge.overallDeadline)
        assertTrue(huge.expired(Long.MAX_VALUE))
        assertFalse(huge.expired(Long.MAX_VALUE - 1_000L))
        assertEquals(2L, huge.nextDelay(Long.MAX_VALUE - 2L))

        val negative = RecordingDownloadClock(startedAt = -5_000L, totalBytes = null, lastProgressAt = -5_000L)
        assertEquals(45_000L, negative.overallDeadline)
        assertFalse(negative.expired(-5_000L))
        assertTrue(negative.expired(45_000L))
        // A now value far before the progress clock must not wrap into a positive idle duration.
        assertFalse(negative.expired(Long.MIN_VALUE))
        assertEquals(Long.MAX_VALUE, negative.nextDelay(Long.MIN_VALUE))

        val minClock = RecordingDownloadClock(startedAt = Long.MIN_VALUE, totalBytes = 0L)
        assertEquals(Long.MIN_VALUE + RecordingDownloadPolicy.BASE_TRANSFER_MS, minClock.overallDeadline)
        assertFalse(minClock.expired(Long.MIN_VALUE))
        assertEquals(1L, minClock.nextDelay(Long.MAX_VALUE))

        val maxIdle = RecordingDownloadClock(startedAt = 0L, totalBytes = 0L, lastProgressAt = Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, maxIdle.idleDeadline)
        assertEquals(RecordingDownloadPolicy.BASE_TRANSFER_MS, maxIdle.nextDeadline)
        assertTrue(maxIdle.expired(Long.MAX_VALUE))
    }

    @Test
    fun overallTimeoutHandlesHugeAndNegativeSizes() {
        assertEquals(RecordingDownloadPolicy.BASE_TRANSFER_MS,
            RecordingDownloadPolicy.overallTimeoutMs(-1L))
        assertEquals(RecordingDownloadPolicy.MAX_TRANSFER_MS,
            RecordingDownloadPolicy.overallTimeoutMs(Long.MAX_VALUE))
        assertEquals(RecordingDownloadPolicy.BASE_TRANSFER_MS,
            RecordingDownloadPolicy.overallTimeoutMs(Long.MIN_VALUE))
    }
}
