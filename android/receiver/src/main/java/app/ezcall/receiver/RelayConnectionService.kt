package app.ezcall.receiver

import app.ezcall.android.ezcallContext
import app.ezcall.android.SimRoutes
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

internal class RelayConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(manager: PhoneAccountHandle?, request: ConnectionRequest): Connection {
        val id = request.extras?.getString(CALL_ID)
        val call = ReceiverState.call(id)
        val relay = ReceiverService.current
        if (relay == null || call == null || request.accountHandle !in accountHandles(this) ||
            !ReceiverState.canPresentIncoming(id) || relay.awaitingSystemCall != id || relay.systemCalls[id] != null) return failed()
        return RelayConnection(relay, call.id, outgoing = false).apply {
            display(call)
            setRinging()
            relay.ringPresented(call.id)
        }
    }

    override fun onCreateIncomingConnectionFailed(manager: PhoneAccountHandle?, request: ConnectionRequest) {
        request.extras?.getString(CALL_ID)?.let { ReceiverService.current?.ringFallback(it) }
    }

    override fun onCreateOutgoingConnection(manager: PhoneAccountHandle?, request: ConnectionRequest): Connection {
        val relay = ReceiverService.current ?: return failed()
        val account = request.accountHandle ?: return failed()
        val address = request.address?.takeIf { it.scheme == PhoneAccount.SCHEME_TEL } ?: return failed()
        if (account !in accountHandles(this)) return failed()
        if (ReceiverState.awaitingCallSimStatus) {
            val message = ezcallContext().getString(R.string.r_wait_sender)
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR, message, message, null))
        }
        val sim = account.id.removePrefix("relay-sim-").toIntOrNull()
        if (sim != null && ReceiverState.simRoutes?.available(calls = true)?.none { it.id == sim } != false) return failed()
        relay.outgoingAudioIssue(allowMic = true)?.let {
            val message = ezcallContext().getString(it)
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR, message, message, null))
        }
        val needsWarning = ReceiverState.audioMode != "two_way" && !handsetCallAudioAcknowledged(this)
        if (needsWarning) android.widget.Toast.makeText(ezcallContext(),
            R.string.r_handset_audio_warning, android.widget.Toast.LENGTH_LONG).show()
        val id = relay.dial(address.schemeSpecificPart, allowMic = true, sim = sim) ?: return failed()
        if (needsWarning) acknowledgeHandsetCallAudio(this)
        return RelayConnection(relay, id, outgoing = true).apply {
            setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
            setDialing()
        }
    }

    companion object {
        private const val CALL_ID = "app.ezcall.receiver.CALL_ID"
        private fun handle(context: Context, id: String = "relay") = PhoneAccountHandle(
            ComponentName(context, RelayConnectionService::class.java), id)
        private fun failed() = Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        private fun accountPreferences(context: Context) = context.getSharedPreferences("relay_phone_accounts", Context.MODE_PRIVATE)
        private fun simAccounts(context: Context) = accountPreferences(context).getStringSet("sims", emptySet()).orEmpty()
        private fun accountHandles(context: Context) = simAccounts(context).map { handle(context, it) } + handle(context)
        fun hasSimAccounts(context: Context) = simAccounts(context).isNotEmpty()

        fun register(context: Context, routes: SimRoutes? = ReceiverState.simRoutes): Boolean {
            val telecom = context.getSystemService(TelecomManager::class.java)
            val label = context.ezcallContext().getString(R.string.r_receiver_name)
            fun account(id: String, name: String) = runCatching {
                telecom.registerPhoneAccount(PhoneAccount.builder(handle(context, id), name)
                    .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                    .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL)).build())
            }.isSuccess
            val generic = account("relay", label)
            if (routes == null) return generic
            val known = simAccounts(context)
            val desired = routes.available(calls = true).associate { "relay-sim-${it.id}" to "$label · ${it.label}" }
            val removed = (known - desired.keys).filter {
                runCatching { telecom.unregisterPhoneAccount(handle(context, it)) }.isSuccess
            }
            val registered = desired.filter { (id, name) -> account(id, name) }.keys
            accountPreferences(context).edit().putStringSet("sims", (known - removed.toSet()) + registered).apply()
            return generic || registered.isNotEmpty()
        }

        fun unregister(context: Context) {
            val telecom = context.getSystemService(TelecomManager::class.java)
            val remaining = simAccounts(context).filterNot {
                runCatching { telecom.unregisterPhoneAccount(handle(context, it)) }.isSuccess
            }
            runCatching { telecom.unregisterPhoneAccount(handle(context)) }
            accountPreferences(context).edit().putStringSet("sims", remaining.toSet()).apply()
        }

        fun report(context: Context, call: ReceivedCall): Boolean = runCatching {
            val telecom = context.getSystemService(TelecomManager::class.java)
            val generic = handle(context)
            val specific = call.sim?.let { handle(context, "relay-sim-$it") }?.takeIf { it in accountHandles(context) }
            val candidates = listOfNotNull(specific, generic)
            val enabled = if (android.os.Build.VERSION.SDK_INT >= 35) {
                val registered = runCatching { telecom.registeredPhoneAccounts }.getOrNull()
                registered?.filter { it.isEnabled }?.map { it.accountHandle }
            } else null
            val accounts = if (enabled == null) candidates else candidates.filter { it in enabled }
            check(accounts.isNotEmpty())
            // Reserve the relay ID before handing the call to Telecom, which owns the managed call log.
            val history = accountPreferences(context)
            val presented = history.getString("presented", "").orEmpty().split('|').filter(String::isNotEmpty)
            check(call.id !in presented && '|' !in call.id)
            check(history.edit().putString("presented", (presented + call.id).takeLast(128).joinToString("|")).commit())
            val extras = Bundle().apply {
                putString(CALL_ID, call.id)
                if (call.address.isNotBlank()) putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                    Uri.fromParts("tel", call.address, null))
            }
            try {
                for ((index, account) in accounts.withIndex()) {
                    try {
                        telecom.addNewIncomingCall(account, extras)
                        break
                    } catch (rejected: SecurityException) {
                        // API 31–34 can enforce account enablement without a phone-number permission here.
                        if (index == accounts.lastIndex) throw rejected
                    }
                }
            } catch (error: SecurityException) {
                history.edit().putString("presented", presented.joinToString("|")).apply()
                throw error
            }
        }.isSuccess
    }
}

