package app.ezcall.receiver

import app.ezcall.android.ezcallContext
import app.ezcall.android.BleAudioReception
import android.Manifest.permission
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import app.ezcall.android.AudioTestLog
import app.ezcall.android.AudioTestMetric
import app.ezcall.android.LanAudio
import app.ezcall.android.PairKey
import app.ezcall.android.ReceiverTestStep
import app.ezcall.android.SenderNetwork
import app.ezcall.android.SimRoutes
import app.ezcall.android.SmsCursor
import app.ezcall.android.TEST_ECHO_SEQUENCE
import app.ezcall.android.Wire
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

internal object ReceiverState {
    val listeners = mutableSetOf<() -> Unit>()
    var data = ReceiverData()
    var paired = false
    var connected = false
    var detail = ""
    var canControl = false
    var canDial = false
    var canSendSms = false
    var canScheduleSms = false
    var schedules: List<ScheduledMessage>? = null
    var scheduleBusy = false
    var scheduleCreated: Boolean? = null
    var canWriteContacts = false
    var contactPending = false
    var senderBattery: Int? = null
    var senderNetworkAllowed: Boolean? = null
    var senderInternet: Boolean? = null
    var senderStatusSeen = false
    var phoneTools: JSONObject? = null
    var phoneToolsPending = false
    var phoneToolOutcome: String? = null
    var carrierText: String? = null
    var carrierSession: String? = null
    var simRoutes: SimRoutes? = null
    var networkPending = false
    var networkFailed = false
    var audioMode = "none"
    var inCall: ReceivedCall? = null
    var managedCalls: Map<String, ReceivedCall> = emptyMap()
    var callControls = false
    var perSimAccounts = false
    fun call(id: String?) = managedCalls[id] ?: inCall?.takeIf { it.id == id }
    var presentedCall: String? = null
    val canControlCurrentCall get() = connected && inCall?.controlOffered != false && (canControl || inCall?.simulated == true)
    fun canPresentIncoming(id: String?) =
        id != null && paired && canControlCurrentCall && inCall?.id == id && inCall?.state == "ringing"
    var pendingCall = false
    var pendingSms = false
    var attempts = emptyList<SmsAttempt>()
    fun visibleMessages() = if (attempts.isEmpty()) data.messages else
        (data.messages + attempts.filter { it.syncedID == null }.map { it.sms }).sortedByDescending { it.date }
    var syncing = false
    var microphoneOffered = false
    var microphoneAvailable = false
    var microphoneLive = false
    var audioTest: ReceiverAudioTest? = null
    var lastCallAudio: AudioTestLog? = null
    fun changed() { listeners.toList().forEach { it() } }
}

private const val CALL_AUDIO_REPORT_TITLE = "ezcall Receiver real-call audio report"
private fun Context.callAudioReportPreferences() = getSharedPreferences("receiver_call_audio_report", Context.MODE_PRIVATE)
internal fun Context.lastCallAudioReport() = ReceiverState.lastCallAudio?.text(CALL_AUDIO_REPORT_TITLE)
    ?: callAudioReportPreferences().getString("last", null)

internal class ReceiverAudioTest(val id: String, context: Context) {
    val log = AudioTestLog("Receiver", id.takeIf {
        runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
    }, SystemClock::elapsedRealtime).apply { describeDevice(context) }
}

internal fun AudioTestLog.audioChecks() = listOf(
    ReceiverTestStep.CUE_PLAYED in this,
    ReceiverTestStep.MIC_SIGNAL in this,
    ReceiverTestStep.ECHO_PLAYED in this
)

internal class CallAction(val id: String, val command: String, val startedAt: Long) {
    fun accepts(callID: String, state: String) = id == callID &&
        (state == "ended" || (command != "call_end" && state == "active") ||
            (command == "call_dial" && state == "dialing"))
}

