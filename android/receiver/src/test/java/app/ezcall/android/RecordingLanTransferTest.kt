package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class RecordingLanTransferTest {
    @Test
    fun offerRoundTripValidatesScope() {
        val offer = RecordingLanOffer(
            recordingId = "00000000-0000-0000-0000-000000000001",
            bytes = 12_345,
            key = ByteArray(32) { it.toByte() },
            endpoints = listOf(java.net.InetSocketAddress("192.168.1.5", 49152)),
        )
        val wire = offer.write(org.json.JSONObject())
        val parsed = RecordingLanOffer.read(wire) ?: error("offer rejected")
        assertEquals(offer.recordingId, parsed.recordingId)
        assertEquals(offer.bytes, parsed.bytes)
        assertArrayEquals(offer.key, parsed.key)
        assertEquals(offer.endpoints, parsed.endpoints)
        wire.put("bytes", 0)
        assertEquals(null, RecordingLanOffer.read(wire))
    }

    @Test
    fun serverStreamsEncryptedBytesOverAuthenticatedLoopbackSocket() {
        val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        val plaintext = ByteArray(70_000) { (it * 31).toByte() }
        val sourceFile = File.createTempFile("ezcall-recording-lan-test", ".bin").apply { deleteOnExit() }
        sourceFile.outputStream().use { sink -> EncryptedRecordingOutputStream(sink, key).use { it.write(plaintext) } }
        val reader = EncryptedRecordingFile(RandomAccessFile(sourceFile, "r"), key)
        val server = checkNotNull(RecordingLanServer.listen(reader, listOf(InetAddress.getByName("127.0.0.1") as java.net.Inet4Address)))
        val done = CountDownLatch(1)
        var result = false
        server.start { ok -> result = ok; done.countDown() }
        val session = Wire.smsLanSession(server.key, central = true)
        Socket().use { socket ->
            socket.soTimeout = 5_000
            socket.connect(server.endpoints.single(), 3_000)
            val output = socket.getOutputStream()
            output.write(Wire.frame(session.seal(byteArrayOf())))
            output.flush()
            val input = DataInputStream(socket.getInputStream())
            val received = ByteArrayOutputStream()
            while (received.size() < plaintext.size) {
                val size = input.readInt()
                require(size in 25..Wire.MAX_FRAME)
                val sealed = ByteArray(size).also(input::readFully)
                received.write(session.open(sealed))
            }
            assertArrayEquals(plaintext, received.toByteArray())
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(result)
        // The one-use server key is wiped once the transfer closes.
        assertTrue(server.key.all { it == 0.toByte() })
    }

    @Test
    fun serverRejectsWrongKeyWithoutLeakingData() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val sourceFile = File.createTempFile("ezcall-recording-lan-bad", ".bin").apply { deleteOnExit() }
        sourceFile.outputStream().use { sink -> EncryptedRecordingOutputStream(sink, key).use { it.write(ByteArray(1_000) { 9 }) } }
        val server = checkNotNull(RecordingLanServer.listen(
            EncryptedRecordingFile(RandomAccessFile(sourceFile, "r"), key),
            listOf(InetAddress.getByName("127.0.0.1") as java.net.Inet4Address),
        ))
        val done = CountDownLatch(1)
        var result = true
        server.start { ok -> result = ok; done.countDown() }
        val wrong = Wire.smsLanSession(ByteArray(32) { 2 }, central = true)
        Socket().use { socket ->
            socket.soTimeout = 5_000
            socket.connect(server.endpoints.single(), 3_000)
            socket.getOutputStream().write(Wire.frame(wrong.seal(byteArrayOf())))
            socket.getOutputStream().flush()
            assertEquals(-1, runCatching { socket.getInputStream().read() }.getOrDefault(-1))
        }
        // A failed handshake returns to accepting until the server is closed or its idle timeout.
        server.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertFalse(result)
    }

    @Test
    fun lanTimingScalesWithSizeAndCapsOverall() {
        val timing = RecordingLanTiming()
        assertEquals(30_000L, timing.transferTimeoutMs(0L))
        assertEquals(32_000L, timing.transferTimeoutMs(1024L * 1024L))
        assertEquals(30_000L + 100 * 2_000L, timing.transferTimeoutMs(100L * 1024 * 1024))
        assertEquals(timing.maxTransferMs, timing.transferTimeoutMs(2_000L * 1024 * 1024))
        val started = 1_000_000L
        val millionNs = 1_000_000L
        val nearDeadline = started + 31_999L * millionNs
        assertFalse(timing.transferExpired(started, nearDeadline, 1024L * 1024, started + 31_999L * millionNs))
        assertTrue(timing.transferExpired(started, nearDeadline, 1024L * 1024, started + 32_000L * millionNs))
        val progressed = started + 30_000L * millionNs
        assertFalse(timing.transferExpired(started, progressed, 1024L * 1024, started + 31_000L * millionNs))
        assertTrue(timing.transferExpired(started, progressed, 1024L * 1024, started + 32_000L * millionNs))
        // A no-progress stall expires even before the overall deadline.
        assertTrue(timing.transferExpired(started, started, 1024L * 1024,
            started + timing.writeStallMs * millionNs))
    }

    @Test
    fun joinGuardDoesNotWaitOnCurrentWorker() {
        val done = CountDownLatch(1)
        var elapsedMs = Long.MAX_VALUE
        val worker = thread(name = "recording-self-join-test") {
            val started = System.nanoTime()
            joinUnlessCurrent(Thread.currentThread(), 2_000L)
            elapsedMs = (System.nanoTime() - started) / 1_000_000L
            done.countDown()
        }
        assertTrue("self join guard blocked the worker", done.await(1, TimeUnit.SECONDS))
        assertTrue("self join waited ${elapsedMs}ms", elapsedMs < 500)
        worker.join(1_000)
    }

    @Test
    fun serverAbandonsClientThatStopsReading() {
        val key = SecretKeySpec(ByteArray(32) { 5 }, "AES")
        val plaintext = ByteArray(4 * 1024 * 1024) { (it * 17).toByte() }
        val sourceFile = File.createTempFile("ezcall-recording-lan-stall", ".bin").apply { deleteOnExit() }
        sourceFile.outputStream().use { sink -> EncryptedRecordingOutputStream(sink, key).use { it.write(plaintext) } }
        val timing = RecordingLanTiming(
            acceptIdleMs = 1_500L,
            writeStallMs = 250L,
            baseTransferMs = 5_000L,
            maxTransferMs = 5_000L,
            pollMs = 25L,
        )
        val server = checkNotNull(RecordingLanServer.listen(
            EncryptedRecordingFile(RandomAccessFile(sourceFile, "r"), key),
            listOf(InetAddress.getByName("127.0.0.1") as java.net.Inet4Address),
            timing,
        ))
        val done = CountDownLatch(1)
        var result = true
        server.start { ok -> result = ok; done.countDown() }
        val session = Wire.smsLanSession(server.key, central = true)
        Socket().use { socket ->
            socket.receiveBufferSize = 4_096
            socket.soTimeout = 3_000
            socket.connect(server.endpoints.single(), 3_000)
            socket.getOutputStream().write(Wire.frame(session.seal(byteArrayOf())))
            socket.getOutputStream().flush()
            // Deliberately stop reading; the server watchdog must close the stalled connection.
            assertTrue("stalled client pinned the server worker", done.await(5, TimeUnit.SECONDS))
            assertFalse(result)
        }
    }
}
