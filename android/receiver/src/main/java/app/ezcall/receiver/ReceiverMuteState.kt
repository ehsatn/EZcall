package app.ezcall.receiver

/**
 * Applies mute callbacks only when the value changes. Android can repeat an unchanged system
 * mute state; re-invalidating the uplink queue on that no-op would discard pending microphone
 * frames even though capture and mute state did not change.
 */
internal class ReceiverMuteState {
    @Volatile var muted = false
        private set

    /** Returns true when [value] changed the mute state. */
    fun setMuted(value: Boolean, invalidate: (() -> Unit) -> Unit, apply: () -> Unit = {}): Boolean {
        if (value == muted) return false
        invalidate {
            muted = value
            apply()
        }
        return true
    }

    fun clear() {
        muted = false
    }
}
