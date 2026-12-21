package app.ezcall.receiver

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
}
