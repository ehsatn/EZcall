package app.ezcall.android

/** Mixes two 48 kHz mono PCM16 call directions into one recording frame without clipping. */
internal object CallRecordingPcm {
    const val FRAME_BYTES = Opus.FRAME_BYTES
    val SILENCE = ByteArray(FRAME_BYTES)

    /**
     * Writes [out] with the saturating sum of [downlink] and [uplink]. Missing input bytes are
     * treated as silence. [out] may alias either input only if it is the same size as that input.
     */
    fun mix(downlink: ByteArray?, uplink: ByteArray?, out: ByteArray) {
        require(out.size == FRAME_BYTES) { "Recording frame must be ${FRAME_BYTES} bytes" }
        var i = 0
        while (i < FRAME_BYTES) {
            val d = sample(downlink, i)
            val u = sample(uplink, i)
            val sum = (d + u).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = (sum and 0xff).toByte()
            out[i + 1] = (sum ushr 8 and 0xff).toByte()
            i += 2
        }
    }

    private fun sample(bytes: ByteArray?, offset: Int): Int {
        if (bytes == null || offset + 1 >= bytes.size) return 0
        return (bytes[offset].toInt() and 0xff) or (bytes[offset + 1].toInt() shl 8)
    }

    /** Pairs two 10 ms downlink halves for recording when the caller delivers lan_pcm_10 frames. */
    class Halves {
        private val pair = LanPcm.Pair()

        fun push(half: ByteArray, number: Long? = null): ByteArray? = pair.collect(half, number)

        fun clear() = pair.clear()
    }

    /** Tracks the raw 10 ms recording tee so mode/tap changes cannot pair a stale pending half. */
    class RecordingHalvesGate {
        private val halves = Halves()

        fun clear() = halves.clear()

        fun onRawMode(raw: Boolean) {
            if (!raw) halves.clear()
        }

        fun push(half: ByteArray): ByteArray? = halves.push(half)
    }
}
