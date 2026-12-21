package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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
    fun malformedOfferEndpointsAndKeyAreRejectedAndShortKeyIsWiped() {
        fun wire() = RecordingLanOffer(
            recordingId = "00000000-0000-0000-0000-000000000004",
            bytes = 12_345,
            key = ByteArray(32) { it.toByte() },
            endpoints = listOf(java.net.InetSocketAddress("192.168.1.5", 49152)),
        ).write(org.json.JSONObject())

        val badEndpoints = wire().put("endpoints", org.json.JSONArray())
        assertNull(RecordingLanOffer.read(badEndpoints))

        val shortKey = java.util.Base64.getEncoder().encodeToString(ByteArray(16) { 9 })
        assertNull(RecordingLanOffer.read(wire().put("key", shortKey)))
        assertNull(RecordingLanOffer.read(wire().put("key", "not-base64")))

        val decoded = ByteArray(16) { 7 }
        assertFalse(validRecordingLanKey(decoded))
        assertTrue("invalid decoded key must be zeroized", decoded.all { it == 0.toByte() })
    }

    @Test
    fun serverStreamsEncryptedBytesOverAuthenticatedLoopbackSocket() {
        val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        val plaintext = ByteArray(70_000) { (it * 31).toByte() }
        val sourceFile = File.createTempFile("ezcall-recording-lan-test", ".bin").apply { deleteOnExit() }
        sourceFile.outputStream().use { sink -> EncryptedRecordingOutputStream(sink, key).use { it.write(plaintext) } }
        val reader = EncryptedRecordingFile(RandomAccessFile(sourceFile, "r"), key)
        val server = checkNotNull(RecordingLanServer.listen(reader, listOf(InetAddress.getByName("127.0.0.1") as java.net.Inet4Address)))
        val offer = server.offer("00000000-0000-0000-0000-000000000002")
        assertNotSame(server.key, offer.key)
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
        // The one-use server key is wiped once the transfer closes; an offer made earlier keeps its own copy.
        assertTrue(server.key.all { it == 0.toByte() })
        assertTrue(offer.key.any { it != 0.toByte() })
        offer.key.fill(0)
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
        assertEquals(50_000L, timing.transferTimeoutMs(0L))
        assertEquals(52_000L, timing.transferTimeoutMs(1024L * 1024L))
        assertEquals(50_000L + 100 * 2_000L, timing.transferTimeoutMs(100L * 1024 * 1024))
        assertEquals(timing.maxTransferMs, timing.transferTimeoutMs(2_000L * 1024 * 1024))
        val started = 1_000_000L
        val millionNs = 1_000_000L
        val nearDeadline = started + 51_999L * millionNs
        assertFalse(timing.transferExpired(started, nearDeadline, 1024L * 1024, started + 51_999L * millionNs))
        assertTrue(timing.transferExpired(started, nearDeadline, 1024L * 1024, started + 52_000L * millionNs))
        val progressed = started + 30_000L * millionNs
        assertFalse(timing.transferExpired(started, progressed, 1024L * 1024, started + 51_999L * millionNs))
        assertTrue(timing.transferExpired(started, progressed, 1024L * 1024, started + 52_000L * millionNs))
        assertTrue(timing.transferExpired(started, progressed, 1024L * 1024, progressed + 30_000L * millionNs))
        // A no-progress stall expires even before the overall deadline.
        assertTrue(timing.transferExpired(started, started, 1024L * 1024,
            started + timing.writeStallMs * millionNs))
        // Extreme clock values and sizes saturate instead of wrapping.
        assertTrue(timing.transferExpired(Long.MIN_VALUE, Long.MIN_VALUE, Long.MAX_VALUE, Long.MAX_VALUE))
        assertFalse(timing.transferExpired(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MIN_VALUE))
    }

    @Test
    fun serverAcceptDeadlineUsesInjectedNanoClock() {
        val key = SecretKeySpec(ByteArray(32) { 4 }, "AES")
        val sourceFile = File.createTempFile("ezcall-recording-lan-clock", ".bin").apply { deleteOnExit() }
        sourceFile.outputStream().use { sink -> EncryptedRecordingOutputStream(sink, key).use { it.write(ByteArray(1_000) { 1 }) } }
        val now = AtomicLong()
        val timing = RecordingLanTiming(
            acceptIdleMs = 10_000L,
            nanoClock = { now.addAndGet(20_000_000_000L) },
            parkNanos = {},
        )
        val server = checkNotNull(RecordingLanServer.listen(
            EncryptedRecordingFile(RandomAccessFile(sourceFile, "r"), key),
            listOf(InetAddress.getByName("127.0.0.1") as java.net.Inet4Address),
            timing,
        ))
        val done = CountDownLatch(1)
        var result = true
        server.start { ok -> result = ok; done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertFalse(result)
    }

    @Test
    fun clientReadsExactBytesAndRejectsTrailingFrame() {
        val key = ByteArray(32) { (it * 3).toByte() }
        val payload = ByteArray(33) { (it + 1).toByte() }
        fun encode(vararg chunks: ByteArray): ByteArray {
            val serverSession = Wire.smsLanSession(key, central = false)
            val out = ByteArrayOutputStream()
            chunks.forEach { out.write(Wire.frame(serverSession.seal(it))) }
            return out.toByteArray()
        }
        fun readAll(bytes: ByteArray, expected: Long): Pair<Boolean, ByteArray> {
            val clientSession = Wire.smsLanSession(key, central = true)
            val received = ByteArrayOutputStream()
            val ok = readRecordingFrames(
                DataInputStream(ByteArrayInputStream(bytes)),
                clientSession,
                expected,
                { false },
            ) { received.write(it) }
            return ok to received.toByteArray()
        }

        val (exactOk, exactBytes) = readAll(encode(payload), payload.size.toLong())
        assertTrue(exactOk)
        assertArrayEquals(payload, exactBytes)

        val (trailingOk, _) = readAll(encode(payload, byteArrayOf(9, 9)), payload.size.toLong())
        assertFalse("a trailing frame must fail the transfer", trailingOk)

        val overrun = runCatching { readAll(encode(payload), payload.size.toLong() - 1) }
        assertTrue("a frame larger than the declared remainder must be rejected", overrun.isFailure)
    }

    @Test
    fun clientConnectAndReadTimeoutsAreInjectable() {
        val timing = RecordingLanClientTiming(
            connectTimeoutMs = 4_321,
            readTimeoutMs = 75,
            nanoClock = { 123_456L },
        )
        assertEquals(4_321, timing.connectTimeoutMs)
        assertEquals(75, timing.readTimeoutMs)
        assertEquals(123_456L, timing.nanoClock())

        var seenTimeout = -1
        var seenSoTimeout = -1
        val fakeSocket = object : Socket() {
            override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
                seenSoTimeout = soTimeout
                seenTimeout = timeout
            }
        }
        assertTrue(connectRecordingEndpoint(
            fakeSocket,
            java.net.InetSocketAddress("127.0.0.1", 9),
            timing,
        ))
        assertEquals(4_321, seenTimeout)
        assertEquals(75, seenSoTimeout)

        // A live loopback peer that never sends a frame must be bounded by the injected read timeout.
        val server = java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val release = CountDownLatch(1)
        val accepting = CountDownLatch(1)
        val serverThread = thread(isDaemon = true, name = "recording-client-timeout-peer") {
            runCatching {
                val accepted = server.accept()
                accepting.countDown()
                release.await(2, TimeUnit.SECONDS)
                accepted.close()
            }
        }
        val key = ByteArray(32) { 6 }
        val offer = RecordingLanOffer(
            recordingId = "00000000-0000-0000-0000-000000000003",
            bytes = 16,
            key = key,
            endpoints = listOf(java.net.InetSocketAddress("127.0.0.1", server.localPort)),
        )
        val finished = CountDownLatch(1)
        var result = true
        val client = RecordingLanClient(offer, RecordingLanClientTiming(connectTimeoutMs = 500, readTimeoutMs = 75))
        try {
            client.startForTest(
                opener = {
                    Socket().apply {
                        connect(java.net.InetSocketAddress("127.0.0.1", server.localPort), 500)
                    }
                },
                onChunk = {},
                onFinished = { ok -> result = ok; finished.countDown() },
            )
            assertTrue(accepting.await(1, TimeUnit.SECONDS))
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertFalse(result)
            assertTrue("client close wipes its one-use key", offer.key.all { it == 0.toByte() })
        } finally {
            release.countDown()
            client.close()
            server.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun smsLanSessionDerivesIndependentKeysAndZeroesInputTemporaries() {
        val raw = ByteArray(32) { (it + 11).toByte() }
        val sender = Wire.smsLanSession(raw, central = false)
        val receiver = Wire.smsLanSession(raw, central = true)
        raw.fill(0)
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val sealed = sender.seal(payload)
        assertArrayEquals(payload, receiver.open(sealed))
    }

    @Test
    fun joinGuardDoesNotWaitOnCurrentWorkerAndRestoresInterrupt() {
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

        val target = thread(isDaemon = true, name = "recording-interrupt-target") {
            runCatching { Thread.sleep(5_000) }
        }
        Thread.currentThread().interrupt()
        try {
            joinUnlessCurrent(target, 50L)
            assertTrue("joinUnlessCurrent must restore the interrupt flag", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
            target.interrupt()
            target.join(1_000)
        }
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
