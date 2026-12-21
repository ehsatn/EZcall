package app.ezcall.android

/** SIM call audio route: Redirect isolates the handset, Normal keeps the in-call mode. Names are stored in preferences. */
internal enum class CallAudioMode { REDIRECT, NORMAL }

/**
 * While the receiver owns a relayed call, the Sending phone must never keep audible handset playback or
 * its microphone live. This applies on Android 13 too: stricter muting is preferred over leaking audio.
 */
internal fun relayRequiresHandsetIsolation(receiverOwnsAudio: Boolean, setupEnabled: Boolean) =
    receiverOwnsAudio && setupEnabled

/**
 * Persisted reduced-volume/gain calibrations are historical only. Whenever receiver-owned audio is relayed,
 * an ordinary call must fully mute both handset playback and microphone on every Android version.
 */
internal fun relayHandsetMethod(selected: HandsetMethod, isolationSupported: Boolean, testing: Boolean = false) =
    if (selected.reduced && (!isolationSupported || !testing)) HandsetMethod.MUTE else selected
