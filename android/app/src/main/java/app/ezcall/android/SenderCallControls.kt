package app.ezcall.android

import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.TelecomManager
import android.telecom.PhoneAccount
import org.json.JSONObject

/** All access is on the main looper with Telecom callbacks and relay commands. */
internal class SenderCallControls(private val context: Context) {
    private data class Entry(val native: Call, val id: String, val date: Long, val dialedHere: Boolean)
    private val entries = linkedMapOf<Call, Entry>()
    private val ownership = CallOwnership()
    // Keep the original Telecom object through DISCONNECTING, even after it leaves the UI.
    private val ending = mutableMapOf<Call, Pair<String, String>>()

    fun collectEnded(confirm: (String, String) -> Unit) {
        val live = SenderInCallService.calls()
        ending.entries.removeAll { (native, request) ->
            val ended = native.stateCompat == Call.STATE_DISCONNECTED || native !in live
            if (ended) {
                confirm(request.first, request.second)
                // Only report the platform category for receiver-owned calls, never carrier text.
                val cause = native.details.disconnectCause?.code ?: android.telecom.DisconnectCause.UNKNOWN
                ConnectionJournal.record(context, ConnectionJournal.Code.CELLULAR_ENDED, "disconnect_code=$cause")
            }
            ended
        }
    }
    private data class Swap(val active: String, val target: String, val receiver: String, val resuming: Boolean = false)
    private var swap: Swap? = null
    private data class Published(val snapshot: Snapshot, val takeover: Boolean)
    private val announced = mutableMapOf<String, MutableMap<String, Published>>()

    data class Snapshot(val call: RelayService.Call, val owner: String?, val hold: Boolean,
                        val incoming: Boolean, val sim: Int?) {
        fun packet(receiver: String, takeover: Boolean): JSONObject = call.packet().put("managed", true)
            .put("owner", when (owner) { null -> "sender"; receiver -> "receiver"; else -> "other" })
            .put("hold", hold).put("incoming", incoming).put("sim", sim)
            .put("take", takeover && owner == null && call.state == "active")
    }

