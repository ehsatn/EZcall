package app.ezcall.android

/**
 * Guards the off-main Wi-Fi call-audio fast path. Publishing or invalidating advances a token;
 * a snapshotted value can enqueue only while it is still the current published value. The send
 * runs under the same lock as publish/invalidate so pause, ready or close cannot clear the path
 * between the token check and [LanAudio.send].
 */
internal class DirectLanAudioGate<T> {
    internal data class Snapshot<T>(val value: T, val token: Long)

    private val lock = Any()
    private var current: T? = null
    private var token = 0L

    fun publish(value: T?) {
        synchronized(lock) {
            token++
            current = value
        }
    }

    fun invalidate() = publish(null)

    fun snapshot(): Snapshot<T>? = synchronized(lock) {
        current?.let { Snapshot(it, token) }
    }

    fun sendIfCurrent(snapshot: Snapshot<T>, send: (T) -> Boolean): Boolean = synchronized(lock) {
        if (current !== snapshot.value || token != snapshot.token) return@synchronized false
        send(snapshot.value)
    }
}
