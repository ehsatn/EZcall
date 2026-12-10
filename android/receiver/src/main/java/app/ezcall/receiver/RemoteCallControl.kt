package app.ezcall.receiver

internal data class RemoteCallControl(val owner: String, val hold: Boolean, val take: Boolean,
                                      val incoming: Boolean) {
    val owned get() = owner == "receiver"
}

internal fun ReceivedCall.acceptsAudio() = state in setOf("active", "dialing") &&
    controlOffered != false && control?.owned != false

internal fun ReceivedCall.canRecoverControl() = acceptsAudio() || state == "held" && control?.owned == true

internal fun ReceivedCall.waitsForAnswerAudio(action: String?) = action == "call_answer" && state == "ringing" &&
    controlOffered != false && control?.owner != "other"

internal fun ReceivedCall.allowsTone(managedControls: Boolean, legacyAudioReady: Boolean): Boolean =
    state == "active" && !simulated && controlOffered != false &&
        (control?.let { managedControls && it.owned } ?: legacyAudioReady)

internal fun ReceivedCall.historyKind(previous: ReceivedCall?, action: String?): CallKind? = when {
    kind == CallKind.REJECTED || kind == CallKind.BLOCKED -> kind
    state == "ringing" -> CallKind.INCOMING
    state == "dialing" || action == "call_dial" -> CallKind.OUTGOING
    state == "ended" && previous?.state == "ringing" && action != "call_end" -> CallKind.MISSED
    kind != null -> kind
    control != null -> if (control.incoming) CallKind.INCOMING else CallKind.OUTGOING
    else -> previous?.kind
}

internal fun Iterable<ReceivedCall>.foregroundCall(): ReceivedCall? = minByOrNull {
    when {
        it.state == "ringing" -> 0
        it.control?.owned == true && it.state == "active" -> 1
        it.control?.owned == true && it.state == "dialing" -> 2
        it.control?.owned == true && it.state == "held" -> 3
        it.control?.take == true -> 4
        else -> 5
    }
}?.takeIf { it.state == "ringing" || it.control?.owned == true || it.control?.take == true }
