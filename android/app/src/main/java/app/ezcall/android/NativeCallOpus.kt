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

    companion object {
        const val CAPABILITY = "libopus_downlink"

        fun preferred(media: CallMedia, receiverSupportsLibOpus: Boolean, guided: Boolean) =
            media == CallMedia.COC && receiverSupportsLibOpus && !guided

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
