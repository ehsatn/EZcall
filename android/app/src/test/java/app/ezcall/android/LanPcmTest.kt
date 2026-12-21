package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Raw 10 ms PCM packets are retained for future negotiation and iPhone Receiver interoperability.
// The Android Receiver currently advertises libopus_downlink only and negotiates Opus downlink.
class LanPcmTest {
    @Test fun wifiBlockFitsTheAuthenticatedAudioEnvelope() {
        val block = ByteArray(LanPcm.FRAME_BYTES) { it.toByte() }
        val key = ByteArray(32)
        val sender = Wire.AudioSeal(key, 0, 1)
        val receiver = Wire.AudioSeal(key, 1, 0)
        val packet = sender.seal(block)
        assertEquals(960, block.size)
        assertTrue(block.size <= Wire.AudioSeal.MAX_AUDIO)
        assertEquals(LanPcm.PACKET_BYTES, packet.size)
        assertArrayEquals(block, receiver.open(packet))
        assertNull(receiver.open(packet))
    }

    @Test fun incompleteOrExpiredTransportPairCannotMixWithFreshAudio() {
        val first = ByteArray(LanPcm.FRAME_BYTES) { 1 }
        val second = ByteArray(LanPcm.FRAME_BYTES) { 2 }
        val pair = LanPcm.Pair()
        assertNull(pair.collect(first, 1))
        assertNull(pair.collect(second, 3))
        assertArrayEquals(second + first, pair.collect(first, 4))
        assertNull(pair.collect(first))
        pair.clear()
        assertNull(pair.collect(second))
        assertArrayEquals(second + first, pair.collect(first))
    }
}
