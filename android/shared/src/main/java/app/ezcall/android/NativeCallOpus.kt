package app.ezcall.android

internal class NativeCallOpus(packetLimit: Int) : Opus.CallEncoder {
    private var state = open(Opus.bitRate(packetLimit))
    private val packet = ByteArray(packetLimit)

    init {
        check(state != 0L)
    }

    override fun encode(pcm: ByteArray): List<ByteArray> {
        require(pcm.size == Opus.FRAME_BYTES)
        val count = encodeFrame(state, pcm, packet)
        return if (count > 0) listOf(packet.copyOf(count)) else emptyList()
    }

    override fun release() {
        if (state == 0L) return
        close(state)
        state = 0L
    }

    private external fun open(bitrate: Int): Long
    private external fun encodeFrame(state: Long, pcm: ByteArray, packet: ByteArray): Int
    private external fun close(state: Long)

    class Decoder private constructor() : Opus.CallDecoder {
        private val state = open().also { check(it != 0L) }

        override fun decode(packet: ByteArray, outputWaitUs: Long): ByteArray? {
            val pcm = ByteArray(Opus.FRAME_BYTES)
            return pcm.takeIf { decodeFrame(state, packet, it) }
        }

        override fun release() = close(state)

        private external fun open(): Long
        private external fun decodeFrame(state: Long, packet: ByteArray, pcm: ByteArray): Boolean
        private external fun close(state: Long)

        companion object {
            fun openOrNull(): Decoder? = if (available) runCatching { Decoder() }.getOrNull() else null
        }
    }

    companion object {
        const val CAPABILITY = "libopus_downlink"

        fun preferred(media: CallMedia, receiverSupportsLibOpus: Boolean, guided: Boolean) =
            media == CallMedia.COC && receiverSupportsLibOpus && !guided

        fun acceptsDownlink(media: CallMedia?, offered: Boolean, paired: Boolean) =
            media == CallMedia.COC && offered && !paired

        val available by lazy {
            try {
                System.loadLibrary("ezcall_opus")
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }
    }
}
