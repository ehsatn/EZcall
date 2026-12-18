package app.ezcall.android

/** A receiver reports a window every three seconds, including silent PCM packets.
 * Absence of control reports (older receivers, reconnection) is never audio failure.
 */
internal class LiveCallHealth(private val attempt: Int, private val revision: Int, startedAt: Long) {
    enum class Gap { DOWNLINK, UPLINK }

    private var sequence = 0
    private var lastAt = startedAt
    private var previous: Gap? = null
    private var lastPlayback = 0L
    private var lastReceived = 0L

    fun transportChanged(now: Long) {
        // Preserve the sequence guard. A gap on CoC must not count against the new GATT route.
        previous = null
        lastAt = now
        lastReceived = 0
        lastPlayback = 0
        playbackObserved = false
    }

    fun verifiedSince(start: Long, now: Long, decoded: Long): Boolean =
        now - start >= 9_000 && lastPlayback > start + 3_000 && now - lastReceived in 0L..4_000L &&
            now - decoded in 0L..4_000L && decoded > start && previous == null

    var playbackObserved = false
        private set

    fun recentPlayback(now: Long) = playbackObserved && previous == null &&
        now - lastPlayback in 0L..6_000L && now - lastReceived in 0L..4_000L

    fun report(session: Int, ready: Int, window: Int, now: Long, received: Boolean,
               sending: Boolean, played: Boolean, lastDecodedAt: Long, micExpected: Boolean? = null): Gap? {
        if (session != attempt || ready != revision || window <= sequence) return null
        if (received) lastReceived = now
        if (played && received) {
            playbackObserved = true
            lastPlayback = now
        }
        val spaced = now - lastAt in 2_000L..5_000L
        val gap = when {
            !spaced -> null
            !received -> Gap.DOWNLINK
            // Older peers cannot distinguish mute from a stalled capture. Keep their conservative rule.
            (micExpected ?: sending) && (lastDecodedAt == 0L || lastDecodedAt < lastAt) -> Gap.UPLINK
            else -> null
        }
        val confirmed = gap?.takeIf { previous == it && window == sequence + 1 }
        sequence = window
        lastAt = now
        previous = gap
        return confirmed
    }
}
