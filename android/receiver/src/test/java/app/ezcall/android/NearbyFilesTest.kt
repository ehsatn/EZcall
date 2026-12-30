package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.file.Files
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NearbyFilesTest {
    private val loopback = listOf(InetAddress.getByName("127.0.0.1") as Inet4Address)

    @Test fun transferBothWaysOverAuthenticatedSocket() {
        for (size in listOf(1, 16_384, 65_539, NearbyFiles.LIMIT)) {
            for (upload in listOf(true, false)) {
                val expected = ByteArray(size) { (it * 31 + 1).toByte() }
                val hosted = if (upload) ByteArray(size) else expected
                val downloaded = ByteArrayOutputStream()
                val server = checkNotNull(RecordingLanServer.file(hosted, upload, loopback))
                val offer = server.offer(UUID.randomUUID().toString())
                val client = RecordingLanClient(offer, upload = expected.takeIf { upload })
                val done = CountDownLatch(2)
                var sent = false
                var received = false
                server.start { sent = it; done.countDown() }
                client.startForTest({ Socket().apply { connect(offer.endpoints.single(), 3_000) } },
                    { downloaded.write(it) }, { received = it; done.countDown() })
                assertTrue(done.await(15, TimeUnit.SECONDS))
                assertTrue("size=$size upload=$upload", sent && received)
                assertArrayEquals(expected, if (upload) hosted else downloaded.toByteArray())
                assertTrue(server.key.all { it == 0.toByte() })
                assertTrue(offer.key.all { it == 0.toByte() })
            }
        }
    }

    @Test fun resumeAfterPartialSocketLossBothDirections() {
        val dir = Files.createTempDirectory("nearby-test").toFile()
        try {
            val original = ByteArray(9 * 1024 * 1024 + 17) { (it * 31 + it / 1024).toByte() }
            val (source, digest) = FileParts.stage(dir, original.inputStream())
            for (upload in listOf(false, true)) {
                val destination = FileParts.temp(dir)
                val id = UUID.randomUUID().toString()
                var interrupted = false
                var offset = 0
                var failedKey: ByteArray? = null
                while (offset < original.size) {
                    val count = FileParts.length(original.size, offset)
                    val block = FileParts.load(source, offset, count)
                    val payload = if (upload) ByteArray(count) else block
                    val server = checkNotNull(RecordingLanServer.file(payload, upload, loopback))
                    val offer = server.offer(id)
                    failedKey?.let { assertFalse(it.contentEquals(offer.key)) }
                    val serverDone = CountDownLatch(1)
                    var served = false
                    server.start { served = it; serverDone.countDown() }
                    fun connect() = Socket().apply { connect(offer.endpoints.single(), 3000); soTimeout = 5000 }
                    if (offset == FileParts.BLOCK && !interrupted) {
                        interrupted = true
                        failedKey = offer.key.copyOf()
                        connect().use { socket ->
                            val session = Wire.smsLanSession(offer.key, central = true)
                            val output = socket.getOutputStream()
                            output.write(Wire.frame(session.seal(byteArrayOf())))
                            val input = DataInputStream(socket.getInputStream())
                            val first = session.open(ByteArray(input.readInt()).also(input::readFully))
                            if (upload) {
                                assertArrayEquals(byteArrayOf(1), first)
                                output.write(Wire.frame(session.seal(block.copyOf(8192))))
                            } else assertArrayEquals(block.copyOf(first.size), first)
                            socket.setSoLinger(true, 0)
                        }
                        assertTrue(serverDone.await(10, TimeUnit.SECONDS))
                        assertEquals(offset.toLong(), destination.length())
                        continue
                    }
                    val received = ByteArrayOutputStream()
                    val ready = CountDownLatch(1)
                    var ok = false
                    RecordingLanClient(offer, upload = block.takeIf { upload }).startForTest(::connect,
                        { received.write(it) }, { ok = it; ready.countDown() })
                    assertTrue(ready.await(10, TimeUnit.SECONDS))
                    assertTrue(serverDone.await(10, TimeUnit.SECONDS))
                    assertTrue(ok && served)
                    val bytes = if (upload) payload else received.toByteArray()
                    FileParts.store(destination, offset, bytes, original.size, digest)
                    offset += count
                }
                assertTrue(interrupted)
                assertArrayEquals(original, destination.readBytes())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun rejectInvalidOffsetsGapsAndCorruptContent() {
        val dir = Files.createTempDirectory("nearby-bounds").toFile()
        try {
            assertEquals(1, FileParts.length(FileParts.MAX - FileParts.BLOCK + 1, FileParts.MAX - FileParts.BLOCK))
            for (offset in listOf(-1, 1, FileParts.MAX)) {
                assertTrue(runCatching { FileParts.length(FileParts.MAX, offset) }.isFailure)
            }
            assertTrue(runCatching { FileParts.length(FileParts.MAX + 1, 0) }.isFailure)
            val file = FileParts.temp(dir)
            val hash = "0".repeat(64)
            assertTrue(runCatching { FileParts.store(file, FileParts.BLOCK, byteArrayOf(0), FileParts.BLOCK + 1, hash) }.isFailure)
            assertTrue(runCatching { FileParts.store(file, 0, byteArrayOf(1), 1, hash) }.isFailure)
            assertTrue(runCatching { FileParts.stage(dir, byteArrayOf().inputStream()) }.isFailure)
        } finally { dir.deleteRecursively() }
    }

    @Test fun fileSizeAndNamesAreBounded() {
        for (size in listOf(0, NearbyFiles.LIMIT + 1)) {
            assertTrue(runCatching { RecordingLanServer.file(ByteArray(size), true, loopback) }
                .exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals("file", NearbyFiles.cleanName(" ../\\:..\t"))
        assertEquals("sample.txt", NearbyFiles.cleanName("../sample\u202e.txt"))
        assertEquals(100, NearbyFiles.cleanName("a".repeat(240)).length)
        assertFalse(NearbyFiles.validId("../file"))
        assertTrue(NearbyFiles.validId(UUID.randomUUID().toString()))
    }
}
