package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class NativeOpusTest {
    @Test fun nativeEncoderAndDecoderRoundTrip() {
        assertTrue("Missing native library for this ABI", NativeCallOpus.available)
        for (limit in listOf(47, 96, 192, 1275)) roundTrip(limit)
    }

    @Test fun nativeDecoderRecoversConcealmentAndInBandFec() {
        assertTrue("Missing native library for this ABI", NativeCallOpus.available)
        val encoder = NativeCallOpus.openEncoderOrNull(210)
        assertNotNull(encoder)
        val decoder = NativeCallOpus.Decoder.openOrNull()
        assertNotNull(decoder)
        val pcm = pcm()
        try {
            val packets = List(8) { encoder!!.encode(pcm).single() }
            val output = ByteArray(Opus.FRAME_BYTES)
            assertTrue(decoder!!.decodeInto(packets[0], output))
            // Packet 1 is lost: recover it from packet 2's FEC (or PLC when no FEC bit is present).
            assertTrue(decoder.decodeInto(packets[2], output, fec = true))
            assertTrue(decoder.decodeInto(packets[2], output))
            assertTrue(decoder.concealInto(output))
            assertTrue(decoder.recover(packets[3]) != null)
        } finally {
            encoder?.release()
            decoder?.release()
        }
    }

    private fun pcm(): ByteArray {
        val pcm = ByteArray(Opus.FRAME_BYTES)
        for (index in 0 until Opus.FRAME_SAMPLES) {
            val value = (sin(2 * PI * 440 * index / Opus.SAMPLE_RATE) * 8_000).toInt()
            pcm[index * 2] = value.toByte()
            pcm[index * 2 + 1] = (value shr 8).toByte()
        }
        return pcm
    }

    private fun roundTrip(limit: Int) {
        val encoder = NativeCallOpus.openEncoderOrNull(limit)
        assertNotNull(encoder)
        val decoder = NativeCallOpus.Decoder.openOrNull()
        assertNotNull(decoder)
        val pcm = pcm()
        try {
            repeat(50) {
                val packet = encoder!!.encode(pcm).single()
                assertTrue(packet.size in 1..limit)
                val decoded = decoder!!.decode(packet)
                assertNotNull(decoded)
                assertEquals(Opus.FRAME_BYTES, decoded!!.size)
                assertTrue(decoded.any { it.toInt() != 0 })
            }
        } finally {
            encoder?.release()
            decoder?.release()
        }
    }
}
