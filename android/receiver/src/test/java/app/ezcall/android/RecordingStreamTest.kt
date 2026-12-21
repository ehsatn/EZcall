package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import javax.crypto.spec.SecretKeySpec

class RecordingStreamTest {
    private val key = SecretKeySpec(ByteArray(32) { 5 }, "AES")

    private class TrackingSink(
        private val failCloseTimes: Int = 0,
        private val failWriteAt: Int = -1,
    ) : OutputStream() {
        val bytes = ByteArrayOutputStream()
        var closes = 0
        private var writes = 0
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            writes++
            if (writes == failWriteAt) throw IOException("write failed")
            bytes.write(b, off, len)
        }
        override fun close() {
            closes++
            if (closes <= failCloseTimes) throw IOException("close failed")
        }
    }

    @Test
    fun failedFlushStillClosesSinkAndMarksStreamClosed() {
        // Header write is #1; final chunk length write is #2; ciphertext write is #3.
        val sink = TrackingSink(failWriteAt = 3)
        val stream = EncryptedRecordingOutputStream(sink, key)
        stream.write(byteArrayOf(1, 2, 3))
        assertTrue(runCatching { stream.close() }.isFailure)
        assertEquals(1, sink.closes)
        assertTrue("repeated close after failed flush is idempotent", runCatching { stream.close() }.isSuccess)
        assertEquals(1, sink.closes)
    }

    @Test
    fun failedSinkCloseIsRetryableWithoutDuplicatingFinalChunk() {
        val sink = TrackingSink(failCloseTimes = 1)
        val stream = EncryptedRecordingOutputStream(sink, key)
        stream.write(byteArrayOf(1, 2, 3, 4, 5))
        assertTrue(runCatching { stream.close() }.isFailure)
        assertEquals(1, sink.closes)

        stream.close()
        assertEquals(2, sink.closes)
        val expected = RecordingChunkCipher.HEADER_BYTES + 4 + (5 + RecordingChunkCipher.TAG_BYTES)
        assertEquals(expected, sink.bytes.size())
        stream.close()
        assertEquals(2, sink.closes)
        assertEquals(expected, sink.bytes.size())
    }

    @Test
    fun closeEmitsFinalShortChunkOnce() {
        val sink = TrackingSink()
        val stream = EncryptedRecordingOutputStream(sink, key)
        stream.write(ByteArray(7) { 1 })
        stream.close()
        val expected = RecordingChunkCipher.HEADER_BYTES + 4 + (7 + RecordingChunkCipher.TAG_BYTES)
        assertEquals(expected, sink.bytes.size())
        assertFalse(sink.bytes.size() == 0)
    }
}
