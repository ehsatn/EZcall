package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Random
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class RecordingCoreTest {
    @Test
    fun oggCrcMatchesStandardCheckValue() {
        assertEquals(0x89A1897F.toInt(), OggOpusWriter.oggCrcForTest("123456789".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun oggWriterProducesValidOpusPages() {
        val packets = List(60) { index -> ByteArray(if (index % 7 == 0) 300 else 40) { (index + it).toByte() } }
        val out = ByteArrayOutputStream()
        val writer = OggOpusWriter(out, serial = 0x12345678, maxPagePackets = 25)
        packets.forEach { writer.writePacket(it) }
        writer.finish()
        val bytes = out.toByteArray()

        val pages = parsePages(bytes)
        assertEquals(2, pages.first().headerType and 2)
        assertEquals(4, pages[pages.size - 1].headerType and 4)
        assertEquals(0x12345678, pages.first().serial)
        assertEquals(pages.indices.toList(), pages.map { it.sequence })
        assertTrue(String(pages[0].body, Charsets.US_ASCII).startsWith("OpusHead"))
        assertTrue(String(pages[1].body, Charsets.US_ASCII).startsWith("OpusTags"))

        val recovered = ArrayList<ByteArray>()
        for (page in pages.drop(2)) {
            var bodyOffset = 0
            var packetLength = 0
            var packetStart = 0
            for (segment in page.segments) {
                if (packetLength == 0) packetStart = bodyOffset
                packetLength += segment
                bodyOffset += segment
                if (segment < 255) {
                    recovered.add(page.body.copyOfRange(packetStart, packetStart + packetLength))
                    packetLength = 0
                }
            }
            assertEquals(page.body.size, bodyOffset)
            assertEquals(0, packetLength)
        }
        assertEquals(packets.size, recovered.size)
        packets.forEachIndexed { index, packet -> assertArrayEquals(packet, recovered[index]) }
        assertEquals(packets.size * Opus.FRAME_SAMPLES.toLong(), pages.last().granule)
    }

    @Test
    fun emptyOggStreamEndsWithEosPage() {
        val out = ByteArrayOutputStream()
        OggOpusWriter(out, serial = 7).finish()
        val pages = parsePages(out.toByteArray())
        assertEquals(3, pages.size)
        assertEquals(4, pages.last().headerType and 4)
        assertEquals(0, pages.last().body.size)
    }

    @Test
    fun chunkedEncryptionRoundTripsAcrossChunksAndOffsets() {
        val random = SecureRandom()
        val key: SecretKey = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
        val data = ByteArray(RecordingChunkCipher.CHUNK_BYTES * 2 + 12_345).also { Random(7).nextBytes(it) }
        val temp = File.createTempFile("ezcall-recording-test", ".bin").apply { deleteOnExit() }
        temp.outputStream().use { sink ->
            EncryptedRecordingOutputStream(sink, key).use { it.write(data) }
        }
        val plainFilePrefix = temp.readBytes().copyOfRange(0, RecordingChunkCipher.HEADER_BYTES)
        assertEquals("EZREC1", String(plainFilePrefix, 0, 6, Charsets.US_ASCII))

        EncryptedRecordingFile(RandomAccessFile(temp, "r"), key).use { reader ->
            assertEquals(data.size.toLong(), reader.size)
            val output = ByteArray(data.size)
            assertEquals(data.size, reader.readAt(0, output, 0, data.size))
            assertArrayEquals(data, output)
            val slice = ByteArray(500)
            assertEquals(500, reader.readAt(70_000, slice, 0, 500))
            assertArrayEquals(data.copyOfRange(70_000, 70_500), slice)
            assertEquals(-1, reader.readAt(data.size.toLong(), slice, 0, 500))
            assertEquals(100, reader.readAt(data.size - 100L, slice, 0, 500))
            assertArrayEquals(data.copyOfRange(data.size - 100, data.size), slice.copyOf(100))
        }
        // Corrupting any byte of an encrypted chunk must fail authentication.
        val corrupted = temp.readBytes()
        corrupted[RecordingChunkCipher.HEADER_BYTES + 10] = (corrupted[RecordingChunkCipher.HEADER_BYTES + 10] + 1).toByte()
        val bad = File.createTempFile("ezcall-recording-bad", ".bin").apply {
            deleteOnExit()
            writeBytes(corrupted)
        }
        EncryptedRecordingFile(RandomAccessFile(bad, "r"), key).use { reader ->
            val threw = runCatching { reader.readAt(0, ByteArray(100), 0, 100) }.isFailure
            assertTrue("tampered chunk must fail GCM authentication", threw)
        }
        val wrongKey: SecretKey = SecretKeySpec(ByteArray(32), "AES")
        EncryptedRecordingFile(RandomAccessFile(temp, "r"), wrongKey).use { reader ->
            assertTrue(runCatching { reader.readAt(0, ByteArray(100), 0, 100) }.isFailure)
        }
    }

    @Test
    fun corruptedTrailingChunkIsIgnored() {
        val key: SecretKey = SecretKeySpec(ByteArray(32) { 3 }, "AES")
        val data = ByteArray(5_000) { it.toByte() }
        val temp = File.createTempFile("ezcall-recording-tail", ".bin").apply { deleteOnExit() }
        temp.outputStream().use { sink ->
            EncryptedRecordingOutputStream(sink, key).use { it.write(data) }
        }
        temp.appendBytes(byteArrayOf(1, 2, 3, 4, 5))
        EncryptedRecordingFile(RandomAccessFile(temp, "r"), key).use { reader ->
            assertEquals(data.size.toLong(), reader.size)
            val out = ByteArray(data.size)
            assertEquals(data.size, reader.readAt(0, out, 0, out.size))
            assertArrayEquals(data, out)
        }
    }

    @Test
    fun pcmMixerClampsAndPadsMissingInput() {
        val down = ByteArray(CallRecordingPcm.FRAME_BYTES)
        val up = ByteArray(CallRecordingPcm.FRAME_BYTES)
        ByteBuffer.wrap(down).order(ByteOrder.LITTLE_ENDIAN).putShort(0, 30_000)
        ByteBuffer.wrap(up).order(ByteOrder.LITTLE_ENDIAN).putShort(0, 10_000)
        val out = ByteArray(CallRecordingPcm.FRAME_BYTES)
        CallRecordingPcm.mix(down, up, out)
        assertEquals(Short.MAX_VALUE.toInt(), ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt())

        val half = ByteArray(CallRecordingPcm.FRAME_BYTES / 2)
        ByteBuffer.wrap(half).order(ByteOrder.LITTLE_ENDIAN).putShort(0, 500)
        CallRecordingPcm.mix(half, null, out)
        assertEquals(500, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt())
        assertEquals(0, ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).getShort(CallRecordingPcm.FRAME_BYTES - 2).toInt())
    }


    @Test
    fun startupSweepKeepsFinalizedFilesWhenIndexIsUnavailable() {
        val directory = File.createTempFile("ezcall-sweep-unreadable", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val finalized = File(directory, "11111111-1111-1111-1111-111111111111.ezrec").apply { writeBytes(byteArrayOf(1)) }
        val partial = File(directory, "22222222-2222-2222-2222-222222222222.ezrec.part").apply { writeBytes(byteArrayOf(2)) }

        // A failed index load (for example an unavailable vault key) throws and is caught by the sweep.
        val result = sweepRecordingDirectory(directory) {
            throw IllegalStateException("vault key unavailable")
        }

        assertTrue(finalized.exists())
        assertFalse(partial.exists())
        assertEquals(1, result.removedParts)
        assertEquals(0, result.removedRecordings)
    }

    @Test
    fun startupSweepDeletesGenuineOrphansOnlyWithReadableIndex() {
        val directory = File.createTempFile("ezcall-sweep-readable", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val keptId = "33333333-3333-3333-3333-333333333333"
        val orphanId = "44444444-4444-4444-4444-444444444444"
        val kept = File(directory, "$keptId.ezrec").apply { writeBytes(byteArrayOf(1)) }
        val orphan = File(directory, "$orphanId.ezrec").apply { writeBytes(byteArrayOf(2)) }
        val partial = File(directory, "$orphanId.ezrec.part").apply { writeBytes(byteArrayOf(3)) }

        val result = sweepRecordingDirectory(directory, setOf(keptId))

        assertTrue(kept.exists())
        assertFalse(orphan.exists())
        assertFalse(partial.exists())
        assertEquals(1, result.removedParts)
        assertEquals(1, result.removedRecordings)

        val readableEmpty = File(directory, "$keptId.ezrec").also { it.writeBytes(byteArrayOf(4)) }
        sweepRecordingDirectory(directory, emptySet())
        assertFalse(readableEmpty.exists())
    }

    @Test
    fun recordingHalvesClearDropsUnmatchedRawHalf() {
        val halves = CallRecordingPcm.Halves()
        val half = ByteArray(LanPcm.FRAME_BYTES) { 1 }
        val second = ByteArray(LanPcm.FRAME_BYTES) { 2 }
        assertEquals(null, halves.push(half))
        val paired = halves.push(second)
        assertEquals(LanPcm.FRAME_BYTES * 2, paired?.size)
        assertEquals(null, halves.push(half))
        // Clearing on a recording-tap change drops the pending half.
        halves.clear()
        assertEquals(null, halves.push(second))
    }

    @Test
    fun recordingRawModeTransitionDropsPendingHalf() {
        val gate = CallRecordingPcm.RecordingHalvesGate()
        val half = ByteArray(LanPcm.FRAME_BYTES) { 1 }
        val second = ByteArray(LanPcm.FRAME_BYTES) { 2 }
        assertEquals(null, gate.push(half))
        // A non-raw frame in between must clear the pending raw half, so the next raw half starts fresh.
        gate.onRawMode(false)
        gate.onRawMode(true)
        assertEquals(null, gate.push(second))
        val paired = gate.push(half)
        assertEquals(LanPcm.FRAME_BYTES * 2, paired?.size)
        gate.clear()
        assertEquals(null, gate.push(half))
    }

    @Test
    fun recordingTeeRequiresAllowedCallAndMatchingActiveTap() {
        assertTrue(recordsCallAudio(recordable = true, tapCallId = "call-1", callId = "call-1"))
        assertFalse(recordsCallAudio(recordable = true, tapCallId = null, callId = "call-1"))
        assertFalse(recordsCallAudio(recordable = true, tapCallId = "call-2", callId = "call-1"))
        assertFalse(recordsCallAudio(recordable = false, tapCallId = "call-1", callId = "call-1"))
    }

    private class Page(
        val headerType: Int,
        val granule: Long,
        val serial: Int,
        val sequence: Int,
        val segments: IntArray,
        val body: ByteArray,
    )

    private fun parsePages(bytes: ByteArray): List<Page> {
        val pages = ArrayList<Page>()
        var offset = 0
        while (offset < bytes.size) {
            assertEquals("OggS", String(bytes, offset, 4, Charsets.US_ASCII))
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.position(offset + 4)
            assertEquals(0, buffer.get().toInt())
            val headerType = buffer.get().toInt() and 0xff
            val granule = buffer.long
            val serial = buffer.int
            val sequence = buffer.int
            val storedCrc = buffer.int
            val segmentCount = buffer.get().toInt() and 0xff
            val segments = IntArray(segmentCount) { buffer.get().toInt() and 0xff }
            val bodyLength = segments.sum()
            val headerLength = 27 + segmentCount
            val body = bytes.copyOfRange(offset + headerLength, offset + headerLength + bodyLength)
            val page = bytes.copyOfRange(offset, offset + headerLength + bodyLength)
            for (i in 22..25) page[i] = 0
            assertEquals(storedCrc, OggOpusWriter.oggCrcForTest(page))
            pages.add(Page(headerType, granule, serial, sequence, segments, body))
            offset += headerLength + bodyLength
        }
        assertEquals(bytes.size, offset)
        return pages
    }
}
