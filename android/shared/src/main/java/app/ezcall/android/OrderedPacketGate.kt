package app.ezcall.android

/**
 * Keeps direct and deferred audio submissions monotonic. Each packet is assigned a submission
 * order before its direct-send attempt. A successful send advances the high-water mark; a
 * deferred packet that runs after a later packet was already sent is reported as stale instead
 * of being delivered out of order. Callers hold this lock only while the transport accepts the
 * packet, so a direct audio-thread send and a main-thread fallback cannot cross each other.
 */
internal class OrderedPacketGate {
    enum class Result { SENT, FAILED, STALE }

    private val lock = Any()
    private var next = 0L
    private var sent = 0L
    private var stale = 0L

    fun nextSubmission(): Long = synchronized(lock) { ++next }

    fun trySend(sequence: Long, send: () -> Boolean): Result = synchronized(lock) {
        if (sequence <= sent) {
            stale++
            return@synchronized Result.STALE
        }
        if (!send()) return@synchronized Result.FAILED
        if (sequence > sent) sent = sequence
        Result.SENT
    }

    val staleCount: Long get() = synchronized(lock) { stale }
    val highestSent: Long get() = synchronized(lock) { sent }
}
