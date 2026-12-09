package app.ezcall.android

/** Callbacks read the current ticket on the binder thread. Only the relay handler changes it. */
internal class BleTransmitSlot<P : Any> {
    class Ticket<P : Any>(val peer: P)

    @Volatile
    var pending: Ticket<P>? = null
        private set

    fun reserve(peer: P): Ticket<P> {
        check(pending == null)
        return Ticket(peer).also { pending = it }
    }

    fun release(ticket: Ticket<P>?): Boolean {
        if (ticket == null || pending !== ticket) return false
        pending = null
        return true
    }
}
