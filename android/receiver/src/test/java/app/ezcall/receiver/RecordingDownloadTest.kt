package app.ezcall.receiver

import app.ezcall.android.RecordingMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RecordingDownloadTest {
    private val meta = RecordingMeta(
        id = "77777777-7777-7777-7777-777777777777",
        callId = "call-1",
        number = "+10000000000",
        name = "Test",
        direction = "out",
        sim = 0,
        startedAt = 1_000L,
        endedAt = 0L,
        durationMs = 0L,
        bytes = 0L,
    )

    @Test
    fun cancelMarksCancellationWithoutWaitingForBlockedAppendOrAbort() {
        val appendEntered = CountDownLatch(1)
        val releaseAppend = CountDownLatch(1)
        val cancelCalls = AtomicInteger()
        val abortCalls = AtomicInteger()
        val download = RecordingDownload(
            generation = 1L,
            requestId = "request-1",
            meta = meta,
            totalBytes = 100L,
            cancelClient = { cancelCalls.incrementAndGet() },
            appendImport = {
                appendEntered.countDown()
                releaseAppend.await(5, TimeUnit.SECONDS)
            },
            finishImport = { meta },
            abortImport = { abortCalls.incrementAndGet() },
            elapsed = { 0L },
        )
        val appendDone = CountDownLatch(1)
        val worker = thread(name = "download-append-test") {
            download.append(byteArrayOf(1))
            appendDone.countDown()
        }
        assertTrue(appendEntered.await(1, TimeUnit.SECONDS))

        val cancelReturned = CountDownLatch(1)
        val canceller = thread(name = "download-cancel-test") {
            download.cancel()
            cancelReturned.countDown()
        }
        assertTrue("cancel() blocked on the disk lock", cancelReturned.await(1, TimeUnit.SECONDS))
        assertEquals(1, cancelCalls.get())
        assertEquals("cancel() must not perform disk abort on the caller thread", 0, abortCalls.get())

        releaseAppend.countDown()
        assertTrue(appendDone.await(1, TimeUnit.SECONDS))
        worker.join(1_000)
        canceller.join(1_000)

        val disposed = CountDownLatch(1)
        thread(name = "download-dispose-test") {
            download.dispose()
            disposed.countDown()
        }
        assertTrue(disposed.await(1, TimeUnit.SECONDS))
        assertEquals(1, abortCalls.get())
        download.dispose()
        assertEquals("dispose is idempotent", 1, abortCalls.get())
    }

    @Test
    fun finishAfterCancelAbortsWithoutFinalizing() {
        val abortCalls = AtomicInteger()
        val finishCalls = AtomicInteger()
        val download = RecordingDownload(
            generation = 1L,
            requestId = "request-2",
            meta = meta,
            totalBytes = 10L,
            cancelClient = {},
            appendImport = {},
            finishImport = { finishCalls.incrementAndGet(); meta },
            abortImport = { abortCalls.incrementAndGet() },
            elapsed = { 0L },
        )
        download.cancel()
        assertNull(download.finish(ok = true))
        assertEquals(0, finishCalls.get())
        assertEquals(1, abortCalls.get())
        download.dispose()
        assertEquals(1, abortCalls.get())
    }

    @Test
    fun failedFinishAbortsOnceAndDisposeAfterSuccessKeepsFile() {
        val abortCalls = AtomicInteger()
        val failing = RecordingDownload(
            generation = 1L,
            requestId = "request-3",
            meta = meta,
            totalBytes = 10L,
            cancelClient = {},
            appendImport = {},
            finishImport = { throw IllegalStateException("store failed") },
            abortImport = { abortCalls.incrementAndGet() },
            elapsed = { 0L },
        )
        assertNull(failing.finish(ok = true))
        assertEquals(1, abortCalls.get())
        failing.dispose()
        assertEquals(1, abortCalls.get())

        val successAborts = AtomicInteger()
        val successful = RecordingDownload(
            generation = 2L,
            requestId = "request-4",
            meta = meta,
            totalBytes = 10L,
            cancelClient = {},
            appendImport = {},
            finishImport = { meta },
            abortImport = { successAborts.incrementAndGet() },
            elapsed = { 0L },
        )
        assertSame(meta, successful.finish(ok = true))
        successful.dispose()
        assertEquals("dispose after successful finish must not delete the recording", 0, successAborts.get())
    }

    @Test
    fun progressUpdatesAfterAppendAndUsesActiveTimeForIdleWindow() {
        var now = 100L
        val download = RecordingDownload(
            generation = 1L,
            requestId = "request-5",
            meta = meta,
            totalBytes = 10L,
            cancelClient = {},
            appendImport = {},
            finishImport = { meta },
            abortImport = {},
            elapsed = { now },
        )
        assertEquals(100L, download.startedAt)
        now = 250L
        assertTrue(download.append(byteArrayOf(1)))
        assertEquals(250L, download.progressAt.get())
    }

    @Test
    fun delayedOfferTransferSharesOverallDeadlineFromFetch() {
        val fetchedAt = 1_000L
        val offerAt = 31_000L
        var now = offerAt
        val download = RecordingDownload(
            generation = 1L,
            requestId = "request-delayed-offer",
            meta = meta,
            totalBytes = 1024L * 1024L,
            cancelClient = {},
            appendImport = {},
            finishImport = { meta },
            abortImport = {},
            elapsed = { now },
            startedAt = fetchedAt,
            initialProgressAt = offerAt,
        )
        assertEquals(fetchedAt, download.startedAt)
        assertEquals(offerAt, download.progressAt.get())
        val clock = RecordingDownloadClock(download.startedAt, download.totalBytes, download.progressAt.get())
        val progressed = clock.withProgress(fetchedAt + 49_000L)
        assertFalse(progressed.expired(fetchedAt + 51_999L))
        assertTrue("offer wait must count against the overall transfer deadline", progressed.expired(fetchedAt + 52_000L))

        // The 30-second idle window starts at offer/active time, not at the fetch request.
        val idle = RecordingDownloadClock(startedAt = 0L, totalBytes = 1024L * 1024L, lastProgressAt = 5_000L)
        assertFalse(idle.expired(34_999L))
        assertTrue(idle.expired(35_000L))
    }

    @Test
    fun capabilityRemovalOrDisconnectRequiresReset() {
        assertTrue(recordingCapabilityReset(recordingsSupported = false, connected = true))
        assertTrue(recordingCapabilityReset(recordingsSupported = true, connected = false))
        assertTrue(recordingCapabilityReset(recordingsSupported = false, connected = false))
        assertFalse(recordingCapabilityReset(recordingsSupported = true, connected = true))
    }

    @Test
    fun forgetCancelsRecordingsBeforeClearingStoredData() {
        val order = mutableListOf<String>()
        val result = afterCancellingRecordings(
            cancel = { order += "cancel" },
            clear = { order += "clear"; "cleared" },
        )
        assertEquals("cleared", result)
        assertEquals(listOf("cancel", "clear"), order)
    }
}
