package app.ezcall.android

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal, allocation-light Ogg Opus muxer for call recordings.
 *
 * One 48 kHz mono Opus stream, one packet per 20 ms frame. Audio packets are batched into pages of
 * up to [MAX_PAGE_PACKETS] packets or [MAX_PAGE_BYTES], limiting Ogg header overhead while keeping a
 * crash loss window below one second. The stream can be decoded by standard Ogg/Opus tools.
 */
internal class OggOpusWriter(
    private val sink: OutputStream,
    serial: Int,
    private val preSkip: Int = Opus.PRE_SKIP,
    private val maxPagePackets: Int = 25,
    private val maxPageBytes: Int = 4_096,
) {
    private var serial = serial
    private var sequence = 0
    private var granule = 0L
    private var packetCount = 0
    private var pageSegments = 0
    private var pageBytes = 0
    private val packets = ArrayList<ByteArray>(maxPagePackets)
    private var finished = false

    init {
        require(maxPagePackets > 0)
        require(maxPageBytes > 0)
        writePage(HeaderType.BOS, 0L, listOf(opusHead()))
        writePage(HeaderType.NONE, 0L, listOf(opusTags()))
    }

    /** Queues one Opus packet. [samples] is the decoded sample count at 48 kHz (normally 960). */
    fun writePacket(packet: ByteArray, samples: Int = Opus.FRAME_SAMPLES) {
        check(!finished) { "Ogg stream is finished" }
        require(packet.isNotEmpty() && packet.size <= 1_275) { "Invalid Opus packet size" }
        require(samples > 0)
        val segments = lacingFor(packet.size)
        if (packets.isNotEmpty() && (packetCount >= maxPagePackets || pageSegments + segments > 255 ||
                pageBytes + packet.size > maxPageBytes)) {
            flushAudio()
        }
        packets.add(packet)
        packetCount++
        pageSegments += segments
        pageBytes += packet.size
        granule += samples
        if (packetCount >= maxPagePackets) flushAudio()
    }

    /** Flushes pending audio and terminates the logical Ogg stream with an EOS page. */
    fun finish() {
        if (finished) return
        finished = true
        if (packets.isNotEmpty()) {
            // Mark the final full packet page EOS rather than emitting an extra empty page.
            writeAudioPage(eos = true)
        } else {
            writePage(HeaderType.EOS, granule, emptyList())
        }
        sink.flush()
    }

    fun close() {
        finish()
        sink.close()
    }

    private fun flushAudio() {
        if (packets.isEmpty()) return
        writeAudioPage(eos = false)
    }

    private fun writeAudioPage(eos: Boolean) {
        writePage(if (eos) HeaderType.EOS else HeaderType.NONE, granule, packets)
        packets.clear()
        packetCount = 0
        pageSegments = 0
        pageBytes = 0
    }

    private fun writePage(type: HeaderType, pageGranule: Long, pagePackets: List<ByteArray>) {
        val segmentTable = ArrayList<Int>(pagePackets.size * 2)
        var bodyBytes = 0
        for (packet in pagePackets) {
            val length = packet.size
            var remaining = length
            while (remaining >= 255) {
                segmentTable.add(255)
                remaining -= 255
            }
            segmentTable.add(remaining)
            bodyBytes += length
        }
        require(segmentTable.size <= 255) { "Ogg page needs more than 255 segments" }
        val header = ByteBuffer.allocate(27 + segmentTable.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OggS".toByteArray(Charsets.US_ASCII))
            put(0) // stream structure version
            put(type.bit.toByte())
            putLong(pageGranule)
            putInt(serial)
            putInt(sequence++)
            putInt(0) // CRC placeholder
            put(segmentTable.size.toByte())
            segmentTable.forEach { put(it.toByte()) }
        }.array()
        val page = ByteArray(header.size + bodyBytes)
        header.copyInto(page, 0)
        var offset = header.size
        for (packet in pagePackets) {
            packet.copyInto(page, offset)
            offset += packet.size
        }
        val crc = oggCrc(page)
        page[22] = (crc and 0xff).toByte()
        page[23] = (crc ushr 8 and 0xff).toByte()
        page[24] = (crc ushr 16 and 0xff).toByte()
        page[25] = (crc ushr 24 and 0xff).toByte()
        sink.write(page)
    }

    private fun opusHead(): ByteArray = Opus.head().also {
        // Opus.head() uses little-endian fields and a pre-skip of 312. Honour an explicit pre-skip.
        val buffer = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(10, preSkip.toShort())
    }

    private fun opusTags(): ByteArray {
        val vendor = "EZcall".toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(8 + 4 + vendor.size + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray(Charsets.US_ASCII))
            putInt(vendor.size)
            put(vendor)
            putInt(0) // user comment count
        }.array()
    }

    private enum class HeaderType(val bit: Int) { NONE(0), BOS(2), EOS(4) }

    companion object {
        private val crcTable = IntArray(256).also { table ->
            for (i in 0 until 256) {
                var r = i shl 24
                repeat(8) {
                    r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04c11db7 else r shl 1
                }
                table[i] = r
            }
        }

        private fun lacingFor(length: Int): Int = length / 255 + 1

        internal fun oggCrc(bytes: ByteArray, from: Int = 0, until: Int = bytes.size): Int {
            var crc = 0
            for (i in from until until) {
                crc = (crc shl 8) xor crcTable[((crc ushr 24) xor (bytes[i].toInt() and 0xff)) and 0xff]
            }
            return crc
        }

        /** Standard non-reflected CRC-32/MPEG-2 check value, also used by Ogg. Test-only helper. */
        internal fun oggCrcForTest(bytes: ByteArray): Int = oggCrc(bytes)
    }
}
