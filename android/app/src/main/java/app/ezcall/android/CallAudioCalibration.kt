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
    var waitingFor: String? = null
        private set
    private var remaining = ArrayDeque<Route>()
    private var listenAt = Long.MAX_VALUE
    private var speakAt = Long.MAX_VALUE
    private var downlink = false
    private var lateDownlink = false
    private var uplink = false
    private var tryOtherModeOnMissingUplink = false

    val running get() = phase == Phase.CONNECTING || phase == Phase.LISTENING || phase == Phase.SPEAKING
    val downlinkPlayed get() = downlink || lateDownlink
    val uplinkReached get() = uplink
    val directionsVerified get() = downlink && lateDownlink && uplink

    fun arm(receiver: String? = null) {
        reset(Phase.WAITING)
        waitingFor = receiver
    }

    fun accepts(receiver: String, incoming: Boolean) =
        phase == Phase.WAITING && waitingFor == receiver && incoming

    fun cancel() {
        reset(Phase.IDLE)
    }

    fun requireReceiverUpdate() {
        reset(Phase.UPDATE_RECEIVER)
    }

    fun bind(id: String, candidates: List<Route>, tryOtherModeOnMissingUplink: Boolean = false) {
        if (phase != Phase.WAITING) return
        callId = id
        this.tryOtherModeOnMissingUplink = tryOtherModeOnMissingUplink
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
        if (tryOtherModeOnMissingUplink && phase == Phase.SPEAKING && downlinkPlayed && !uplink) {
            val alternate = route?.let { it.copy(normal = !it.normal) }
            if (alternate != null && remaining.remove(alternate)) remaining.addFirst(alternate)
        }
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
        waitingFor = null
        route = null
        remaining.clear()
        tryOtherModeOnMissingUplink = false
        listenAt = Long.MAX_VALUE
        speakAt = Long.MAX_VALUE
        downlink = false
        lateDownlink = false
        uplink = false
    }

    companion object {
        const val LISTEN_SETTLE_MS = 4_000L
        const val SPEAK_AT_MS = 12_000L
        const val UPLINK_CHECK_UNTIL_MS = 34_000L
        // The helper needs time to return its verdict before the relay closes this attempt.
        const val ATTEMPT_MS = UPLINK_CHECK_UNTIL_MS + 1_000L

        fun candidates(media: List<CallMedia>, normalFirst: Boolean, redirect: Boolean,
                       compareModesPerTransport: Boolean = false): List<Route> {
            val paths = media.distinct()
            val modes = if (redirect) listOf(normalFirst, !normalFirst) else listOf(true)
            return if (compareModesPerTransport) paths.flatMap { path -> modes.map { Route(it, path) } }
                else modes.flatMap { normal -> paths.map { Route(normal, it) } }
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