internal class ReceiverService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var vault: ReceiverVault
    private lateinit var key: PairKey
    private var link: BleReceiver? = null
    private var secret: ByteArray? = null
    private var enrolling = false
    private var leaving = false
    private var microphone = false
    private var microphoneDeferred = false
    private var audio: ReceiverAudio? = null
    private var playbackReady = false
    private var seal: Wire.AudioSeal? = null
    private var audioID: String? = null
    private var audioSession: Int? = null
    private var lastReadyID = 0
    private var pendingReadyID = 0
    private var audioCommitted = false
    private var lanAudio: LanAudio? = null
    private var reportedAudioID: String? = null
    private var pairedAudio = false
    private var downlinkReception = BleAudioReception()
    private var audioModeRequested = false
    private var senderSignal: Int? = null
    private var pendingSmsID: String? = null
    private var contactWrite: Pair<String, (String) -> Unit>? = null
    private var pendingSmsRecoverable = false
    private var smsLookupSupported = false
    private var checkingSms = false
    private val smsTimeout = Runnable {
        if (pendingSmsID != null && state.connected) {
            if (!checkingSms && smsLookupSupported) checkPendingSms() else finishSms(SMS_UNCONFIRMED)
        }
    }
    private var pendingNetworkID: String? = null
    private var phoneRequest: Pair<String, String>? = null
    private var pendingCall: CallAction? = null
    private val pendingCallID get() = pendingCall?.id
    val systemCalls = mutableMapOf<String, RelayConnection>()
    private val locallyAnswered = mutableSetOf<String>()
    var awaitingSystemCall: String? = null
        private set
    fun answeredLocally(id: String) = id in locallyAnswered
    fun isDialing(id: String) = pendingCallID == id && state.inCall == null && state.connected
    private var lastCallAlert: String? = null
    private var snapshot: Snapshot? = null
    private var syncAgain = false
    private var smsWorkflow = false
    private var smsReadRequest: Triple<String, Boolean, Set<String>>? = null
    private var smsScheduleRequest: Pair<String, String>? = null
    private var watchSmsSchedules = false
    private var refreshSmsSchedules = false
    private var sharing: Pair<Boolean?, Boolean?>? = null
    private var incrementalSync = false
    private val syncTimeout = Runnable { finishSync("Sync timed out. Try again.") }
    private var recovery: Recovery? = null
    private var resumeSupported = false
    private var supportsAudioRoute = false
    private var supportsAudioRouteV2 = false
    private var closing = false
    private val state get() = ReceiverState
    private val alerts get() = getSystemService(NotificationManager::class.java)
    private var callChannel = "ringing_calls"

    private class Snapshot(val id: String, val cursor: SmsCursor?) {
        var begun = false
        var country = ""
        val unreadRows = mutableSetOf<Long>()
        val messages = linkedMapOf<String, ReceivedSms>()
        val contacts = linkedMapOf<String, ReceivedContact>()
        var live = emptyList<ReceivedSms>()
    }
    private data class Recovery(val id: String, val deadline: Long, var confirmedActive: Boolean = false)

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        key = PairKey(this)
        vault = ReceiverVault(this)
        state.paired = key.exists()
        state.data = if (state.paired) vault.load() else ReceiverData()
        pendingSmsID = if (state.paired) vault.pendingSms() else null
        pendingSmsRecoverable = pendingSmsID != null
        state.pendingSms = pendingSmsRecoverable
        if (state.paired) RelayConnectionService.register(this)
        current = this
        updateChannels()
    }

    private fun updateChannels() {
        val locale = ezcallContext()
        // Android freezes channel sound on creation. Keep an existing user's explicit choice.
        val legacy = alerts.getNotificationChannel("calls")
        if (legacy != null && (legacy.hasUserSetImportance() ||
                (Build.VERSION.SDK_INT >= 30 && legacy.hasUserSetSound()))) callChannel = legacy.id
        alerts.createNotificationChannels(listOf(
            NotificationChannel("link", locale.getString(R.string.r_channel_link), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(callChannel, locale.getString(R.string.r_channel_calls), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(Settings.System.DEFAULT_RINGTONE_URI, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
            },
            NotificationChannel("messages", locale.getString(R.string.r_channel_messages), NotificationManager.IMPORTANCE_DEFAULT)
        ))
    }

    fun refreshLocale() {
        updateChannels()
        if (link != null && !leaving) updateForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ReceiverBluetooth.canScan(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (leaving) return START_NOT_STICKY
        updateForeground()
        if (link == null) {
            val pairing = intent?.getByteArrayExtra(PAIR)
            intent?.removeExtra(PAIR)
            val saved = runCatching { key.load() }.getOrElse {
                show("The saved pairing cannot be opened. Forget it and scan a fresh code.")
                stopSelf()
                return START_NOT_STICKY
            }
            val credential = saved ?: pairing
            if (credential == null || credential.size != 32) {
                stopSelf()
                return START_NOT_STICKY
            }
            if (saved != null) pairing?.fill(0)
            enrolling = saved == null
            secret = credential
            val next = if (saved != null) runCatching { key.load("next") }.getOrNull() else null
            link = BleReceiver(this, handler, credential, next, ::rekey, ::show, ::receive, ::playPacket, ::disconnected,
                testLog = { testLog(state.inCall?.id) }, realCallLog = ::realAudioLog)
                .also { it.start() }
            if (enrolling) handler.postDelayed({
                if (enrolling) {
                    show("Pairing timed out. Show a new QR code on the sending phone and scan again.")
                    stopSelf()
                }
            }, 120_000)
        }
        return if (ReceiverBluetooth.needsLocation()) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        closing = true
        handler.removeCallbacksAndMessages(null)
        link?.stop()
        stopAudio()
        secret?.fill(0)
        if (current === this) current = null
        disconnected()
        super.onDestroy()
    }

    fun forget() {
        if (leaving) return
        if (!runCatching { vault.clear(); key.forget() }.isSuccess) {
            show("Could not remove the saved link. Try again.")
            return
        }
        leaving = true
        RelayConnectionService.unregister(this)
        enrolling = false
        state.paired = false
        state.audioTest = null
        state.data = ReceiverData()
        state.attempts = emptyList()
        clearSmsAlerts()
        alerts.cancel(CALL_ALERT)
        show("Pairing removed.")
        stopAudio()
        stopSelf()
    }

    fun sync() {
        if (!state.connected || sharing == null || leaving || closing) return
        if (snapshot != null || smsReadRequest != null) {
            syncAgain = true
            return
        }
        val cursor = if (!incrementalSync) null else if (smsWorkflow && !state.data.smsWorkflow) SmsCursor.START
            else state.data.smsCursor ?: SmsCursor.START
        val request = Snapshot(id(), cursor)
        val body = JSONObject().put("watch", true).put("smsCursor", cursor?.encode())
        if (smsWorkflow && cursor != null) body.put("smsWorkflow", 1)
        if (cursor != null) body.put("contactsVersion", state.data.contactsVersion)
        if (!send("sync", request.id, body)) return
        snapshot = request
        state.syncing = true
        show("Syncing messages and contacts…")
        armSyncTimeout()
    }

    private fun armSyncTimeout() {
        handler.removeCallbacks(syncTimeout)
        if (snapshot != null && audioID == null) handler.postDelayed(syncTimeout, 60_000)
    }

    fun test() {
        if (!state.connected) return
        val request = id()
        if (send("ping", request)) {
            ping = request
            show("Testing the connection…")
            handler.postDelayed({
                if (ping == request) {
                    ping = null
                    show("The sending phone did not answer the test.")
                }
            }, 6_000)
        }
    }

    fun setSenderInternet(enabled: Boolean) {
        if (!state.connected || state.networkPending || state.senderInternet == null ||
            state.senderInternet == enabled) return
        val request = id()
        if (send("network_set", request,
                JSONObject().put("setting", SenderNetwork.INTERNET_TOGGLE.field).put("enabled", enabled))) {
            pendingNetworkID = request
            state.networkPending = true
            state.networkFailed = false
            handler.postDelayed({ if (pendingNetworkID == request) finishNetwork(false) }, 35_000)
        } else state.networkFailed = true
        state.changed()
    }

    private fun finishNetwork(ok: Boolean) {
        pendingNetworkID = null
        state.networkPending = false
        state.networkFailed = !ok
        state.changed()
    }

    fun usePhoneTool(action: String, body: JSONObject = JSONObject()) {
        if (!state.connected || state.phoneTools == null || phoneRequest != null) return
        val request = id()
        if (action == "ussd_send") {
            state.carrierSession = null
            state.carrierText = null
        }
        state.phoneToolOutcome = null
        if (send("phone_tools_set", request, body.put("action", action))) {
            phoneRequest = request to action
            state.phoneToolsPending = true
            handler.postDelayed({
                if (phoneRequest?.first == request) finishPhoneTool(JSONObject().put("outcome", "unknown"))
            }, 55_000)
        } else state.phoneToolOutcome = "unknown"
        state.changed()
    }

    private fun finishPhoneTool(result: JSONObject) {
        val (id, action) = phoneRequest ?: return
        val outcome = result.optString("outcome", "unknown")
        if (outcome == "verify_link" && action == "airplane" &&
            send("phone_tools_set", id, JSONObject().put("action", "airplane_ack"))) return
        phoneRequest = null
        state.phoneToolsPending = false
        state.phoneToolOutcome = if (outcome == "verify_link") "unknown" else outcome
        if (action.startsWith("ussd_")) {
            state.carrierSession = (result.opt("session") as? String)?.takeIf { it.length == 36 }
            state.carrierText = (result.opt("text") as? String)?.take(2_000)
        }
        state.changed()
    }

    fun answer(callID: String, allowMic: Boolean) {
        testLog(callID)?.add("Receiver action: answer, microphoneRequested=$allowMic")
        if (!state.canControlCurrentCall || state.call(callID)?.state != "ringing" || state.pendingCall) return
        prepareMicrophone(allowMic)
        if (send("call_answer", callID)) {
            testStep(ReceiverTestStep.ANSWER_QUEUED, callID)
            locallyAnswered.add(callID)
            waitForCall(callID, "call_answer", "Answering on the sending phone…")
        } else {
            testStep(ReceiverTestStep.ANSWER_FAILED, callID)
            releaseMicrophone()
        }
    }

    fun end(callID: String) {
        testLog(callID)?.add("Receiver action: end, state=${state.inCall?.state ?: "none"}")
        val call = state.call(callID)
        if ((!state.canControlCurrentCall || call == null ||
            call.control?.let { !it.owned && call.state != "ringing" } == true) && !isDialing(callID)) return
        if (send("call_end", callID)) {
            testStep(ReceiverTestStep.END_QUEUED, callID)
            if (audioID == callID) stopAudio()
            waitForCall(callID, "call_end", "Ending the call…")
        } else testStep(ReceiverTestStep.END_FAILED, callID)
    }

    fun control(callID: String, action: String, allowMic: Boolean = false): Boolean {
        val call = state.managedCalls[callID] ?: return false
        val control = call.control ?: return false
        if (!state.connected || !state.canControl || !state.callControls || state.pendingCall) return false
        val valid = when (action) {
            "hold" -> control.owned && control.hold && call.state == "active"
            "resume", "swap" -> control.owned && control.hold && call.state == "held"
            "handset" -> control.owned && call.state == "active"
            "take" -> control.take && !control.owned && call.state == "active"
            else -> false
        }
        if (!valid) return false
        if (action == "take" && !allowMic) {
            show("Allow microphone access to take the call.")
            return false
        }
        if (action in setOf("take", "resume", "swap") && audioID == null) prepareMicrophone(allowMic)
        if (send("call_control", callID, JSONObject().put("action", action))) return true
        if (audioID == null) releaseMicrophone()
        show("The sending phone could not complete the call action.")
        return false
    }

    fun tone(callID: String, digit: Char): Boolean {
        val call = state.managedCalls[callID] ?: return false
        if (!state.connected || !state.callControls || call.control?.owned != true || call.state != "active" ||
            digit !in "0123456789*#") return false
        return send("call_dtmf", callID, JSONObject().put("digit", digit.toString()))
    }

    fun outgoingAudioIssue(allowMic: Boolean): Int? =
        requiredCallAudio(state.audioMode, allowMic && checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)

    fun dial(number: String, allowMic: Boolean, sim: Int? = null): String? {
        if (!state.connected || !state.canDial || state.inCall != null || state.pendingCall) return null
        outgoingAudioIssue(allowMic)?.let { issue ->
            show(getString(issue))
            return null
        }
        val address = number.trim()
        if (address.isEmpty() || address.length > 128 || address.none(Char::isDigit)) {
            show("Enter a valid phone number.")
            return null
        }
        prepareMicrophone(allowMic)
        val request = id()
        if (send("call_dial", request, JSONObject().put("address", address).put("sim", sim))) {
            waitForCall(request, "call_dial", "Dialing from the sending phone…")
            return request
        } else releaseMicrophone()
        return null
    }

    fun sendSms(number: String, body: String, sim: Int? = null): Boolean {
        if (!state.connected || !state.canSendSms || pendingSmsID != null) return false
        val address = smsRecipient(number)
        if (address == null || !Wire.validSmsBody(body)) {
            show("Enter a phone number and a message of up to 1,024 UTF-8 bytes.")
            return false
        }
        if (conversationKey(address, state.data.country) in state.data.smsLocal.blocked) return false
        val request = id()
        if (smsLookupSupported && runCatching { vault.savePendingSms(request) }.isFailure) {
            show("Could not save this SMS request on this phone.")
            return false
        }
        pendingSmsID = request
        pendingSmsRecoverable = smsLookupSupported
        if (!send("sms_send", request, JSONObject().put("address", address).put("body", body).put("sim", sim))) {
            if (state.connected) finishSms(SMS_UNCONFIRMED)
            return false
        }
        state.pendingSms = true
        val sms = ReceivedSms(request, address, body, System.currentTimeMillis(), "out")
        state.attempts = (state.attempts + SmsAttempt(sms, "Sending SMS…")).takeLast(100)
        show("Sending SMS…")
        handler.postDelayed(smsTimeout, 30_000)
        return true
    }

    fun markSms(ids: Set<String>, read: Boolean, manual: Boolean = true) {
        val data = state.data
        val local = data.smsLocal
        val messages = data.messages.filter { it.id in ids && it.direction == "in" &&
            (local.unread(it) == read || manual && it.read == null && it.id !in local.read) }
        if (messages.isEmpty()) return
        val changed = messages.associate { it.id to read }
        val pending = if (local.mirrorRead) local.pending + changed.keys else local.pending
        if (updateData(data.copy(smsLocal = local.copy(read = local.read + changed, pending = pending)))) {
            if (read) changed.keys.forEach(::clearSmsAlert)
            flushSmsRead()
        }
    }

    private fun flushSmsRead() {
        val local = state.data.smsLocal
        if (!state.connected || !smsWorkflow || !local.mirrorRead || smsReadRequest != null || snapshot != null) return
        val eligible = state.data.messages.filter { it.row != null && it.id in local.pending && it.id in local.read }
        val read = local.read[eligible.firstOrNull()?.id] ?: return
        val batch = eligible.filter { local.read[it.id] == read }.take(50)
        val request = id()
        val items = JSONArray(batch.map { JSONObject().put("id", it.id).put("row", it.row) })
        if (!send("sms_read", request, JSONObject().put("read", read).put("items", items))) return
        smsReadRequest = Triple(request, read, batch.mapTo(mutableSetOf()) { it.id })
        handler.postDelayed({
            if (smsReadRequest?.first == request) {
                smsReadRequest = null
                if (syncAgain) { syncAgain = false; sync() }
            }
        }, 15_000)
    }

    private fun finishSmsRead(id: String, result: JSONObject) {
        val (_, read, batch) = smsReadRequest?.takeIf { it.first == id } ?: return
        smsReadRequest = null
        val local = state.data.smsLocal
        val acknowledged = batch.filter { local.read[it] == read }.toSet()
        val applied = result.optJSONArray("applied")
        if (applied != null) {
            val accepted = (0 until minOf(applied.length(), 50)).mapNotNull { applied.opt(it) as? String }
                .filter { it in acknowledged }.toSet()
            val messages = state.data.messages.map { if (it.id in accepted) it.copy(read = read) else it }
            if (updateData(state.data.copy(messages = messages, smsLocal = local.copy(
                    read = local.read - accepted, pending = local.pending - acknowledged)))) flushSmsRead()
        }
        if (syncAgain && smsReadRequest == null) { syncAgain = false; sync() }
    }

    fun editSmsLocal(transform: (SmsLocal) -> SmsLocal): Boolean {
        val data = state.data
        val updated = transform(data.smsLocal)
        val deleted = updated.deleted - data.smsLocal.deleted
        if (!updateData(data.copy(smsLocal = updated, messages = data.messages.filterNot { it.id in deleted }))) return false
        val suppressed = (updated.muted - data.smsLocal.muted) + (updated.blocked - data.smsLocal.blocked)
        data.messages.filter { conversationKey(it.address, data.country) in suppressed }.forEach { clearSmsAlert(it.id) }
        if (deleted.isNotEmpty()) {
            state.attempts = state.attempts.filterNot { it.sms.id in deleted || it.syncedID in deleted }
            deleted.forEach(::clearSmsAlert)
            state.changed()
        }
        return true
    }

    fun requestSmsSchedules(): Boolean {
        watchSmsSchedules = true
        if (smsScheduleRequest != null) {
            refreshSmsSchedules = true
            return false
        }
        refreshSmsSchedules = false
        return sendSmsSchedule("sms_schedule_list", JSONObject())
    }

    fun scheduleSms(address: String, body: String, at: Long, sim: Int?): Boolean {
        val number = smsRecipient(address) ?: return false
        if (!Wire.validSmsBody(body)) return false
        if (conversationKey(number, state.data.country) in state.data.smsLocal.blocked) return false
        return sendSmsSchedule("sms_schedule", JSONObject().put("address", number).put("body", body).put("at", at).put("sim", sim))
    }

    fun cancelSmsSchedule(id: String): Boolean = sendSmsSchedule("sms_cancel", JSONObject().put("schedule", id))

    private fun sendSmsSchedule(type: String, body: JSONObject): Boolean {
        if (!state.canScheduleSms || !state.connected || smsScheduleRequest != null) return false
        val request = if (type == "sms_schedule") UUID.nameUUIDFromBytes(body.toString().toByteArray()).toString() else id()
        if (!send(type, request, body)) return false
        smsScheduleRequest = request to type
        state.scheduleBusy = true
        if (type == "sms_schedule") state.scheduleCreated = null
        state.changed()
        handler.postDelayed({
            if (smsScheduleRequest?.first == request) {
                smsScheduleRequest = null
                state.scheduleBusy = false
                show("Schedule was not confirmed. Refresh scheduled messages before trying again.")
                if (refreshSmsSchedules) requestSmsSchedules()
            }
        }, 15_000)
        return true
    }

    private fun finishSmsSchedule(id: String, result: JSONObject) {
        val type = smsScheduleRequest?.takeIf { it.first == id }?.second ?: return
        smsScheduleRequest = null
        state.scheduleBusy = false
        if (type == "sms_schedule") state.scheduleCreated = result.optBoolean("ok")
        state.schedules = result.optJSONArray("items")?.read(100) {
            val itemID = it.optString("id")
            val at = it.optLong("at")
            val status = it.optString("state")
            if (!runCatching { UUID.fromString(itemID).toString() == itemID }.getOrDefault(false) ||
                at <= 0 || status !in setOf("scheduled", "sending", "sent", "failed", "unconfirmed", "canceled")) null
            else ScheduledMessage(itemID, at, it.optString("address").take(40), status)
        }
        if (!result.optBoolean("ok")) show("Could not change scheduled messages on the sending phone.")
        else if (type == "sms_schedule") show("SMS scheduled on the sending phone.")
        else state.changed()
        if (refreshSmsSchedules) requestSmsSchedules()
    }

    private fun clearSmsAlert(id: String) = alerts.cancel("sms:$id", SMS_ALERT)

    private fun clearSmsAlerts() {
        alerts.cancel(SMS_ALERT)
        alerts.activeNotifications.filter { it.id == SMS_ALERT && it.tag?.startsWith("sms:") == true }
            .forEach { alerts.cancel(it.tag, it.id) }
    }

    fun saveContact(contact: ReceivedContact?, name: String, numbers: List<String>, result: (String) -> Unit) {
        if (!state.connected || !state.canWriteContacts) { result("denied"); return }
        if (contactWrite != null) { result("busy"); return }
        if (contact != null && contact.revision == null) { result("stale"); return }
        val id = UUID.randomUUID().toString()
        val body = JSONObject().put("name", name).put("numbers", org.json.JSONArray(numbers))
        if (contact != null) body.put("contactId", contact.id).put("revision", contact.revision)
        contactWrite = id to result
        state.contactPending = true
        if (!send("contact_save", id, body)) {
            finishContactWrite(id, "unconfirmed")
            return
        }
        handler.postDelayed({ finishContactWrite(id, "unconfirmed") }, 15_000)
        state.changed()
    }

    fun favoriteContact(contact: ReceivedContact): Boolean {
        val data = state.data
        if (!data.contacts.contains(contact) || sharing?.second == false) return false
        val key = contact.favoriteKey
        return updateData(data.copy(favoriteContacts = if (key in data.favoriteContacts)
            data.favoriteContacts - key else data.favoriteContacts + key))
    }

    private fun finishContactWrite(id: String, status: String) {
        val pending = contactWrite?.takeIf { it.first == id } ?: return
        contactWrite = null
        state.contactPending = false
        if (status == "saved" || status == "stale") sync()
        pending.second(status)
        state.changed()
    }

    fun mute() {
        if (state.microphoneAvailable) {
            muted = !muted
            if (muted) clearMicrophonePackets()
            state.microphoneLive = !muted
            realAudioLog()?.add("Microphone muted=$muted")
            testStep(if (muted) ReceiverTestStep.MIC_MUTED else ReceiverTestStep.MIC_UNMUTED)
            state.changed()
        }
    }

    fun enableMicrophone(id: String, allowed: Boolean) {
        if (!state.connected || state.inCall?.id != id || audioID != id || !state.microphoneOffered || microphone) return
        prepareMicrophone(allowed)
        if (microphone) startMicrophone()
    }

    fun retryDeferredMicrophone() {
        if (microphoneDeferred) audioID?.let { enableMicrophone(it, allowed = true) }
    }

    private fun testLog(id: String?) = state.audioTest?.takeIf { it.id == id }?.log

    private fun realAudioLog() = state.lastCallAudio?.takeIf { audioID != null && audioID == reportedAudioID }

    private fun testStep(step: ReceiverTestStep, id: String? = state.inCall?.id) {
        val log = testLog(id) ?: return
        if (!log.record(step)) return
        val call = state.inCall
        if (call != null && call.id == id && call.simulated && call.state == "active" && call.testAudioDiagnostics &&
            step != ReceiverTestStep.LINK_LOST) {
            if (!send("test_audio_status", call.id, JSONObject().put("step", step.name).put("elapsed_ms", log.elapsedMs()))) {
                log.record(ReceiverTestStep.STATUS_NOT_QUEUED)
            }
        }
        state.changed()
    }

    fun setSystemMuted(id: String, value: Boolean) {
        if (systemCalls[id] == null) return
        if (value != muted) realAudioLog()?.add("System microphone muted=$value")
        muted = value
        if (muted) clearMicrophonePackets()
        state.microphoneLive = state.microphoneAvailable && !value
        testStep(if (muted) ReceiverTestStep.MIC_MUTED else ReceiverTestStep.MIC_UNMUTED, id)
        state.changed()
    }

    private var muted = false
    private var ping: String? = null

    private fun rekey(used: ByteArray, next: ByteArray): Boolean {
        check(!leaving && !closing)
        try {
            if (enrolling) vault.clear()
            key.save(used, next)
        } catch (error: Exception) {
            if (enrolling) throw error
            return false
        }
        if (enrolling) RelayConnectionService.register(this)
        enrolling = false
        state.paired = true
        return true
    }

    private fun receive(message: JSONObject) {
        val type = message.getString("type")
        val id = message.optString("id")
        if (leaving) return
        when (type) {
            "ready" -> {
                if (state.connected) return
                check(state.paired && !enrolling)
                state.connected = true
                updateCallPriority()
                updateForeground()
                show("Connected over Bluetooth.")
            }
            "capabilities" -> {
                val firstCapabilities = sharing == null
                state.canControl = message.optBoolean("control")
                state.canDial = message.optBoolean("dial")
                state.callControls = message.optBoolean("call_controls")
                state.perSimAccounts = message.optBoolean("sim_phone_accounts")
                state.canSendSms = message.optBoolean("send_sms")
                state.audioMode = message.optString("audio", "none")
                supportsAudioRoute = message.optBoolean("audio_route")
                supportsAudioRouteV2 = message.optBoolean("audio_route_v2")
                resumeSupported = message.optBoolean("resume_call")
                val interrupted = recovery
                if (interrupted != null && resumeSupported && SystemClock.elapsedRealtime() < interrupted.deadline) {
                    send("call_resume", interrupted.id, JSONObject().put("audio", if (seal != null) "1" else "0"))
                }
                val grants = (message.opt("texts") as? Boolean) to (message.opt("contacts") as? Boolean)
                state.canWriteContacts = grants.second == true && message.opt("contact_write") == true
                if (!state.canWriteContacts) contactWrite?.let { finishContactWrite(it.first, "unconfirmed") }
                val supportsPages = message.optBoolean("incremental_sync")
                val workflow = message.optInt("sms_workflow") == 1
                val workflowChanged = smsWorkflow != workflow
                smsWorkflow = workflow
                val scheduleWasAllowed = state.canScheduleSms
                state.canScheduleSms = workflow && message.optBoolean("sms_schedule")
                if (!state.canScheduleSms) {
                    smsScheduleRequest = null
                    refreshSmsSchedules = false
                    state.scheduleBusy = false
                    state.scheduleCreated = null
                    state.schedules = null
                } else if (!scheduleWasAllowed && watchSmsSchedules) requestSmsSchedules()
                val restartSync = sharing != grants || supportsPages != incrementalSync || workflowChanged
                if (restartSync) {
                    // Sender can discard already queued frames when sharing changes.
                    handler.removeCallbacks(syncTimeout)
                    snapshot = null
                    state.syncing = false
                    syncAgain = false
                }
                sharing = grants
                incrementalSync = supportsPages
                if (grants.first == false) clearSmsAlerts()
                val retained = state.data.retainSharedData(grants.first, grants.second)
                if (restartSync && grants.first == false) state.attempts = emptyList()
                if (retained != state.data) {
                    val saved = updateData(retained)
                    if (!saved) state.data = retained
                }
                val mirror = workflow && grants.first == true && message.optBoolean("sms_read_write")
                if (!mirror) smsReadRequest = null
                if (state.data.smsLocal.mirrorRead != mirror) {
                    updateData(state.data.copy(smsLocal = state.data.smsLocal.copy(mirrorRead = mirror,
                        pending = if (mirror) state.data.smsLocal.pending else emptySet())))
                }
                if (restartSync || syncAgain && smsReadRequest == null) {
                    syncAgain = false
                    sync()
                }
                if (mirror) flushSmsRead()
                smsLookupSupported = message.optBoolean("sms_status")
                if (firstCapabilities && pendingSmsID != null) checkPendingSms()
                state.changed()
            }
            "contact_result" -> finishContactWrite(id, message.optString("status"))
            "pong" -> if (id == ping) {
                ping = null
                show("Connection test passed.")
            }
            "sender_status" -> {
                state.senderStatusSeen = true
                state.phoneTools = message.optJSONObject("phone_tools")
                if (state.phoneTools?.optBoolean("phone_allowed") != true) {
                    state.carrierSession = null
                    state.carrierText = null
                }
                val routes = message.optJSONObject("sim_routes")?.let(SimRoutes::parse)
                if (state.perSimAccounts && (routes != state.simRoutes ||
                    routes?.available(calls = true)?.isNotEmpty() == true && !RelayConnectionService.hasSimAccounts(this))) {
                    RelayConnectionService.register(this, routes)
                }
                state.simRoutes = routes
                state.senderBattery = (message.opt("battery") as? Int)?.let(SenderNetwork::batteryPercent)
                state.senderNetworkAllowed = message.opt("network_allowed") as? Boolean
                state.senderInternet = if (state.senderNetworkAllowed == true) {
                    message.opt(SenderNetwork.INTERNET_TOGGLE.field) as? Boolean
                } else null
                val signal = SenderNetwork.cellularSignalLevel(message.opt(SenderNetwork.CELLULAR_SIGNAL_FIELD))
                if (senderSignal != signal) {
                    senderSignal = signal
                    alerts.notify(LINK_ALERT, linkNotification())
                }
                state.changed()
            }
            "network_result" -> if (pendingNetworkID != null && id == pendingNetworkID) {
                finishNetwork(message.opt("ok") == true)
            }
            "phone_tools_result" -> if (phoneRequest?.first == id) finishPhoneTool(message)
            "call" -> message.call()?.let(::receiveCall)
            "call_error" -> if (id == pendingCallID || state.call(id) != null || id == recovery?.id) {
                testStep(ReceiverTestStep.CALL_ERROR, id)
                if (state.call(id)?.state == "ringing") {
                    locallyAnswered.remove(id)
                }
                if (id == pendingCallID) {
                    pendingCall = null
                    state.pendingCall = false
                    if (audio == null) releaseMicrophone()
                }
                if (recovery?.id == id) finishRecovery()
                updateCallPriority()
                show(message.optString("message", "The sending phone could not complete the call action.").take(250))
            }
            "call_resumed" -> if (recovery?.id == id) {
                recovery = null
                testStep(if (message.optBoolean("audio")) ReceiverTestStep.LINK_RESUMED
                    else ReceiverTestStep.AUDIO_NOT_RESUMED, id)
                if (message.optBoolean("audio")) {
                    show("Call reconnected.")
                    updateAudioReadiness()
                } else {
                    if (supportsAudioRouteV2) stopPlayback() else stopAudio()
                    show("Call reconnected.")
                }
            }
            "sms" -> message.sms()?.let { sms ->
                receiveSms(if (sms.direction == "in" && sms.read == null) sms.copy(read = false) else sms)
            }
            "sms_read_result" -> finishSmsRead(id, message)
            "sms_schedule_changed" -> if (watchSmsSchedules && state.canScheduleSms) requestSmsSchedules()
            "sms_schedule_result" -> finishSmsSchedule(id, message)
            "sync_changed" -> sync()
            "sms_result" -> if (id == pendingSmsID) {
                val sent = message.optBoolean("sent")
                finishSms(if (sent) "SMS sent." else message.optString("message", "The sending phone could not send this SMS.").take(250))
                if (sent) sync()
            }
            "sms_status" -> if (id == pendingSmsID && message.optString("state") == "unknown") finishSms(SMS_UNCONFIRMED)
            "audio_start" -> startAudio(id, message)
            "audio_active" -> if (id == audioID && recovery == null && audioSession != null &&
                message.optInt("audio_session") == audioSession && pendingReadyID > 0 &&
                message.optInt("ready_id") == pendingReadyID && playbackReady && state.microphoneAvailable) {
                val mode = message.optString("mode")
                if (mode != "normal" && mode != "redirect") return
                audioCommitted = true
                realAudioLog()?.add("Sender call audio active in ${mode} mode")
                show("Call audio is on this phone.")
            }
            "audio_retry", "audio_stop" -> if (id == audioID || audioID == null && (state.call(id) != null || id == pendingCallID)) {
                if (audioSession != null && message.optInt("audio_session") != audioSession) return
                val retrying = type == "audio_retry"
                if (!retrying) testStep(ReceiverTestStep.AUDIO_STOPPED, id)
                val preserveMic = retrying || state.managedCalls.values.any { it.control?.owned == true }
                if (preserveMic) stopPlayback() else stopAudio()
                val messageText = if (retrying) "Connecting…" else message.optString("message")
                if (state.call(id)?.state != "held" || messageText.isNotEmpty()) {
                    show(messageText.ifEmpty { "Call audio is on the sending phone." }.take(250))
                }
            }
            "sync_begin", "sms_batch", "sms_unread_batch", "contacts_batch", "sync_end", "error" -> receiveSnapshot(type, id, message)
            "unpair" -> if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
                vault.clear()
                key.forget()
                leaving = true
                RelayConnectionService.unregister(this)
                state.paired = false
                state.audioTest = null
                state.data = ReceiverData()
                state.attempts = emptyList()
                stopAudio()
                clearSmsAlerts()
                alerts.cancel(CALL_ALERT)
                send("unpair_ack", id)
                show("The sending phone removed this link.")
                handler.postDelayed({ stopSelf() }, 700)
            }
        }
    }

    private fun receiveCall(call: ReceivedCall) {
        val previous = state.inCall
        val priorManaged = state.managedCalls[call.id]
        if (call.control != null && priorManaged == null && call.state != "ended" && state.managedCalls.size >= 8) return
        val existing = state.data.calls.find { it.id == call.id }
        val action = pendingCall?.takeIf { it.id == call.id }?.command
        val kind = when {
            call.state == "ringing" -> CallKind.INCOMING
            call.state == "dialing" || action == "call_dial" -> CallKind.OUTGOING
            call.state == "ended" && (priorManaged ?: previous?.takeIf { it.id == call.id })?.state == "ringing" &&
                action != "call_end" -> CallKind.MISSED
            call.control != null -> if (call.control.incoming) CallKind.INCOMING else CallKind.OUTGOING
            else -> existing?.kind
        }
        if (call.simulated && call.state != "ended" && state.audioTest?.id != call.id) {
            state.audioTest = ReceiverAudioTest(call.id, this)
            testLog(call.id)?.let { link?.describeTestLink(it) }
        }
        recovery?.let {
            if (it.id == call.id && call.controlOffered == false) finishRecovery()
            else if (it.id == call.id) it.confirmedActive = call.state == "active" || call.state == "dialing"
            else if (call.control == null && call.state != "ended") finishRecovery()
        }
        if (call.control != null) {
            state.managedCalls = if (call.state == "ended") state.managedCalls - call.id
                else state.managedCalls + (call.id to call)
            state.inCall = state.managedCalls.values.foregroundCall()
        } else when (call.state) {
            "ringing", "dialing", "active" -> state.inCall = call
            "ended" -> if (previous?.id == call.id) state.inCall = null
        }
        val completedAction = pendingCall?.takeIf { it.accepts(call.id, call.state) }
        if (completedAction != null) {
            testLog(call.id)?.add("Receiver ${completedAction.command} confirmed: state=${call.state} after ${SystemClock.elapsedRealtime() - completedAction.startedAt}ms")
            pendingCall = null
            state.pendingCall = false
        }
        if (call.controlOffered == false && locallyAnswered.remove(call.id)) {
            pendingCall = null
            state.pendingCall = false
            stopAudio()
        }
        updateCallPriority()
        val ringingID = state.inCall?.takeIf { it.state == "ringing" && it.controlOffered != false }?.id
        if (lastCallAlert != ringingID) {
            alerts.cancel(CALL_ALERT)
            lastCallAlert = ringingID
            awaitingSystemCall = ringingID
            val ringing = state.inCall?.takeIf { it.id == ringingID }
            if (ringing != null && ringingID != null) {
                if (state.canControlCurrentCall && RelayConnectionService.report(this, ringing)) {
                    handler.postDelayed({ if (awaitingSystemCall == ringingID) ringFallback(ringingID) }, 5_000)
                } else ringFallback(ringingID)
            }
        }
        if (call.state == "ended") {
            if (recovery?.id == call.id) finishRecovery()
            if (audioID == call.id || call.control == null && previous?.id == call.id) {
                val preserveMic = call.control != null && state.managedCalls.values.any { it.control?.owned == true }
                if (preserveMic) stopPlayback() else stopAudio()
            }
            locallyAnswered.remove(call.id)
        }
        if (call.simulated) {
            val step = when (call.state) {
                "ringing" -> ReceiverTestStep.RINGING
                "active" -> ReceiverTestStep.ACTIVE
                else -> ReceiverTestStep.ENDED
            }
            testStep(step, call.id)
            state.changed()
        }
        else updateData(state.data.copy(calls = (listOf(call.copy(kind = kind)) + state.data.calls.filterNot { it.id == call.id })
            .sortedByDescending { it.date }.take(100)))
        if (completedAction != null && call.state != "dialing") {
            show(if (call.state == "ended") "Call ended." else "Call connected.")
        }
    }

    private fun receiveSms(sms: ReceivedSms) {
        if (sharing?.first == false || sms.id in state.data.smsLocal.deleted) return
        val known = state.data.messages.any { it.id == sms.id }
        snapshot?.let { it.live = mergeSms(listOf(sms), it.live, keepHistory = true) }
        val saved = updateData(state.data.mergeSmsPage(listOf(sms), state.data.smsCursor))
        if (saved && !known && sms.direction == "in") alertSms(sms)
    }

    private fun receiveSnapshot(type: String, id: String, packet: JSONObject) {
        val stage = snapshot?.takeIf { it.id == id } ?: return
        armSyncTimeout()
        when (type) {
            "sync_begin" -> {
                stage.begun = true
                stage.country = packet.optString("country").uppercase(java.util.Locale.ROOT)
                    .takeIf { it.length == 2 && it.all { letter -> letter in 'A'..'Z' } }.orEmpty()
            }
            "error" -> finishSync(packet.optString("message", "Sync failed. Try again.").take(250))
            "sms_batch" -> if (stage.begun) packet.getJSONArray("items").read(100, JSONObject::sms).forEach {
                if (stage.messages.size < 100) stage.messages[it.id] = it
            }
            "sms_unread_batch" -> if (stage.begun && smsWorkflow) {
                val rows = packet.optJSONArray("rows") ?: return finishSync("Sync failed. Try again.")
                if (rows.length() > 250 || stage.unreadRows.size + rows.length() > 5_000) return finishSync("Sync failed. Try again.")
                for (index in 0 until rows.length()) {
                    val row = rows.optLong(index, -1)
                    if (row <= 0) return finishSync("Sync failed. Try again.")
                    stage.unreadRows.add(row)
                }
            }
            "contacts_batch" -> if (stage.begun) packet.getJSONArray("items").read(5_000, JSONObject::contact).forEach {
                if (stage.contacts.size < 5_000) stage.contacts[it.id] = it
            }
            "sync_end" -> if (stage.begun) {
                val smsAllowed = sharing?.first != false
                val cursor = (packet.opt("smsCursor") as? String)?.let(SmsCursor::decode)
                val more = smsAllowed && packet.optBoolean("moreSMS")
                val version = (packet.opt("contactsVersion") as? String)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                val floor = (packet.opt("smsReadFloor") as? String)?.let(SmsCursor::decode)
                val ceiling = (packet.opt("smsReadCeiling") as? String)?.let(SmsCursor::decode)
                val hasReadState = packet.has("smsReadFloor") || packet.has("smsReadCeiling")
                if ((hasReadState && (!smsWorkflow || floor == null || ceiling == null || floor > ceiling || more)) ||
                    (packet.has("smsCursor") && (stage.cursor == null || cursor == null || cursor < stage.cursor)) ||
                    (more && (cursor == null || cursor == stage.cursor || stage.messages.isEmpty())) ||
                    (packet.has("contactsVersion") && version == null)) {
                    finishSync("Sync failed. Try again.")
                    return
                }
                var data = state.data.copy(country = stage.country.ifEmpty { state.data.country })
                if (smsAllowed) {
                    val page = stage.messages.values + stage.live
                    if (cursor != null) data = data.mergeSmsPage(page, cursor).copy(smsWorkflow = smsWorkflow || data.smsWorkflow)
                    else if (stage.cursor == null && data.smsCursor == null) data = data.mergeSmsPage(page, null)
                    else if (stage.cursor == null) data = data.mergeSmsPage(page, data.smsCursor)
                    if (floor != null && ceiling != null) {
                        data = data.copy(messages = data.messages.map { sms ->
                            if (sms.direction != "in" || sms.row == null || SmsCursor(sms.date, sms.row) !in floor..ceiling) sms
                            else sms.copy(read = sms.row !in stage.unreadRows)
                        })
                    }
                }
                if (sharing?.second != false && (stage.cursor == null || version != null)) {
                    val contacts = stage.contacts.values.sortedBy { it.name.lowercase() }
                    data = data.copy(contacts = contacts, contactsVersion = version,
                        favoriteContacts = retainContactFavorites(data.contacts, contacts, data.favoriteContacts))
                }
                val before = state.data
                if (data != before && !updateData(data)) {
                    finishSync("Could not save the sync. Try again.")
                } else {
                    if (hasReadState && before != data) {
                        val unread = before.messages.filter(before.smsLocal::unread).mapTo(mutableSetOf()) { it.id }
                        data.messages.filter { it.id in unread && !data.smsLocal.unread(it) }.forEach { clearSmsAlert(it.id) }
                    }
                    if (more) syncAgain = true
                    finishSync(if (more) "Syncing messages and contacts…" else "Messages and contacts are up to date.")
                }
            }
        }
    }

    private fun updateData(data: ReceiverData): Boolean {
        val saved = runCatching { vault.save(data) }.isSuccess
        if (saved) {
            if (data.messages !== state.data.messages) {
                state.attempts = reconcileAttempts(state.attempts, state.data.messages, data.messages, data.country)
            }
            state.data = data
            state.changed()
        } else show("Could not save relayed data on this phone.")
        return saved
    }

    private fun waitForCall(id: String, command: String, detail: String) {
        val action = CallAction(id, command, SystemClock.elapsedRealtime())
        pendingCall = action
        state.pendingCall = true
        updateCallPriority()
        show(detail)
        handler.postDelayed({
            if (pendingCall === action) {
                pendingCall = null
                state.pendingCall = false
                updateCallPriority()
                if (audio == null) releaseMicrophone()
                testLog(id)?.add("Receiver $command timed out after ${SystemClock.elapsedRealtime() - action.startedAt}ms")
                testStep(if (command == "call_end") ReceiverTestStep.END_TIMEOUT else ReceiverTestStep.ANSWER_TIMEOUT, id)
                show("Call status was not confirmed. Check the sending phone.")
            }
        }, 16_000)
    }

    private fun updateCallPriority() {
        link?.setCallPriority(state.inCall != null || pendingCallID != null)
    }

    private fun prepareMicrophone(requested: Boolean) {
        if (checkSelfPermission(permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            testStep(ReceiverTestStep.MIC_PERMISSION_MISSING)
            return
        }
        if (!requested) {
            testStep(ReceiverTestStep.MIC_NOT_REQUESTED)
            return
        }
        microphoneDeferred = false
        microphone = true
        runCatching { updateForeground() }.onFailure {
            microphone = false
            microphoneDeferred = true
            testStep(ReceiverTestStep.MIC_FOREGROUND_FAILED)
            Log.w("EzcallReceiver", "Could not enable microphone foreground service: ${it.javaClass.simpleName}")
        }
    }

    private fun releaseMicrophone() {
        val wasEnabled = microphone
        microphone = false
        state.microphoneAvailable = false
        state.microphoneLive = false
        if (wasEnabled && !closing) runCatching { updateForeground() }
    }

    private fun startAudio(id: String, message: JSONObject) {
        if (state.call(id) == null && pendingCallID != id) return
        val offerReceivedAt = SystemClock.elapsedRealtime()
        Log.i("EzcallReceiver", "Call audio offer received")
        testStep(ReceiverTestStep.AUDIO_START, id)
        val keyBytes = runCatching { java.util.Base64.getDecoder().decode(message.getString("key")) }.getOrNull()
        if (keyBytes?.size != 32) {
            keyBytes?.fill(0)
            testStep(ReceiverTestStep.INVALID_AUDIO_KEY, id)
            return
        }
        stopPlayback()
        val cipher = Wire.AudioSeal(keyBytes, Wire.AudioSeal.IPHONE_TO_ANDROID, Wire.AudioSeal.ANDROID_TO_IPHONE)
        seal = cipher
        audioID = id
        audioSession = message.optInt("audio_session").takeIf { supportsAudioRouteV2 && it > 0 }
        if (audioSession != null) {
            lanAudio = LanAudio.connect(this, message, keyBytes, onAudio = { path, packet ->
                handler.post { if (lanAudio === path) playPacket(packet) }
            }, onFallback = { path, packet, expires ->
                handler.post {
                    if (lanAudio === path && microphoneSending()) link?.sendAudio(packet, expires, expires - 80)
                }
            })
        }
        keyBytes.fill(0)
        pairedAudio = message.optBoolean("audio_pairs")
        downlinkReception = BleAudioReception()
        armSyncTimeout()
        state.microphoneOffered = message.optBoolean("uplink")
        if (!state.microphoneOffered) {
            releaseMicrophone()
            testStep(ReceiverTestStep.MIC_NOT_OFFERED, id)
        }
        val manager = getSystemService(AudioManager::class.java)
        val log = testLog(id)
        if (log == null && state.inCall?.simulated != true && reportedAudioID != id) {
            reportedAudioID = id
            state.lastCallAudio = AudioTestLog("Receiver", now = SystemClock::elapsedRealtime).apply {
                describeDevice(this@ReceiverService)
                add("Audio offer at ${java.time.Instant.now()}")
                link?.describeTestLink(this)
            }
        }
        val diagnostics = log ?: realAudioLog()
        val echoSequence = message.optLong("test_echo_sequence", -1L)
            .takeIf { log != null && it == TEST_ECHO_SEQUENCE }
        val usesSystemCall = systemCalls[id]?.state == android.telecom.Connection.STATE_ACTIVE
        diagnostics?.add("Audio setup: uplink=${state.microphoneOffered} pairedPackets=$pairedAudio micEnabled=$microphone systemCall=$usesSystemCall")
        val detail: ((String) -> Unit)? = diagnostics?.let { report -> { message ->
            val at = SystemClock.elapsedRealtime()
            handler.post { report.add("$message (worker to handler=${SystemClock.elapsedRealtime() - at}ms)") }
            Unit
        } }
        audioModeRequested = !usesSystemCall
        val routing = audioRouting.submit {
            val startedAt = SystemClock.elapsedRealtime()
            if (!usesSystemCall) runCatching {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
            }.onFailure { detail?.invoke("Audio communication mode failed: ${it.javaClass.simpleName}") }
            // The test stays on the call route. On the loudspeaker the microphone would hear the cue and pass its own
            // check without anyone speaking.
            if (detail != null) {
                val output = runCatching {
                    val stream = AudioManager.STREAM_VOICE_CALL
                    val device = if (Build.VERSION.SDK_INT >= 31) manager.communicationDevice?.type else null
                    "communication device type=${device ?: "unknown"} volume=${manager.getStreamVolume(stream)}/${manager.getStreamMaxVolume(stream)}"
                }.getOrDefault("Android did not provide device and volume information")
                detail("Audio output: $output route setup=${SystemClock.elapsedRealtime() - startedAt}ms")
            }
        }
        audio = ReceiverAudio(routing, {
            handler.post {
                if (seal === cipher) {
                    playbackReady = true
                    val detail = "Call audio playback ready ${SystemClock.elapsedRealtime() - offerReceivedAt}ms after offer"
                    Log.i("EzcallReceiver", detail)
                    diagnostics?.add(detail)
                    testStep(ReceiverTestStep.PLAYBACK_READY, id)
                    updateAudioReadiness()
                }
            }
        }, { error ->
            handler.post {
                if (seal === cipher) {
                    diagnostics?.add("Audio playback exception: ${error.javaClass.simpleName}")
                    testStep(ReceiverTestStep.PLAYBACK_FAILED, id)
                    stopAudio()
                    show("Audio stopped. Continue the call on the sending phone.")
                }
            }
        }, onTestStep = if (state.audioTest?.id == id) { step ->
            handler.post { if (seal === cipher) testStep(step, id) }
        } else null, onTestDetail = detail,
            onTestPlayedPacket = log?.let { test -> { sequence -> test.track(AudioTestMetric.PCM_WRITTEN, sequence) } },
            testLog = log, echoSequence = echoSequence, paired = pairedAudio)
        if (microphone) startMicrophone()
    }

    private fun startMicrophone() {
        val cipher = seal ?: return
        val log = testLog(audioID)
        val diagnostics = log ?: realAudioLog()
        val payloadLimit = link?.audioPayloadLimit()?.takeIf { it > 0 } ?: run {
            testStep(ReceiverTestStep.MIC_NO_BLUETOOTH_PAYLOAD, audioID)
            return
        }
        diagnostics?.add("Microphone Opus payload limit: $payloadLimit bytes")
        audio?.startMicrophone(payloadLimit, { bytes ->
            val readyAt = SystemClock.elapsedRealtime()
            val expires = readyAt + 80
            handler.post {
                if (seal !== cipher) return@post
                diagnostics?.count(AudioTestMetric.UPLINK_ENCODED)
                if (!microphoneSending()) return@post
                if (SystemClock.elapsedRealtime() >= expires) {
                    diagnostics?.count(AudioTestMetric.UPLINK_STALE)
                    return@post
                }
                val queued = runCatching {
                    val packet = cipher.seal(bytes)
                    val sent = lanAudio?.send(packet, expires) == true || link?.sendAudio(packet, expires, readyAt) == true
                    if (sent) log?.track(AudioTestMetric.UPLINK_QUEUED, Wire.AudioSeal.sequence(packet))
                    sent
                }.onFailure { error -> diagnostics?.add("Microphone packet could not be sealed or queued: ${error.javaClass.simpleName}") }.getOrDefault(false)
                diagnostics?.count(if (queued) AudioTestMetric.UPLINK_QUEUED else AudioTestMetric.UPLINK_QUEUE_REJECTED)
                testStep(if (queued) ReceiverTestStep.MIC_QUEUED else ReceiverTestStep.MIC_QUEUE_REJECTED, audioID)
            }
        }, {
            handler.post {
                if (seal === cipher) {
                    state.microphoneAvailable = true
                    state.microphoneLive = !muted
                    testStep(ReceiverTestStep.MIC_CAPTURE_STARTED, audioID)
                    Log.i("EzcallReceiver", "Microphone capture started")
                    updateAudioReadiness()
                }
            }
        }, { error ->
            handler.post {
                if (seal === cipher) {
                    Log.w("EzcallReceiver", "Microphone capture failed", error)
                    diagnostics?.add("Microphone capture exception: ${error.javaClass.simpleName}")
                    testStep(ReceiverTestStep.MIC_CAPTURE_FAILED, audioID)
                    clearMicrophonePackets()
                    releaseMicrophone()
                    microphoneDeferred = true
                    pauseAudioRoute()
                    updateAudioReadiness()
                }
            }
        })
    }

    private fun microphoneSending() = state.microphoneOffered && state.microphoneLive && state.connected && recovery == null &&
        (audioSession == null || audioCommitted)

    private fun clearMicrophonePackets() {
        lanAudio?.discardPending()
        link?.clearMicrophonePackets()
    }

    private fun updateAudioReadiness() {
        val id = audioID ?: return
        if (!playbackReady || !state.connected || recovery != null) return
        if (state.inCall?.simulated == true) {
            state.changed()
            return
        }
        if (supportsAudioRoute && state.microphoneAvailable && pendingReadyID == 0) {
            val revision = ++lastReadyID
            pendingReadyID = revision
            val body = audioSession?.let { JSONObject().put("audio_session", it).put("ready_id", revision) }
            val queued = send("audio_ready", id, body ?: JSONObject())
            if (!queued) pendingReadyID = 0
            realAudioLog()?.add("Receiver audio ready: sent=$queued")
        }
        if (audioID == id && state.connected) {
            when {
                state.microphoneAvailable && (audioSession == null || audioCommitted) ->
                    show("Call audio is on this phone.")
                state.microphoneOffered && !state.microphoneAvailable -> show(
                    if (checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        "Connecting…" else "Allow microphone access to take the call.")
                !state.microphoneOffered -> show("Listening on this phone. Speak into the sending phone.")
                else -> state.changed()
            }
        }
    }

    private fun pauseAudioRoute() {
        val revision = pendingReadyID
        val session = audioSession
        pendingReadyID = 0
        audioCommitted = false
        lanAudio?.discardPending()
        audio?.discardPlayback()
        if (!supportsAudioRoute || (session != null && revision == 0)) return
        val id = audioID ?: return
        val body = session?.let { JSONObject().put("audio_session", it).put("ready_id", revision) }
        send("audio_paused", id, body ?: JSONObject())
    }

    private fun playPacket(packet: ByteArray) {
        if (recovery != null || (audioSession != null && !audioCommitted)) return
        val log = testLog(state.inCall?.id)
        val cipher = seal ?: run {
            if (log?.count(AudioTestMetric.DOWNLINK_BEFORE_SETUP) == 1) log.add("Audio arrived before Receiver had an active audio setup")
            return
        }
        val frame = cipher.open(packet)
        if (frame == null) {
            log?.count(AudioTestMetric.DOWNLINK_REJECTED)
            testStep(ReceiverTestStep.PACKET_REJECTED, audioID)
        }
        else {
            log?.count(AudioTestMetric.DOWNLINK_AUTHENTICATED)
            val sequence = Wire.AudioSeal.sequence(packet)
            downlinkReception.record(sequence, TEST_ECHO_SEQUENCE.takeIf { log != null })
            log?.track(AudioTestMetric.DOWNLINK_AUTHENTICATED, sequence)
            if (pairedAudio) {
                val (first, second) = Wire.AudioSeal.splitPair(frame) ?: return
                val firstSequence = if (log == null) sequence * 2 else sequence
                val secondSequence = if (log == null) firstSequence + 1 else sequence
                if (audio?.offer(first, firstSequence) == true) log?.count(AudioTestMetric.PLAYBACK_QUEUE_DROPPED)
                if (audio?.offer(second, secondSequence) == true) log?.count(AudioTestMetric.PLAYBACK_QUEUE_DROPPED)
            } else if (audio?.offer(frame, sequence) == true) log?.count(AudioTestMetric.PLAYBACK_QUEUE_DROPPED)
            testStep(ReceiverTestStep.PACKET_AUTHENTICATED, audioID)
        }
    }

    private fun stopPlayback() {
        val downlink = "${if (lanAudio == null) "BLE" else "Call"} downlink RX: ${downlinkReception.report(if (pairedAudio) 40 else 20)}"
        testLog(audioID)?.let {
            it.add(downlink)
            it.add("Receiver closing the audio path")
        }
        clearMicrophonePackets()
        realAudioLog()?.let { report ->
            report.add(downlink)
            audio?.playbackSummary()?.let { report.add(it) }
            report.add("Receiver closing the audio path")
            callAudioReportPreferences().edit().putString("last", report.text(CALL_AUDIO_REPORT_TITLE)).apply()
        }
        pauseAudioRoute()
        lanAudio?.close()
        lanAudio = null
        audio?.close()
        audio = null
        seal = null
        audioID = null
        audioSession = null
        lastReadyID = 0
        pairedAudio = false
        playbackReady = false
        state.microphoneOffered = false
        state.microphoneAvailable = false
        state.microphoneLive = false
        armSyncTimeout()
        if (audioModeRequested) {
            audioModeRequested = false
            val manager = getSystemService(AudioManager::class.java)
            audioRouting.execute { runCatching { manager.mode = AudioManager.MODE_NORMAL } }
        }
    }

    private fun stopAudio() {
        stopPlayback()
        releaseMicrophone()
        microphoneDeferred = false
        muted = false
    }

    private fun disconnected() {
        realAudioLog()?.add("Bluetooth disconnected during call audio")
        testStep(ReceiverTestStep.LINK_LOST)
        val hadUnconfirmedSms = pendingSmsID != null && !pendingSmsRecoverable
        handler.removeCallbacks(smsTimeout)
        checkingSms = false
        smsLookupSupported = false
        if (recovery == null && state.connected && resumeSupported && !leaving && !closing && audioID != null &&
            state.call(audioID)?.state in setOf("active", "dialing")) {
            val interrupted = Recovery(checkNotNull(audioID), SystemClock.elapsedRealtime() + 18_000)
            recovery = interrupted
            if (audioSession != null) {
                stopPlayback()
            } else {
                pendingReadyID = 0
                audioCommitted = false
            }
            handler.postDelayed({
                if (recovery === interrupted) {
                    testStep(ReceiverTestStep.RECOVERY_TIMEOUT, interrupted.id)
                    finishRecovery()
                }
            }, 18_000)
        } else if (recovery == null || leaving || closing) {
            state.inCall = null
            stopAudio()
        } else recovery?.confirmedActive = false
        state.connected = false
        state.managedCalls = recovery?.let { interrupted ->
            state.managedCalls.filterKeys { it == interrupted.id }
        }.orEmpty()
        if (leaving || closing) {
            locallyAnswered.clear()
        }
        state.callControls = false
        state.perSimAccounts = false
        state.canControl = false
        state.canDial = false
        state.canSendSms = false
        state.canWriteContacts = false
        contactWrite?.let { finishContactWrite(it.first, "unconfirmed") }
        state.senderBattery = null
        senderSignal = null
        state.senderNetworkAllowed = null
        state.senderInternet = null
        state.senderStatusSeen = false
        state.phoneTools = null
        if (state.phoneToolsPending) state.phoneToolOutcome = "unknown"
        state.phoneToolsPending = false
        state.carrierSession = null
        state.carrierText = null
        phoneRequest = null
        state.simRoutes = null
        if (state.networkPending) state.networkFailed = true
        state.networkPending = false
        pendingNetworkID = null
        state.audioMode = "none"
        state.pendingCall = false
        if (hadUnconfirmedSms || leaving || closing) {
            if (pendingSmsID != null) setSmsStatus(SMS_UNCONFIRMED)
            pendingSmsID = null
            pendingSmsRecoverable = false
        }
        state.pendingSms = pendingSmsID != null
        state.syncing = false
        snapshot = null
        syncAgain = false
        sharing = null
        smsWorkflow = false
        smsReadRequest = null
        smsScheduleRequest = null
        refreshSmsSchedules = false
        state.canScheduleSms = false
        state.schedules = null
        state.scheduleBusy = false
        state.scheduleCreated = null
        incrementalSync = false
        handler.removeCallbacks(syncTimeout)
        lastCallAlert = null
        awaitingSystemCall = null
        ping = null
        pendingCall = null
        if (hadUnconfirmedSms) smsUnconfirmed = true
        alerts.cancel(CALL_ALERT)
        if (!closing) updateForeground()
        state.changed()
    }

    private var smsUnconfirmed = false

    private fun finishRecovery() {
        val interrupted = recovery ?: return
        recovery = null
        stopAudio()
        if (state.inCall?.id == interrupted.id && !interrupted.confirmedActive) state.inCall = null
        updateCallPriority()
        show("Call audio returned to the sending phone.")
    }

    private fun finishSync(detail: String) {
        snapshot = null
        state.syncing = false
        handler.removeCallbacks(syncTimeout)
        show(detail)
        flushSmsRead()
        if (syncAgain && smsReadRequest == null) {
            syncAgain = false
            sync()
        }
    }

    private fun finishSms(detail: String) {
        handler.removeCallbacks(smsTimeout)
        checkingSms = false
        setSmsStatus(detail)
        if (pendingSmsRecoverable) runCatching { vault.savePendingSms(null) }
        pendingSmsID = null
        pendingSmsRecoverable = false
        state.pendingSms = false
        show(detail)
    }

    private fun checkPendingSms() {
        val id = pendingSmsID ?: return
        if (!smsLookupSupported || !send("sms_status", id)) return finishSms(SMS_UNCONFIRMED)
        checkingSms = true
        setSmsStatus(SMS_CHECKING)
        show(SMS_CHECKING)
        handler.removeCallbacks(smsTimeout)
        handler.postDelayed(smsTimeout, 35_000)
    }

    private fun setSmsStatus(detail: String) {
        state.attempts = state.attempts.map { if (it.sms.id == pendingSmsID) it.copy(detail = detail) else it }
    }

    private fun send(type: String, id: String, body: JSONObject = JSONObject()): Boolean =
        link?.send(body.put("type", type).put("id", id)) == true

    private fun show(detail: String) {
        state.detail = if (smsUnconfirmed) {
            smsUnconfirmed = false
            "$detail Check the sending phone before retrying the unconfirmed SMS."
        } else detail
        state.changed()
    }

    private fun linkNotification(): Notification {
        val localized = ezcallContext()
        val signal = senderSignal.takeIf { state.connected }
        val detail = if (signal != null) {
            localized.getString(R.string.r_sender_cellular_signal, signal, SenderNetwork.MAX_SIGNAL_LEVEL)
        } else localized.getString(if (state.connected) R.string.r_bt_connected else R.string.r_wait_sender)
        return Notification.Builder(this, "link")
            .setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(localized.getString(R.string.r_receiver_name))
            .setContentText(detail)
            .apply { if (signal != null) setProgress(SenderNetwork.MAX_SIGNAL_LEVEL, signal, false) }
            .setContentIntent(open())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    private fun updateForeground() {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (Build.VERSION.SDK_INT >= 30 && microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
            (if (ReceiverBluetooth.needsLocation()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        startForeground(LINK_ALERT, linkNotification(), types)
    }

    fun ringFallback(callID: String) {
        val call = state.inCall
        if (awaitingSystemCall != callID || call?.id != callID ||
            call.state != "ringing" || systemCalls[callID] != null) return
        awaitingSystemCall = null
        if (!alerts.areNotificationsEnabled()) return
        val screen = PendingIntent.getActivity(this, 0, receiverCallScreen(callID), PendingIntent.FLAG_IMMUTABLE)
        val locale = ezcallContext()
        val incoming = locale.getString(R.string.r_call_incoming)
        val description = locale.getString(R.string.r_call_from_sender)
        val public = Notification.Builder(this, callChannel)
            .setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(incoming)
            .setContentText(description)
            .build()
        val notification = Notification.Builder(this, callChannel)
            .setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(incoming)
            .setContentText(if (call.address.isBlank()) description else
                state.data.name(call.address, description).let { if (it == call.address) locale.receiverNumberDisplay(it) else it })
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(screen)
            .apply {
                if (Build.VERSION.SDK_INT < 34 || alerts.canUseFullScreenIntent()) setFullScreenIntent(screen, true)
            }
            .setOngoing(true)
            .build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        alerts.notify(CALL_ALERT, notification)
    }

    private fun alertSms(sms: ReceivedSms) {
        val thread = conversationKey(sms.address, state.data.country)
        if (!alerts.areNotificationsEnabled() || thread in state.data.smsLocal.muted ||
            thread in state.data.smsLocal.blocked || !state.data.smsLocal.unread(sms)) return
        val locale = ezcallContext()
        val body = sms.body.ifBlank { locale.getString(R.string.r_open_message_alert) }
        val redacted = Notification.Builder(this, "messages")
            .setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(locale.getString(R.string.r_new_relayed))
            .build()
        alerts.notify("sms:${sms.id}", SMS_ALERT, NotificationCompat.Builder(this, "messages")
            .setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(state.data.name(sms.address, locale.getString(R.string.r_unknown)))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSilent(state.inCall?.state == "active")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(redacted)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .apply {
                addAction(NotificationCompat.Action.Builder(0, locale.getString(R.string.sms_mark_read),
                    smsAction(sms, SmsNotificationAction.READ, mutable = false)).setAuthenticationRequired(true).build())
                if (state.canSendSms && smsRecipient(sms.address) != null) {
                    addAction(NotificationCompat.Action.Builder(0, locale.getString(R.string.sms_reply),
                        smsAction(sms, SmsNotificationAction.REPLY, mutable = true))
                        .addRemoteInput(androidx.core.app.RemoteInput.Builder(SmsNotificationAction.TEXT)
                            .setLabel(locale.getString(R.string.sms_reply)).build())
                        .setAuthenticationRequired(true).setShowsUserInterface(false).build())
                }
                if (smsCode(sms.body) != null) {
                    val copy = Intent(this@ReceiverService, ConversationActivity::class.java)
                        .setIdentifier("copy:${sms.id}").putExtra("address", sms.address)
                        .putExtra("messageID", sms.id).putExtra("copySmsCode", true)
                    addAction(0, locale.getString(R.string.sms_copy_code), PendingIntent.getActivity(this@ReceiverService, 0,
                        copy, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT))
                }
            }
            .setContentIntent(PendingIntent.getActivities(this, SMS_ALERT, arrayOf(
                Intent(this, ReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(this, ConversationActivity::class.java).setIdentifier(sms.id)
                    .putExtra("address", sms.address).putExtra("messageID", sms.id)
            ), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build())
    }

    private fun smsAction(sms: ReceivedSms, action: String, mutable: Boolean): PendingIntent {
        val intent = Intent(this, SmsNotificationAction::class.java).setAction(action)
            .setIdentifier(sms.id).putExtra("id", sms.id)
        return PendingIntent.getBroadcast(this, 0, intent,
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
    }

    private fun open() = PendingIntent.getActivity(this, 0,
        Intent(this, ReceiverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    companion object {
        internal fun requiredCallAudio(mode: String, micAllowed: Boolean): Int? = when {
            mode != "two_way" -> R.string.r_dial_two_way_needed
            !micAllowed -> R.string.r_dial_microphone_needed
            else -> null
        }

        private const val PAIR = "pairing"
        private const val LINK_ALERT = 20
        private const val CALL_ALERT = 21
        private const val SMS_ALERT = 22
        private val audioRouting = Executors.newSingleThreadExecutor { Thread(it, "ezcall-audio-route") }
        var current: ReceiverService? = null
            private set

        fun start(context: Context, secret: ByteArray? = null) {
            context.startForegroundService(Intent(context, ReceiverService::class.java).apply {
                if (secret != null) putExtra(PAIR, secret)
            })
        }

        private fun id() = UUID.randomUUID().toString()
    }
}

internal class ReceiverBoot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED) ||
            ReceiverBluetooth.needsLocation() || !ReceiverBluetooth.hasPermission(context) || !PairKey(context).exists()) return
        runCatching { ReceiverService.start(context) }
    }
}
