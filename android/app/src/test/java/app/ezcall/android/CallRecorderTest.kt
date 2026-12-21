package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

class CallRecorderTest {
    private val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")

    private class FakeEncoder(
        private val packets: List<ByteArray>,
        private val onEncode: () -> Unit = {},
    ) : Opus.CallEncoder {
        val releases = AtomicInteger()
        override fun encode(pcm: ByteArray): List<ByteArray> {
            onEncode()
            return packets
        }
        override fun release() {
            releases.incrementAndGet()
        }
    }

    private class FlakyStorage(private val delegate: RecordingIndexStorage) : RecordingIndexStorage {
        var failWrite = false
        override fun exists(): Boolean = delegate.exists()
        override fun readFully(): ByteArray = delegate.readFully()
        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("disk full")
            delegate.write(bytes)
        }
        override fun delete() = delegate.delete()
    }

    private fun tempStore(storage: RecordingIndexStorage? = null): Pair<File, RecordingStore> {
        val directory = Files.createTempDirectory("ezcall-recorder-test").toFile().apply { deleteOnExit() }
        val index = storage ?: FileRecordingIndexStorage(File(directory, "index.ezidx"))
        return directory to RecordingStore(directory, { key }, index)
    }

    private fun tickingClock(): () -> Long {
        var now = 0L
        return { now += 20L; now }
    }

    @Test
    fun finishFailureAfterEncodingEmitsFailedNotFinished() {
        val directory = Files.createTempDirectory("ezcall-recorder-fail").toFile().apply { deleteOnExit() }
        val storage = FlakyStorage(FileRecordingIndexStorage(File(directory, "index.ezidx"))).apply { failWrite = true }
        val store = RecordingStore(directory, { key }, storage)
        val encoded = CountDownLatch(1)
        val encoder = FakeEncoder(listOf(byteArrayOf(1, 2, 3))) { encoded.countDown() }
        val status = AtomicReference<CallRecorder.Status?>()
        val done = CountDownLatch(1)
        val recorder = CallRecorder(
            context = null,
            store = store,
            encoderFactory = { encoder },
            elapsed = tickingClock(),
            onState = {
                status.set(it)
                done.countDown()
            },
        )
        assertTrue(recorder.start("call-1", "+10000000000", "Test", "out", 0) is CallRecorder.StartResult.Started)
        assertTrue(encoded.await(1, TimeUnit.SECONDS))
        recorder.stop("call-1", waitMs = 1_000L)
        assertTrue(done.await(1, TimeUnit.SECONDS))

        assertTrue("finish failure must emit Failed, not Finished(meta=null)", status.get() is CallRecorder.Status.Failed)
        assertFalse(recorder.busy)
        assertEquals(1, encoder.releases.get())
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".ezrec") })
    }

    @Test
    fun zeroEncodedPacketsStillEmitsFinishedWithNullMeta() {
        val (directory, store) = tempStore()
        val encodedTwice = CountDownLatch(2)
        val encodeCalls = AtomicInteger()
        val encoder = FakeEncoder(emptyList()) {
            if (encodeCalls.incrementAndGet() >= 2) encodedTwice.countDown()
        }
        val status = AtomicReference<CallRecorder.Status?>()
        val done = CountDownLatch(1)
        val recorder = CallRecorder(
            context = null,
            store = store,
            encoderFactory = { encoder },
            elapsed = tickingClock(),
            onState = {
                status.set(it)
                done.countDown()
            },
        )
        assertTrue(recorder.start("call-1", "+10000000000", "Test", "out", 0) is CallRecorder.StartResult.Started)
        assertTrue(encodedTwice.await(1, TimeUnit.SECONDS))
        recorder.stop("call-1", waitMs = 1_000L)
        assertTrue(done.await(1, TimeUnit.SECONDS))

        val result = status.get()
        assertTrue(result is CallRecorder.Status.Finished)
        assertNull((result as CallRecorder.Status.Finished).meta)
        assertFalse(recorder.busy)
        assertEquals(1, encoder.releases.get())
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".ezrec") })
    }

    @Test
    fun secondStartReturnsDistinctBusyResult() {
        val (_, store) = tempStore()
        val encoder = FakeEncoder(emptyList())
        val done = CountDownLatch(1)
        val factoryCalls = AtomicInteger()
        val recorder = CallRecorder(
            context = null,
            store = store,
            encoderFactory = { factoryCalls.incrementAndGet(); encoder },
            elapsed = tickingClock(),
            onState = { if (it !is CallRecorder.Status.Recording) done.countDown() },
        )
        assertTrue(recorder.start("call-1", "+10000000000", "Test", "out", 0) is CallRecorder.StartResult.Started)
        val second = recorder.start("call-1", "+10000000000", "Test", "out", 0)
        assertEquals(CallRecorder.StartResult.Busy, second)
        assertEquals(1, factoryCalls.get())
        recorder.stop("call-1", waitMs = 1_000L)
        assertTrue(done.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun threadStartFailureReleasesEncoderAndAbortsRecording() {
        val (directory, store) = tempStore()
        val encoder = FakeEncoder(emptyList())
        val recorder = CallRecorder(
            context = null,
            store = store,
            encoderFactory = { encoder },
            elapsed = tickingClock(),
            onState = {},
            threadFactory = { runnable ->
                object : Thread(runnable, "recording-start-failure") {
                    override fun start() {
                        throw IllegalStateException("no thread")
                    }
                }
            },
        )
        val result = recorder.start("call-1", "+10000000000", "Test", "out", 0)
        assertEquals(CallRecorder.StartResult.Failed, result)
        assertFalse("failed start must not leave the recorder busy", recorder.busy)
        assertEquals(1, encoder.releases.get())
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".ezrec") })
    }
}