    fun enabled() = SenderInCallService.roleHeld(context) && Feature.CALLS.active(context)
    fun busy() = SenderInCallService.calls().keys.any { it.stateCompat != Call.STATE_DISCONNECTED && shareable(it) }
    fun stateOf(id: String) = call(id)?.let(::state)
    // CONNECTING maps to "dialing" too, but its call audio doesn't exist yet.
    fun carriesRingback(id: String) = call(id)?.stateCompat == Call.STATE_DIALING
    // Include local calls excluded from sharing, such as a conference or emergency call.
    fun localAudioActive() = SenderInCallService.calls().keys.any { native ->
        native.stateCompat in setOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING) &&
            entries[native]?.let { ownership.receiver(it.id) } == null
    }
    fun receiverOwns(id: String, receiver: String) = ownership.receiver(id) == receiver
    fun release(id: String, receiver: String) = ownership.release(id, receiver)
    fun reset() {
        entries.clear()
        ending.clear()
        ownership.clear()
        swap = null
        announced.clear()
    }
    fun clearReceiver(receiver: String, except: String? = null): Boolean {
        swap?.takeIf { it.receiver == receiver }?.let { expireSwap(it.target) }
        return ownership.releaseReceiver(receiver, except)
    }

    fun clearReceivers() {
        ownership.clear()
        swap = null
    }

    fun forgetReceiver(receiver: String) {
        clearReceiver(receiver)
        announced.remove(receiver)
        ending.values.removeAll { it.second == receiver }
    }

    fun refresh(pendingDecline: Call?, matchDial: (String, String?) -> Pair<String, String>?): List<Snapshot> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val calls = if (enabled()) SenderInCallService.calls() else emptyMap()
        fun reportedState(native: Call) = state(native) ?: "ringing".takeIf {
            native === pendingDecline && native.stateCompat == Call.STATE_DISCONNECTING
        }
        for ((native, id) in calls) {
            if (native in entries || state(native) == null || !shareable(native)) continue
            val outgoing = native.details.callDirection == Call.Details.DIRECTION_OUTGOING
            val remote = if (outgoing) matchDial(number(native), native.details.intentExtras?.getString(DIAL_ID)) else null
            val entry = Entry(native, remote?.first ?: id, native.details.creationTimeMillis.takeIf { it > 0 }
                ?: System.currentTimeMillis(), remote != null)
            entries[native] = entry
            if (remote != null) ownership.claim(entry.id, remote.second)
        }
        val added = entries.filterKeys { it in calls && reportedState(it) != null && shareable(it) }
        for (entry in entries.values.filter { it.native !in added }) {
            ownership.receiver(entry.id)?.let { receiver ->
                if (entry.native !in calls || entry.native.stateCompat in setOf(Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED)) {
                    ending[entry.native] = entry.id to receiver
                }
            }
            ownership.end(entry.id)
        }
        entries.keys.retainAll(added.keys)
        finishSwap()
        val shareCaller = Feature.CALLER.active(context)
        return entries.values.mapNotNull { entry ->
            val native = entry.native
            val state = reportedState(native) ?: return@mapNotNull null
            val direction = when (native.details.callDirection) {
                Call.Details.DIRECTION_OUTGOING -> "out"
                Call.Details.DIRECTION_INCOMING -> "in"
                else -> null
            }
            Snapshot(RelayService.Call(entry.id, number(native), entry.date, state, entry.dialedHere, direction = direction)
                .withCallerSharing(shareCaller), ownership.receiver(entry.id),
                native.details.can(Call.Details.CAPABILITY_HOLD),
                native.details.callDirection == Call.Details.DIRECTION_INCOMING, native.sendableSim(context))
        }
    }

    fun publish(snapshots: List<Snapshot>, takeover: Boolean, receiver: String, force: Boolean, rejected: String? = null,
                send: (JSONObject) -> Boolean) {
        val nextIds = snapshots.map { it.call.id }.toSet()
        val previous = announced.getOrPut(receiver) { mutableMapOf() }
        for (ended in previous.values.map { it.snapshot }.filter { it.call.id !in nextIds }) {
            val packet = ended.copy(call = ended.call.copy(state = "ended"), hold = false).packet(receiver, false)
            if (ended.call.id == rejected) packet.put("disposition", "rejected")
            if (!send(packet)) return
            previous.remove(ended.call.id)
        }
        for (snapshot in snapshots.sortedBy { when (it.call.state) { "held" -> 0; "active" -> 2; else -> 1 } }) {
            val id = snapshot.call.id
            val presented = Published(snapshot, takeover && snapshot.owner == null && snapshot.call.state == "active")
            if (force || previous[id] != presented) {
                if (!send(snapshot.packet(receiver, presented.takeover))) return
                previous[id] = presented
            }
        }
    }

    fun answerPending(id: String, receiver: String) = receiverOwns(id, receiver) && call(id)?.let(::state) == "ringing"

    fun answer(id: String, receiver: String): Boolean {
        val native = call(id) ?: return false
        if (state(native) != "ringing" || !ownership.claim(id, receiver)) return false
        return runCatching { native.answerAudio() }.isSuccess.also { if (!it) release(id, receiver) }
    }

    fun answerOnHandset(id: String): Boolean {
        val native = ringingDestination(id)?.native ?: return false
        return runCatching { native.answerAudio() }.isSuccess.also { if (it) ownership.end(id) }
    }

    data class RingingDestination(val number: String, val subscription: Int?, val native: Call)

    fun mailboxDestination(id: String): RingingDestination? = ringingDestination(id)?.takeIf {
        Build.VERSION.SDK_INT >= 29 && ownership.receiver(id) == null && shareable(it.native) &&
            it.native.details.callDirection == Call.Details.DIRECTION_INCOMING
    }

    fun ringingDestination(id: String): RingingDestination? =
        call(id)?.takeIf { state(it) == "ringing" }?.let { RingingDestination(number(it), it.sendableSim(context), it) }

    fun decline(id: String, receiver: String): Boolean {
        val native = call(id) ?: return false
        if (state(native) != "ringing" || ownership.receiver(id) != null || !ownership.claim(id, receiver)) return false
        return runCatching { native.reject(false, null) }.isSuccess.also { if (!it) release(id, receiver) }
    }

    fun end(id: String, receiver: String, ringingOnly: Boolean = false): Boolean {
        val native = call(id) ?: return false
        val owner = ownership.receiver(id)
        val ringing = state(native) == "ringing"
        if (ringingOnly && !ringing) return false
        val sent = when {
            owner == null && ringing -> decline(id, receiver)
            owner != receiver -> false
            else -> runCatching { if (ringing) native.reject(false, null) else native.disconnect() }.isSuccess
        }
        if (sent) ending[native] = id to receiver
        return sent
    }

    fun take(id: String, receiver: String) = call(id)?.let { state(it) == "active" && ownership.claim(id, receiver) } == true

    fun hold(id: String, receiver: String, held: Boolean): Boolean {
        if (!receiverOwns(id, receiver)) return false
        val call = call(id) ?: return false
        if (state(call) != (if (held) "active" else "held") || !call.details.can(Call.Details.CAPABILITY_HOLD)) return false
        return runCatching { if (held) call.hold() else call.unhold() }.isSuccess
    }

    fun swap(id: String, receiver: String): Boolean {
        if (swap != null || !receiverOwns(id, receiver)) return false
        val target = call(id) ?: return false
        if (state(target) != "held" || !target.details.can(Call.Details.CAPABILITY_HOLD)) return false
        val active = entries.values.firstOrNull { state(it.native) == "active" }
            ?: return hold(id, receiver, false)
        swap = Swap(active.id, id, receiver)
        return hold(active.id, receiver, true).also { if (!it) swap = null }
    }

    fun expireSwap(id: String) {
        val pending = swap?.takeIf { it.target == id } ?: return
        swap = null
        if (entries.values.none { state(it.native) == "active" }) hold(pending.active, pending.receiver, false)
    }

    private fun finishSwap() {
        val pending = swap ?: return
        val targetState = stateOf(pending.target)
        if (targetState == "active") {
            swap = null
        } else if (targetState != "held" || !receiverOwns(pending.target, pending.receiver)) {
            expireSwap(pending.target)
        } else if (!pending.resuming && stateOf(pending.active) in setOf(null, "held")) {
            if (hold(pending.target, pending.receiver, false)) swap = pending.copy(resuming = true)
            else expireSwap(pending.target)
        }
    }

    fun tone(id: String, receiver: String, digit: Char): Boolean {
        if (!receiverOwns(id, receiver)) return false
        val native = call(id)?.takeIf { state(it) == "active" } ?: return false
        val service = SenderInCallService.current ?: return false
        return runCatching { service.tone(native, digit) }.isSuccess
    }

    private fun call(id: String) = entries.values.firstOrNull { it.id == id }?.native?.takeIf(::shareable)
    private fun number(call: Call) = call.details.handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart.orEmpty().take(80)
    private fun shareable(call: Call): Boolean {
        val details = call.details
        val account = details.accountHandle ?: return false
        val telecom = context.getSystemService(TelecomManager::class.java)
        return !details.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) &&
            !details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL) &&
            !details.hasProperty(Call.Details.PROPERTY_CONFERENCE) &&
            !SenderInCallService.emergency(context, number(call)) &&
            runCatching { telecom.getPhoneAccount(account)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) }
                .getOrNull() == true
    }

    companion object {
        const val DIAL_ID = "app.ezcall.android.RELAY_DIAL_ID"
    }

    private fun state(call: Call) = when (call.stateCompat) {
        Call.STATE_RINGING -> "ringing"
        Call.STATE_DIALING, Call.STATE_CONNECTING -> "dialing"
        Call.STATE_ACTIVE -> "active"
        Call.STATE_HOLDING -> "held"
        else -> null
    }
}
