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
}
