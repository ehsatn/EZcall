package app.ezcall.android

/** An explicit test owns one real SIM call and tries each eligible route at most once. */
internal class CallAudioCalibration {
    data class Route(val normal: Boolean, val media: CallMedia) {
        fun encode() = "${if (normal) "normal" else "redirect"}|${media.wire}"
    }

    enum class Phase { IDLE, WAITING, CONNECTING, LISTENING, SPEAKING, PASSED, FAILED, AUDIO_UNAVAILABLE, UPDATE_RECEIVER }

    var phase = Phase.IDLE
        private set
    var callId: String? = null
        private set
    var route: Route? = null
        private set
    private var remaining = ArrayDeque<Route>()
    private var listenAt = Long.MAX_VALUE
    private var speakAt = Long.MAX_VALUE
    private var downlink = false
    private var lateDownlink = false
    private var uplink = false

    val running get() = phase == Phase.CONNECTING || phase == Phase.LISTENING || phase == Phase.SPEAKING
    val downlinkPlayed get() = downlink || lateDownlink
    val uplinkReached get() = uplink
    val directionsVerified get() = downlink && lateDownlink && uplink

    fun arm() {
        reset(Phase.WAITING)
    }

    fun cancel() {
        reset(Phase.IDLE)
    }

    fun requireReceiverUpdate() {
        reset(Phase.UPDATE_RECEIVER)
    }

    fun bind(id: String, candidates: List<Route>) {
        if (phase != Phase.WAITING) return
        callId = id
        remaining = ArrayDeque(candidates.distinct())
        advance()
    }

    fun active(id: String, now: Long) {
        if (callId != id || !running) return
        phase = Phase.LISTENING
        listenAt = now + LISTEN_SETTLE_MS
        speakAt = now + SPEAK_AT_MS
        downlink = false
        lateDownlink = false
        uplink = false
    }

    fun speak(id: String) {
        if (callId == id && phase == Phase.LISTENING) phase = Phase.SPEAKING
    }

    fun played(id: String, now: Long): Boolean {
        if (callId != id || !running || now < listenAt) return false
        if (now < speakAt) downlink = true
        else lateDownlink = true
        return downlink && lateDownlink && uplink
    }

    fun reached(id: String, now: Long): Boolean {
        if (callId != id || phase != Phase.SPEAKING || now < speakAt) return false
        uplink = true
        return downlink && lateDownlink
    }

    fun confirm(): Route? {
        val verified = route?.takeIf { phase == Phase.SPEAKING && downlink && lateDownlink && uplink } ?: return null
        reset(Phase.PASSED)
        route = verified
        return verified
    }

    fun advance() {
        route = remaining.removeFirstOrNull()
        phase = if (route == null) Phase.FAILED else Phase.CONNECTING
        listenAt = Long.MAX_VALUE
        speakAt = Long.MAX_VALUE
        downlink = false
        lateDownlink = false
        uplink = false
    }

    fun fail(id: String, audioUnavailable: Boolean = false) {
        if (callId == id && running) reset(if (audioUnavailable) Phase.AUDIO_UNAVAILABLE else Phase.FAILED)
    }

    private fun reset(next: Phase) {
        phase = next
        callId = null
        route = null
        remaining.clear()
        listenAt = Long.MAX_VALUE
        speakAt = Long.MAX_VALUE
        downlink = false
        lateDownlink = false
        uplink = false
    }

    companion object {
        const val LISTEN_SETTLE_MS = 4_000L
        const val SPEAK_AT_MS = 12_000L
        const val ATTEMPT_MS = 34_000L

        fun candidates(media: List<CallMedia>, normalFirst: Boolean, redirect: Boolean) =
            (if (redirect) listOf(normalFirst, !normalFirst) else listOf(true)).flatMap { normal ->
                media.distinct().map { Route(normal, it) }
            }

        fun decode(value: String): Route? {
            val normal = when (value.substringBefore('|')) {
                "normal" -> true
                "redirect" -> false
                else -> return null
            }
            return CallMedia.read(value.substringAfter('|', ""))?.let { Route(normal, it) }
        }
    }
}