internal class RelayConnection(private val relay: ReceiverService, val id: String, private val outgoing: Boolean) : Connection() {
    private var localEnd: Int? = null
    private var displayedAddress: String? = null
    private var displayedName: String? = null

    init {
        audioModeIsVoip = true
        relay.systemCalls[id] = this
        ReceiverState.listeners.add(::refresh)
    }

    fun display(call: ReceivedCall) {
        val name = ReceiverState.data.name(call.address, "")
        if (displayedAddress == call.address && displayedName == name) return
        displayedAddress = call.address
        displayedName = name
        val allowed = call.address.isNotBlank()
        val presentation = if (allowed) TelecomManager.PRESENTATION_ALLOWED else TelecomManager.PRESENTATION_UNKNOWN
        setAddress(if (allowed) Uri.fromParts("tel", call.address, null) else null, presentation)
        setCallerDisplayName(name.takeIf { it != call.address }, presentation)
    }

    private fun refresh() {
        val call = ReceiverState.call(id)
        when {
            call == null && outgoing && relay.isDialing(id) -> return
            call == null || !ReceiverState.paired -> close(localEnd ?: when (state) {
                STATE_RINGING -> DisconnectCause.MISSED
                STATE_DIALING -> DisconnectCause.ERROR
                else -> DisconnectCause.REMOTE
            })
            call.controlOffered == false -> close(DisconnectCause.ANSWERED_ELSEWHERE)
            else -> {
                display(call)
                val control = call.control
                connectionCapabilities = (if (ReceiverState.microphoneAvailable) CAPABILITY_MUTE else 0) or
                    (if (relay.canReplyToCall(id)) CAPABILITY_RESPOND_VIA_TEXT else 0) or
                    (if (control?.owned == true && control.hold) CAPABILITY_SUPPORT_HOLD or CAPABILITY_HOLD else 0)
                if (control != null && !control.owned && call.state != "ringing") {
                    close(if (state == STATE_RINGING) DisconnectCause.ANSWERED_ELSEWHERE else DisconnectCause.OTHER)
                } else if (call.state == "held" && state != STATE_HOLDING) {
                    setOnHold()
                } else if (call.state == "active" && state != STATE_ACTIVE) {
                    if (outgoing || relay.answeredLocally(id) || control?.owned == true) setActive()
                    else close(DisconnectCause.ANSWERED_ELSEWHERE)
                }
            }
        }
    }

    override fun onAnswer() = relay.answer(id, ReceiverState.audioMode == "two_way" || ReceiverState.inCall?.simulated == true)
    override fun onAnswer(videoState: Int) = onAnswer()
    override fun onReject() = end(DisconnectCause.REJECTED)
    override fun onReject(reason: Int) = onReject()
    override fun onReject(replyMessage: String?) {
        if (replyMessage.isNullOrBlank()) onReject()
        else if (relay.declineWithSms(id, replyMessage)) localEnd = DisconnectCause.REJECTED
    }
    override fun onAbort() = end(DisconnectCause.CANCELED)
    override fun onDisconnect() = end(DisconnectCause.LOCAL)
    override fun onHold() { relay.control(id, "hold") }
    override fun onUnhold() {
        val active = ReceiverState.managedCalls.values.any { it.id != id && it.state == "active" && it.control?.owned == true }
        relay.control(id, if (active) "swap" else "resume", ReceiverState.audioMode == "two_way")
    }
    override fun onPlayDtmfTone(c: Char) { relay.tone(id, c) }

    private fun end(cause: Int) {
        Log.i("EzcallReceiver", "Telecom requested call end, cause=$cause, state=$state")
        val previousEnd = localEnd
        localEnd = cause
        if (relay.end(id)) return
        localEnd = previousEnd
        if (!ReceiverState.connected) {
            close(cause)
        } else if (!ReceiverState.canEndRealCalls && ReceiverState.call(id)?.simulated != true) {
            android.widget.Toast.makeText(relay.ezcallContext(), R.string.r_end_on_sender, android.widget.Toast.LENGTH_LONG).show()
        } else if (!ReceiverState.canControlCurrentCall && !relay.isDialing(id)) {
            close(cause)
        }
    }

    @Deprecated("Telecom audio callback for Android 12 and 13")
    override fun onCallAudioStateChanged(audioState: android.telecom.CallAudioState?) {
        audioState?.let { relay.setSystemMuted(id, it.isMuted) }
    }

    override fun onMuteStateChanged(isMuted: Boolean) = relay.setSystemMuted(id, isMuted)

    private fun close(cause: Int) {
        ReceiverState.listeners.remove(::refresh)
        relay.systemCalls.remove(id, this)
        setDisconnected(DisconnectCause(cause))
        destroy()
    }
}
