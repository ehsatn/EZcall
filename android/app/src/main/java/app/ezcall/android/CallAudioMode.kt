package app.ezcall.android

/** SIM call audio route: Redirect isolates the handset, Normal keeps the in-call mode. Names are stored in preferences. */
internal enum class CallAudioMode { REDIRECT, NORMAL }

/**
 * While the receiver owns a relayed call, the Sending phone must never keep audible handset playback or
 * its microphone live. This applies on Android 13 too: stricter muting is preferred over leaking audio.
 */
internal fun relayRequiresHandsetIsolation(receiverOwnsAudio: Boolean, setupEnabled: Boolean) =
    receiverOwnsAudio && setupEnabled

/** Android 13 lacks verified handset isolation, so persisted reduced calibrations must not weaken full mute. */
internal fun relayHandsetMethod(selected: HandsetMethod, isolationSupported: Boolean) =
    if (!isolationSupported && selected.reduced) HandsetMethod.DEFAULT else selected
