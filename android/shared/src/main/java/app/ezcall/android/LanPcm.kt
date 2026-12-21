package app.ezcall.android

/**
 * Negotiated Wi-Fi profile: one 10 ms block of 48 kHz mono PCM16 per authenticated datagram.
 * The Android Receiver does not advertise this capability and normally negotiates Opus only.
 * It retains the bounded raw format for iPhone Receiver interoperability and only honors an
 * explicit compatible offer on the unpinned Wi-Fi path; pinned Wi-Fi rejects explicit raw offers.
 */
internal object LanPcm {
    const val CAPABILITY = "lan_pcm_10"
    const val FRAME_BYTES = Opus.FRAME_BYTES / 2
    const val QUEUE_MS = 30L
    const val PACKET_BYTES = FRAME_BYTES + Wire.AudioSeal.OVERHEAD

    class Pair {
        private var first: ByteArray? = null
        private var firstNumber: Long? = null

        fun collect(half: ByteArray, number: Long? = null): ByteArray? {
            require(half.size == FRAME_BYTES)
            val saved = first
            if (saved == null || (number != null && firstNumber?.plus(1) != number)) {
                first = half.copyOf()
                firstNumber = number
                return null
            }
            clear()
            return saved + half
        }

        fun clear() {
            first = null
            firstNumber = null
        }
    }
}
