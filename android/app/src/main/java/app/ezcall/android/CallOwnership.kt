package app.ezcall.android

/** Absence from the map means handset ownership. Receiver keys are authenticated link identities. */
internal class CallOwnership {
    private val receivers = mutableMapOf<String, String>()

    fun receiver(callId: String): String? = receivers[callId]

    fun claim(callId: String, receiver: String): Boolean {
        if (receivers.putIfAbsent(callId, receiver)?.let { it != receiver } == true) return false
        return true
    }

    fun release(callId: String, receiver: String): Boolean = receivers.remove(callId, receiver)

    fun releaseReceiver(receiver: String, except: String? = null): Boolean =
        receivers.entries.removeAll { (id, owner) -> owner == receiver && id != except }

    fun end(callId: String) { receivers.remove(callId) }
    fun clear() { receivers.clear() }
}
