package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.Notification
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.CallLog
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal data class RelayState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val qr: String? = null,
    val detail: String? = null,
    val tested: Boolean = false,
    val pairingExpiresAt: Long? = null,
    val receivers: List<ReceiverDevice> = emptyList(),
    val localHotspot: LocalHotspotSnapshot = LocalHotspotSnapshot(),
    val bluetoothOff: Boolean = false
) {
    val waitingForBluetooth get() = detail == "Waiting for Bluetooth to turn on." ||
        (running && bluetoothOff && !connected && receivers.any { !it.paused })
    val reconnectingReceiver get() =
        running && !connected && qr == null && !waitingForBluetooth && receivers.any { !it.paused }

    companion object {
        var current = RelayState()
            private set
        var listener: ((RelayState) -> Unit)? = null
        var cancelPairing: (() -> Unit)? = null
        var addReceiver: (() -> Unit)? = null
        var pauseReceiver: ((String, Boolean) -> Unit)? = null
        var forget: ((String) -> Unit)? = null
        var refreshAudio: (() -> Unit)? = null
        var refreshSharing: (() -> Unit)? = null
        var useHandsetAudio: ((String) -> Unit)? = null
        var handsetAudioCallId: String? = null
            set(value) {
                if (field == value) return
                field = value
                callAudioListeners.toList().forEach { it() }
            }
        val callAudioListeners = mutableSetOf<() -> Unit>()
        var audio: CallAudio.Status? = null
            private set
        var automaticSetupIssue: AudioSetupDiagnostics.ShizukuIssue? = null
        var vpnStatus = R.string.ez_health_inactive
            set(value) {
                if (field == value) return
                field = value
                listener?.invoke(current)
            }
        val calibration = CallAudioCalibration()
        var pezhvak: List<Pezhvak> = emptyList()
            private set
        var pezhvakReceiver: String? = null
            private set

        fun reportPezhvak(receiver: String?, result: List<Pezhvak>) {
            if (pezhvak == result && pezhvakReceiver == receiver) return
            pezhvakReceiver = receiver
            pezhvak = result
            listener?.invoke(current)
        }
        var recordingCallId: String? = null
            private set
        var recordingStartedAt: Long = 0L
            private set
        var recordingAvailableCallId: String? = null
            private set
        var recordingMessage: String? = null
            private set
        val recordingListeners = mutableSetOf<() -> Unit>()
        @Volatile var lastAudioDelivery: String? = null
        @Volatile var lastUplinkReception: String? = null
        @Volatile var lastAudioSetup: String? = null

        fun setRecordingState(callId: String?, startedAt: Long = 0L, message: String? = null) {
            if (recordingCallId == callId && recordingStartedAt == startedAt && recordingMessage == message) return
            recordingCallId = callId
            recordingStartedAt = startedAt
            recordingMessage = message
            callAudioListeners.toList().forEach { it() }
            recordingListeners.toList().forEach { it() }
        }

        fun setRecordingAvailable(callId: String?) {
            if (recordingAvailableCallId == callId) return
            recordingAvailableCallId = callId
            notifyRecordingsChanged()
            callAudioListeners.toList().forEach { it() }
        }

        fun notifyRecordingsChanged() {
            recordingListeners.toList().forEach { it() }
        }

        fun clearRecordingState() {
            recordingCallId = null
            recordingStartedAt = 0L
            recordingAvailableCallId = null
            recordingMessage = null
            callAudioListeners.toList().forEach { it() }
            recordingListeners.toList().forEach { it() }
        }

        fun set(state: RelayState) {
            val linkChanged = current.connected != state.connected
            current = state
            if (linkChanged) SenderInCallService.current?.refreshNotices()
            listener?.invoke(state)
        }

        fun setAudio(status: CallAudio.Status?) {
            if (status != CallAudio.Status.NONE) automaticSetupIssue = null
            audio = status
            listener?.invoke(current)
        }

        fun setLocalHotspot(snapshot: LocalHotspotSnapshot) {
            if (current.localHotspot == snapshot) return
            current = current.copy(localHotspot = snapshot)
            listener?.invoke(current)
        }
    }
}

private const val DOWNLINK_HANDLER_FALLBACK_FRAMES = 16

@SuppressLint("MissingPermission")
internal class RelayService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val callAudioBubble by lazy { CallAudioBubble(this, handler) { useHandsetAudio(it, answerRinging = true) } }
    private val worker = Executors.newSingleThreadExecutor()
    // Live SMS stays on its own queue, in arrival order, so a full snapshot on `worker` cannot delay it.
    private val liveWorker = Executors.newSingleThreadExecutor()
    private val networkWorker = Executors.newSingleThreadExecutor()
    private val recordingWorker = Executors.newSingleThreadExecutor()
    private val recordingServers = mutableMapOf<String, Pair<String, RecordingLanServer>>()
    private val phoneToolsWorker = Executors.newSingleThreadExecutor()
    private val phoneTools = SenderPhoneTools(this)
    private var radioStatus: JSONObject? = null
    internal class RadioCommand(val receiver: String, val id: String, val reconnectable: Boolean) {
        var awaitingAcknowledgement = false

        fun acceptsAcknowledgement(link: ReceiverLink, requestID: String) =
            reconnectable && awaitingAcknowledgement && receiver == link.id && id == requestID
    }

    private var radioCommand: RadioCommand? = null
    private var phoneCommand: String? = null
    private var phoneSession: Pair<ReceiverLink, String>? = null
    private val linkTiming = AdaptiveLinkTiming()
    private var transport: Peripheral? = null
    private val pairings by lazy { PairedReceivers(this) }
    private var nativeRings = emptySet<String>()
    private var credentials = emptyList<ReceiverCredential>()
    private var enrollment: ReceiverCredential? = null
    private var started = false
    private var loadingKeys = false
    private var pairingRequested = false
    // Keep cleanup callbacks alive even when onDestroy removes the service handler's messages.
    private val keyResults = Handler(Looper.getMainLooper())
    private var advertised = false
    private var bluetoothOff = false
    private val owner = ReceiverCallOwner()
    private val liveLinks = java.util.concurrent.ConcurrentHashMap.newKeySet<ReceiverLink>()
    private var pairingExpiresAt = 0L
    @Volatile private var activeGeneration = 0
    private var networkStatus: JSONObject? = null
    private var localHotspot: SenderLocalHotspot? = null
    private val localHotspotHolds = mutableMapOf<String, Long>()
    private var manualHotspotPending: Boolean? = null
    private var outageRetentionUntil = 0L
    private val expireLocalHotspotHolds = Runnable {
        pruneLocalHotspotHolds()
        scheduleLocalHotspotHoldExpiry()
        updateLocalHotspot()
    }
    private val expireOutageRetention = Runnable {
        outageRetentionUntil = 0L
        updateLocalHotspot()
    }
    private var lastSenderStatus: String? = null
    private var networkBusy = false
    private var networkCommand: String? = null
    private val statusPoll = Runnable {
        publishSenderStatus()
        refreshNetwork()
    }
    private class Snapshot(val id: String, val wantsLan: Boolean) {
        var lan: LanSmsSync? = null
    }
    private val snapshots = mutableMapOf<ReceiverLink, Snapshot>()
    private var connectionTestLink: ReceiverLink? = null
    private data class DiagnosticRequest(val id: String, val waiting: MutableSet<ReceiverLink>,
                                         val reports: MutableList<JSONObject>, val finish: () -> Unit)
    private var diagnosticRequest: DiagnosticRequest? = null
    private var calibrationDiagnosticId: String? = null
    private var registered = false
    private var failure: String? = null
    private var call: Call? = null
    private val nativeCalls = SenderCallControls(this)
    private var usingNativeCalls = false
    private val nativeCallListener: () -> Unit = { refreshNativeCalls() }
    private var nativeAudioDesired: String? = null
    private val pendingNativeStates = mutableMapOf<String, Pair<String, Any>>()
    private var anonymousRing: Runnable? = null
    private val callSetupWakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:call-setup")
            .apply { setReferenceCounted(false) }
    }
    private val pendingForget = mutableMapOf<ReceiverLink, String>()
    private var stopped = false
    private var retryDelay = INITIAL_RETRY_MS
    private var advertiserRetries = 0
    private val retryTransport = Runnable { openTransport() }
    @Volatile private var callAudio: CallAudio? = null
    private val callRecorder by lazy {
        CallRecorder(applicationContext, onState = { status ->
            handler.post { if (!stopped) onRecordingState(status) }
        })
    }
    // The call that the receiving phone answered or placed. Only that call's audio moves to the receiving phone.
    private var relayedCall: String? = null
    private var handsetAudioCall: String? = null
    private var silentRecoveryCall: String? = null
    private var wifiFallbackCall: String? = null
    private var bluetoothDroppedCall: String? = null
    private var ringbackFailedCall: String? = null
    private var ringbackRetriedCall: String? = null
    // shortcut: forgotten when the Sender restarts, so its first call proves Wi-Fi again; persist it if that costs calls.
    private val wifiProvenReceivers = mutableSetOf<String>()
    private var verifiedWifiAttempt: Int? = null
    private var audioCall: String? = null
    private var sampledInternetCall: String? = null
    private var audioPublished = false
    private var audioAttempt = 0
    private val mailbox by lazy {
        Mailbox(this, nativeCalls, { callAudio }, {
            !stopped && !stoppingAudio && audioCall == null && !calibration.running &&
                calibration.phase != CallAudioCalibration.Phase.WAITING && !callRecorder.busy &&
                pendingDial == null && declineReply == null && owner.claim == null &&
                controlAllowed(permission.ANSWER_PHONE_CALLS) && CallAudio.Setup.enabled(this)
        }, { ++audioAttempt })
    }
    private var audioRouteV2 = false
    private var audioReadiness = 0
    private var lastAudioReadiness = 0
    private val activationReply = ActivationReply()
    private var audioCommitted = false
    @Volatile private var pinnedMedia: Pair<String, CallMedia>? = null
    private var manualMediaRetry: String? = null
    private var cocRecovery: CoCGattRecovery? = null
    private val watchWifiMedia = Runnable(::checkWifiMedia)
    private var wifiMissingAt: Long? = null
    private enum class AudioPathEvidence(val media: CallMedia, val direction: String, val stage: String) {
        WIFI_UPLINK(CallMedia.WIFI, "uplink_received", "authenticated"),
        WIFI_DOWNLINK(CallMedia.WIFI, "downlink_sent", "udp_submitted"),
        BLE_UPLINK(CallMedia.GATT, "uplink_received", "authenticated"),
        BLE_DOWNLINK(CallMedia.GATT, "downlink_sent", "gatt_completed"),
        COC_UPLINK(CallMedia.COC, "uplink_received", "authenticated"),
        COC_DOWNLINK(CallMedia.COC, "downlink_sent", "coc_write_completed")
    }
    // Main thread only. BLE and CoC threads hand their evidence over through noteAudioPath.
    private val audioPathEvidence = java.util.EnumSet.noneOf(AudioPathEvidence::class.java)
    private val audioPathPosts = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var audioPathRecorded = 0
    private var activeAudioRoute: String? = null
    internal data class AudioOffer(val call: String, val receiver: String, val session: Int?, val keepsWifi: Boolean) {
        fun retainsWifi(call: String, receiver: String, session: Int) =
            keepsWifi && this.call == call && this.receiver == receiver && this.session == session
    }
    private var lastAudioOffer: AudioOffer? = null
    @Volatile private var lanAudio: LanAudio? = null
    private data class DirectLanAudio(
        val callId: String,
        val attempt: Int,
        val readiness: Int,
        val lanPcmNegotiated: Boolean,
        val path: LanAudio,
        val needsMain: Boolean
    )
    // Published on the main thread for the audio/encode thread. Packets can be sealed and queued
    // to the thread-safe LanAudio directly when no calibration or route-learning bookkeeping runs.
    // The gate invalidates the snapshot atomically with pause, ready and close state changes.
    private val directLanAudio = DirectLanAudioGate<DirectLanAudio>()
    // The direct path and the main-thread fallback share one monotonically ordered submission
    // gate, and the fallback uses one bounded handler drain so a stalled main thread cannot
    // accumulate an unbounded runnable backlog.
    private val downlinkOrder = OrderedPacketGate()
    private val downlinkHandlersDropped = AtomicLong()
    private val downlinkHandlerFallback = BoundedHandlerQueue(
        capacity = DOWNLINK_HANDLER_FALLBACK_FRAMES,
        post = { runnable -> handler.post(runnable) },
        onDrop = { count ->
            val total = downlinkHandlersDropped.addAndGet(count.toLong())
            if (total == 1L || total % 100L == 0L) {
                Log.w("EzcallRelay", "Downlink audio handler backlog dropped=$total")
            }
        },
        onError = { error -> Log.w("EzcallRelay", "Downlink audio handler failed", error) }
    )
    private class CallWifiPreparation(val call: String) {
        @Volatile var path: LanAudio? = null
    }
    private val wifiPreparations = mutableMapOf<ReceiverLink, CallWifiPreparation>()
    private var offeredPreparedWifi = false
    private var tryPreparedWifi = false
    private var lanPcmNegotiated = false
    private var advertisedLanRevision = 0
    private val publishLanOffer = Runnable(::publishAudioLanOffer)
    private var audioTimeout: Runnable? = null
    private val calibration get() = RelayState.calibration
    private val expireCalibration = Runnable {
        if (calibration.phase == CallAudioCalibration.Phase.WAITING) {
            calibration.cancel()
            refreshTestOffer()
            RelayState.set(RelayState.current)
        }
    }
    private var routePlan: CallAudioRoute? = null
    private var activeSimPath = SimPath.SYSTEM
    private var completingCalibration: String? = null
    private var learningRoute: RouteStability? = null
    private var automaticUplinkConfirmed = false
    private var liveHealth: LiveCallHealth? = null
    private var audioRetry: ScheduledAudioRetry? = null
    private val audioRetryBudget = AudioRetryBudget(maxRetries = 2)
    private var restartAudioAfterStop: Long? = null
    private var stoppingAudio = false
    private var recoveringCall: CallRecovery? = null
    private var answeringCall: String? = null
    private var pendingDial: Dial? = null
    private var canceledNativeDial: CanceledDial? = null
    private var ambiguousLegacyCall: String? = null
    private var endingLegacyCall: LegacyEnd? = null
    private val endReceipts = mutableListOf<LegacyEnd>()
    private var outgoingAnswerMonitor: Thread? = null

    internal data class LegacyEnd(val callId: String, val receiver: String, val expiresAt: Long) {
        fun matches(receiver: String, callId: String?, now: Long) =
            this.receiver == receiver && (callId == null || this.callId == callId) && now < expiresAt
    }

    internal data class Call(val id: String, val address: String, val date: Long, val state: String,
                             val fromReceiver: Boolean = false, val awaitingAnswer: Boolean = false,
                             val sim: Int? = null, val direction: String? = null) {
        val isReceiverDialing get() = fromReceiver && state == "dialing"
        val canRecoverCallLink get() = state == "active" || isReceiverDialing

        fun keepsReceiverControls(owned: Boolean, localAudioActive: Boolean) =
            owned && !localAudioActive && canRecoverCallLink

        fun canRetryAudio(failedId: String, relayedId: String?, handsetId: String?) =
            state == "active" && id == failedId && id == relayedId && id != handsetId

        fun contradictsLegacyIdle(subscription: Int, subscriptionState: () -> Int?) =
            state == "active" && sim == subscription && subscriptionState() == TelephonyManager.CALL_STATE_OFFHOOK

        fun matchesLegacyForeground(request: String, states: Map<Int, Int>): Boolean {
            val subscription = sim ?: return false
            val expected = when (state) {
                "ringing" -> TelephonyManager.CALL_STATE_RINGING
                "active" -> TelephonyManager.CALL_STATE_OFFHOOK
                else -> return false
            }
            return id == request && states[subscription] == expected &&
                states.count { it.value != TelephonyManager.CALL_STATE_IDLE } == 1
        }

        fun withCallerSharing(enabled: Boolean) =
            if (enabled || fromReceiver || address.isEmpty()) this else copy(address = "")

        fun packet(callProgress: Boolean = false) = PhoneData.packet("call", id).put("address", address)
            .put("date", date).put("state", if (callProgress && awaitingAnswer && state == "active") "dialing" else state)
            .put("sim", sim).put("direction", direction)
    }

    internal data class Dial(val id: String, val address: String, val deadline: Long, val sim: Int? = null) {
        fun canCancel(request: String, active: Call?, now: Long) = id == request && active == null && now < deadline
    }

    internal class CanceledDial(val dial: Dial, val receiver: String) {
        var disconnectRequested = false

        fun hides(id: String, now: Long) = disconnectRequested && dial.id == id && now < dial.deadline
    }

    private val audioEvents = object : CallAudio.Events {
        override fun onAutomaticSetupIssue(issue: AudioSetupDiagnostics.ShizukuIssue) {
            handler.post {
                if (stopped || callAudio?.status != CallAudio.Status.NONE) return@post
                RelayState.automaticSetupIssue = issue
                RelayState.setAudio(CallAudio.Status.NONE)
                scheduleShizukuRecovery(issue)
            }
        }

        override fun onAudioStatus(status: CallAudio.Status) {
            handler.post {
                if (stopped) return@post
                if (status != CallAudio.Status.NONE && RelayState.automaticSetupIssue != null) {
                    AudioSetupDiagnostics.shizukuAttempt(this@RelayService, null)
                }
                if (status != RelayState.audio) ConnectionJournal.record(this@RelayService,
                    ConnectionJournal.Code.AUDIO_COMPONENT, status.wire)
                RelayState.setAudio(status)
                if (status == CallAudio.Status.NONE) scheduleShizukuRecovery(null)
                else handler.removeCallbacks(recoverShizuku)
                sendCapabilities()
                updateLocalHotspot()
                if (usingNativeCalls) refreshNativeCalls(force = true)
                refreshNetwork()
            }
        }

        override fun onAudioStarted(attempt: Int, key: ByteArray, uplink: Boolean, pairedDownlink: Boolean, lanPcm: Boolean,
                                    directOpus: Boolean) {
            handler.post {
                try {
                    if (mailbox.owns(attempt)) {
                        mailbox.started(attempt, uplink)
                        return@post
                    }
                    val callId = audioCall ?: return@post
                    if (stopped || attempt != audioAttempt || relayedCall != callId ||
                        !receiverHasAudio(callId) || recoveringCall != null || stoppingAudio) return@post
                    releaseCallSetupWakeLock()
                    Log.i("EzcallRelay", "Cellular audio streams opened; offering ${if (pairedDownlink) 40 else 20}ms downlink" +
                        " codec=${if (directOpus) "libopus" else "system"}")
                    closeLanAudio()
                    var media = pinnedMedia?.takeIf { it.first == callId }?.second ?: return@post
                    val peer = transport?.audioLink()
                    val verifiedPath = if (tryPreparedWifi) preparedWifi(callId, peer) else null
                    if (tryPreparedWifi) {
                        val phase = wifiPreparations[peer]?.path?.probePhase() ?: "no_offer"
                        Log.i("EzcallRelay", "Wi-Fi preparation: $phase, nativeCoC=$directOpus")
                    }
                    val prepared = verifiedPath?.takeUnless { directOpus }
                    if (prepared != null) {
                        wifiPreparations.remove(peer)
                        lanAudio = prepared
                        offeredPreparedWifi = true
                        media = CallMedia.WIFI
                        pinnedMedia = callId to media
                        transport?.selectMedia(media)
                    }
                    clearCallWifiPreparation(callId)
                    if (!audioMediaStillAvailable(callId)) return@post
                    if (media == CallMedia.WIFI && lanAudio == null) {
                        lanAudio = if (tryPreparedWifi) null else listenCallWifi(key, transport?.supportsLanAudioRefresh() == true)
                        if (lanAudio == null) {
                            if (!retryWifiOnBluetooth(callId)) {
                                stopAudio(restart = canRetryAudio(callId), reason = getString(R.string.s_audio_wifi_unavailable))
                            }
                            return@post
                        }
                    }
                    lanPcmNegotiated = lanPcm && lanAudio != null
                    val lanOffer = lanAudio?.offer
                    val keepsWifi = media == CallMedia.WIFI && audioRouteV2 && peer != null &&
                        owner.owns(callId, peer.id) && transport?.supportsLanAudioKeep(peer.id) == true &&
                        call?.let { it.id == callId && it.canRecoverCallLink } == true &&
                        !(calibration.running && calibration.callId == callId)
                    audioPublished = transport?.sendToAudio(PhoneData.packet("audio_start", callId)
                        .put("key", Base64.encodeToString(key, Base64.NO_WRAP)).put("uplink", uplink).put("dtmf", uplink)
                        .put(CallMedia.FIELD, media.wire)
                        .apply { if (HanoferAudio.matchesDevice()) put("muted_gatt_keepalive", true) }
                        .apply { if (directOpus) put(NativeCallOpus.CAPABILITY, true) }
                        .apply { if (pairedDownlink) put("audio_pairs", true) }
                        .apply { if (lanPcmNegotiated) put(LanPcm.CAPABILITY, true) }
                        .apply {
                            // Acoustic mode uses ordinary full-duplex media without speech prompts.
                            if (calibration.running && calibration.callId == callId) {
                                if (!calibration.acoustic && !calibration.liveConversation) put("audio_calibration", true)
                                if (calibration.digital) put("audio_digital", true)
                                if (calibration.guidedNumber) put("audio_number", true)
                                if (calibration.requireMic) put("pezhvak_mic", true)
                            } else if (completingCalibration == callId) put("audio_calibration", true)
                            else if (audioRouteV2) put("audio_health", true)
                        }
                        .apply { calibrationDiagnosticId?.let { put("diagnostic_id", it) } }
                        .apply { if (offeredPreparedWifi) put(LanAudio.PREPARED_FIELD, true) else lanOffer?.write(this) }
                        .apply { if (keepsWifi) put(LanAudio.KEEP_CAPABILITY, true) }
                        .apply { if (audioRouteV2) put("audio_session", attempt) }) == true
                    if (audioPublished) {
                        advertisedLanRevision = lanOffer?.revision ?: 0
                        owner.claim?.takeIf { it.call == callId }?.let {
                            lastAudioOffer = AudioOffer(callId, it.receiver, attempt.takeIf { audioRouteV2 }, keepsWifi)
                        }
                        reportAudioSetup("Call audio offer queued; waiting for the receiver")
                        val downlink = if (lanPcmNegotiated) "pcm10" else if (pairedDownlink) "opus40" else "opus20"
                        ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_OFFERED,
                            "route=${if (routePlan?.normal == false) "redirect" else "normal"}, attempt=$attempt, " +
                                "media=${ConnectionJournal.audioTransport(media, transport?.internetAudio() == true)}, " +
                                "downlink=$downlink, uplink=${if (uplink) "opus20" else "off"}")
                        val edgeTest = calibration.running && calibration.callId == callId &&
                            SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL) == SenderFirmware.EDGE_40_NEO_AUDIO
                        awaitAudioRoute(when {
                            edgeTest -> AUDIO_ROUTE_TIMEOUT_MS
                            media == CallMedia.WIFI && !offeredPreparedWifi &&
                                (bluetoothDroppedCall == callId || peer?.id in wifiProvenReceivers) -> WIFI_SWITCH_TIMEOUT_MS
                            else -> AUDIO_RECEIVER_TIMEOUT_MS
                        })
                    } else stopAudio(restart = true)
                } finally {
                    key.fill(0)
                }
            }
        }

        override fun onNumberSpoken(attempt: Int, readiness: Int, probe: GuidedNumber, value: Int?, available: Boolean) {
            handler.post {
                val id = audioCall ?: return@post
                val receiver = calibration.waitingFor ?: return@post
                if (audioAttempt != attempt || audioReadiness != readiness || !audioCommitted || stoppingAudio ||
                    !owner.owns(id, receiver) || !calibrationCallActive(id) || recoveringCall != null ||
                    callAudio?.numberTest(attempt, readiness) !== probe ||
                    !controlAllowed(permission.ANSWER_PHONE_CALLS)) return@post
                handleNumberAnswer(id, probe, calibration.spokenNumber(id, probe, value, available, SystemClock.elapsedRealtime()))
            }
        }

        override fun onRouteActive(attempt: Int, readiness: Int, mode: Int) {
            handler.post {
                if (mailbox.owns(attempt)) {
                    if (readiness == attempt) mailbox.activated(attempt)
                    return@post
                }
                val id = audioCall ?: return@post
                if (attempt != audioAttempt || readiness != audioReadiness || readiness <= 0 ||
                    !audioPublished || recoveringCall != null || relayedCall != id || !receiverHasAudio(id)) return@post
                if (!audioMediaStillAvailable(id)) return@post
                val route = when (mode) {
                    AudioBridge.MODE_IN_CALL -> "normal"
                    AudioBridge.MODE_REDIRECT -> "redirect"
                    else -> return@post
                }
                if (audioRouteV2 && transport?.sendToAudio(PhoneData.packet("audio_active", id)
                        .put("audio_session", attempt).put("ready_id", readiness).put("mode", route)) != true) {
                    stopAudio(restart = true)
                    return@post
                }
                audioCommitted = true
                if (!calibration.running && relayedCall == id && call?.id == id && call?.state == "active") {
                    RelayState.setRecordingAvailable(id)
                }
                // A sender records a single selected ICE route per active non-calibration call.
                if (id != sampledInternetCall && calibration.callId != id && transport?.internetAudio() == true) {
                    handler.postDelayed({
                        if (audioCall == id && audioCommitted && id != sampledInternetCall &&
                            calibration.callId != id && transport?.internetAudio() == true &&
                            call?.state == "active") {
                            sampledInternetCall = id
                            transport?.sampleCallPath(java.util.UUID.randomUUID().toString().replace("-", ""))
                        }
                    }, 1500L)
                }
                if (supportsHandsetAudioIsolation()) silentRecoveryCall = id
                clearAudioPathEvidence()
                val recoveredGatt = cocRecovery?.takeIf { it.call == id }
                if (recoveredGatt != null) cocRecovery = null
                val stableAt = SystemClock.elapsedRealtime() + AUDIO_RETRY_RESET_MS
                audioRetryBudget.routeActive(id, stableAt)
                activeAudioRoute = route
                recordCalibration("active")
                val plan = routePlan
                learningRoute = if (plan?.canRemember == true && plan.normal == (mode == AudioBridge.MODE_IN_CALL))
                    RouteStability(AUDIO_ROUTE_STABLE_MS) else null
                automaticUplinkConfirmed = false
                liveHealth = if (audioRouteV2 && !(calibration.running && calibration.callId == id) && completingCalibration != id)
                    LiveCallHealth(attempt, readiness, SystemClock.elapsedRealtime()) else null
                clearAudioDeadline()
                if (recoveredGatt != null && pinnedMedia == (id to CallMedia.GATT)) verifyGattLater(recoveredGatt)
                reportAudioSetup("Call audio active in $route mode")
                ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ACTIVE, "mode=$route, attempt=$attempt")
                if (completingCalibration == id) {
                    completingCalibration = null
                    sendCalibrationDone(id)
                }
                if (calibration.running && calibration.callId == id) {
                    calibration.active(id, SystemClock.elapsedRealtime(), callAudio?.numberTest(attempt, readiness),
                        attempt, readiness)
                    calibration.number?.let { probe ->
                        callAudio?.startNumberPlayback(attempt, readiness, probe)
                        Log.i("EzcallRelay", "Number test active attempt=$attempt ready=$readiness")
                    }
                    if (calibration.digital) {
                        val step = calibration.progress()
                        Log.i("EzcallRelay", "Digital start attempt=$attempt ready=$readiness " +
                            "step=${step?.number}/${step?.total} route=${calibration.route?.encode()}")
                    }
                    RelayState.set(RelayState.current)
                    // A live conversation stays on the active method until the user chooses the next one.
                    if (calibration.liveConversation) return@post
                    val timeout = when {
                        calibration.guidedNumber -> GuidedNumber.TIMEOUT_MS
                        calibration.digital -> DigitalCalibration.TIMEOUT_MS
                        calibration.acoustic -> AcousticCalibration.TIMEOUT_MS
                        else -> CallAudioCalibration.ATTEMPT_MS
                    }
                    if (!calibration.tonesOnly && !calibration.guidedNumber) handler.postDelayed({
                        if (audioCall == id && audioAttempt == attempt && audioReadiness == readiness && audioCommitted) {
                            calibration.speak(id)
                            if (calibration.running && calibration.callId == id) transport?.sendToAudio(
                                PhoneData.packet("audio_calibration_speak", id)
                                    .put("audio_session", attempt).put("ready_id", readiness))
                            RelayState.set(RelayState.current)
                        }
                    }, CallAudioCalibration.SPEAK_AT_MS)
                    handler.postDelayed({
                        if (audioCall == id && audioAttempt == attempt && audioReadiness == readiness &&
                            calibration.running && calibration.callId == id && calibration.number?.microphone == null)
                            stopAudio(reason = "Audio calibration timed out.")
                    }, timeout)
                }
            }
        }

        override fun onAudioStopped(attempt: Int, reason: String?, routeFailed: Boolean, uplinkReception: String?) {
            handler.post {
                if (mailbox.owns(attempt)) {
                    mailbox.stop()
                    return@post
                }
                val callId = audioCall?.takeIf { attempt == audioAttempt } ?: return@post
                uplinkReception?.let { RelayState.lastUplinkReception = it }
                val restart = restartAudioAfterStop
                val failed = reason != null && !stoppingAudio
                endCalibrationReport(when {
                    reason == "Microphone test ended." -> "timeout"
                    reason != null -> "failed"
                    else -> "ended"
                })
                val route = activeAudioRoute ?: if (routePlan?.normal == false) "redirect" else "normal"
                if (reason != null) ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_FAILED,
                    "$reason, attempt=$attempt, routeFailed=$routeFailed, route=$route")
                else ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ENDED, "route=$route, attempt=$attempt")
                stoppingAudio = false
                restartAudioAfterStop = null
                releaseCallSetupWakeLock()
                clearAudioDeadline()
                directLanAudio.invalidate()
                audioCall = null
                audioReadiness = 0
                audioCommitted = false
                audioPublished = false
                RelayState.setRecordingAvailable(null)
                closeLanAudio()
                transport?.setAudioActive(false)
                if (calibration.running && calibration.callId == callId) {
                    val audioUnavailable = reason == AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE
                    // A calibration started immediately on answer can precede the modem publishing TX too.
                    if (audioUnavailable && failed && recoveringCall == null && calibrationCallActive(callId) &&
                        calibration.waitingFor == owner.claim?.receiver && audioRetryBudget.retryLateTx(callId)) {
                        sendAudioState(callId, retrying = true)
                        startAudio(callId)
                        return@post
                    }
                    // A fixed volume or a pre-existing mute can prevent LOW. Only continue
                    // to another method when the helper will recheck handset isolation.
                    val retryIsolated = calibration.minimumNext || (calibration.route?.method == HandsetMethod.LOW &&
                        (supportsHandsetAudioIsolation() || SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
                            .supportsAndroid13Tx(Build.VERSION.SDK_INT)))
                    if (calibrationCallActive(callId) && calibration.waitingFor == owner.claim?.receiver &&
                        (calibration.comparing || retryIsolated || reason != AudioBridge.HANDSET_ISOLATION_FAILED) &&
                        recoveringCall == null && !audioUnavailable) {
                        calibration.advance()
                        if (calibration.running) {
                            pinnedMedia = null
                            routePlan = null
                            if (!calibration.tonesOnly || calibration.route != null) sendAudioState(callId, retrying = true)
                            startAudio(callId)
                        } else if (calibration.digital) {
                            stopReceiverAudio(callId, getString(R.string.s_digital_failed))
                            finishDigitalCall(callId, calibration.waitingFor)
                        } else stopReceiverAudio(callId, if (calibration.acoustic) getString(R.string.s_acoustic_failed)
                            else HANDSET_AUDIO_MESSAGE)
                    } else {
                        val receiver = calibration.waitingFor
                        if (recoveringCall == null && audioUnavailable) finishDigitalCall(callId, receiver)
                        calibration.fail(callId, audioUnavailable)
                        if (recoveringCall == null) stopReceiverAudio(callId, reason ?: HANDSET_AUDIO_MESSAGE)
                    }
                    if (!calibration.running) refreshTestOffer()
                    RelayState.set(RelayState.current)
                    return@post
                }
                // DIALING can precede a usable cellular route. Give early media one independent retry.
                if (usingNativeCalls && (failed || restart != null) && recoveringCall == null &&
                    owner.claim?.call == callId && nativeCalls.carriesRingback(callId)) {
                    pinnedMedia = null
                    if (ringbackRetriedCall != callId) {
                        ringbackRetriedCall = callId
                        sendAudioState(callId, retrying = true)
                        scheduleAudioRetry(callId, 500)
                    } else {
                        ringbackFailedCall = callId
                        sendAudioState(callId)
                        refreshNativeCalls()
                    }
                    return@post
                }
                // Some HALs publish TX well after MODE_IN_CALL. Retry the same mode once after answer.
                if (failed && reason == AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE && canRetryAudio(callId) &&
                    audioRetryBudget.retryLateTx(callId)) {
                    Log.i("EzcallRelay", "Waiting for late telephony TX before retrying call audio")
                    sendAudioState(callId, retrying = true)
                    scheduleAudioRetry(callId, 1_000)
                    return@post
                }
                if (reason == AudioBridge.HANDSET_ISOLATION_FAILED ||
                    (failed && reason == AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE)) {
                    cocRecovery = null
                    manualMediaRetry = null
                    pinnedMedia = null
                    clearAudioRetry()
                    // Some phones can't open call audio before the answer; the call keeps its audio for then.
                    if (usingNativeCalls && ringbackFailedCall != callId && nativeCalls.stateOf(callId) == "dialing") {
                        ringbackFailedCall = callId
                        Log.i("EzcallRelay", "Ringback audio unavailable; call audio opens on answer")
                        refreshNativeCalls()
                        return@post
                    }
                    stopReceiverAudio(callId, reason)
                    return@post
                }
                if (manualMediaRetry == callId) {
                    manualMediaRetry = null
                    pinnedMedia = null
                    sendAudioState(callId, retrying = true)
                    startAudio(callId)
                    return@post
                }
                cocRecovery?.takeIf { it.call == callId }?.let { recovery ->
                    val channel = transport
                    val eligible = canRetryAudio(callId) && CoCGattRecovery.allowed(
                        UplinkHealth.mediaPreference(this@RelayService, recovery.peer.id),
                        mediaPayloadLimit(channel, CallMedia.GATT), sessionAware = audioRouteV2)
                    when (recovery.afterStop(channel?.audioLink(), owner.owns(callId, recovery.peer.id),
                        attempt, SystemClock.elapsedRealtime(), eligible)) {
                        CoCGattRecovery.AfterStop.TRY_GATT -> {
                            sendAudioState(callId, retrying = true)
                            startAudio(callId)
                            return@post
                        }
                        CoCGattRecovery.AfterStop.HANDSET -> {
                            cocRecovery = null
                            if (recoveringCall == null) {
                                audioRetryBudget.stop(callId)
                                sendAudioState(callId, reason ?: HANDSET_AUDIO_MESSAGE)
                            }
                            return@post
                        }
                        CoCGattRecovery.AfterStop.CALL_LINK -> {
                            // The new authenticated link owns call recovery.
                            cocRecovery = null
                        }
                    }
                }
                if ((restart != null || failed) && canRetryAudio(callId)) {
                    val plan = routePlan?.takeIf { failed && routeFailed && it.callId == callId }
                    val receiver = owner.claim?.takeIf { plan != null && it.call == callId }?.receiver
                    val primary = receiver?.let { UplinkHealth.calibration(this@RelayService, it) }
                        ?.takeIf { pinnedMedia == (callId to it.media) }
                    val backup = if (receiver != null && primary != null)
                        UplinkHealth.backup(this@RelayService, receiver, primary) else null
                    val alternate = plan?.afterFailure(activeSimPath, primary, backup)
                    if (plan?.canRemember == true) {
                        owner.claim?.takeIf { it.call == callId }?.let {
                            UplinkHealth.recordFailedAutomaticRoute(this@RelayService, it.receiver, plan.normal, alternate != null)
                        }
                    }
                    if (!audioRetryBudget.reserve(callId)) {
                        stopReceiverAudio(callId)
                        return@post
                    }
                    if (alternate != null) {
                        routePlan = alternate
                        Log.i("EzcallRelay", if (alternate.usingBackup)
                            "Retrying the isolated backup verified during calibration"
                        else if (plan.normal == alternate.normal)
                            "Retrying the system audio API after a telephony port failure"
                        else "Trying the other SIM audio route after an Android route failure")
                        ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ROUTE_SWITCH,
                            "to=${if (alternate.normal) "normal" else "redirect"}")
                    }
                    sendAudioState(callId, retrying = true)
                    scheduleAudioRetry(callId, if (alternate != null) AUDIO_ALTERNATE_ROUTE_RETRY_MS else restart ?: AUDIO_RETRY_MS)
                    return@post
                }
                sendAudioState(callId, reason)
                if (usingNativeCalls && !stopped && recoveringCall == null &&
                    (nativeAudioDesired != callId ||
                        owner.claim?.let { !nativeCalls.receiverOwns(callId, it.receiver) } == true)) {
                    refreshNativeCalls()
                }
                if (!stopped) startVisible(RelayState.current.connected)
            }
        }

        override fun lanPcmReady() = lanAudio?.ready() == true

        override fun onAudioPacket(attempt: Int, readiness: Int, packet: ByteArray, lanPcm: Boolean) {
            val readyAt = SystemClock.elapsedRealtime()
            val expires = readyAt + if (lanPcm) LanPcm.QUEUE_MS else AudioBridge.LIVE_QUEUE_MS
            val sequence = downlinkOrder.nextSubmission()
            val direct = directLanAudio.snapshot()
            if (direct != null) {
                val audio = direct.value
                val matches = audio.attempt == attempt && audio.readiness == readiness &&
                    (!audio.lanPcmNegotiated || lanPcm) && !audio.needsMain
                if (matches) {
                    when (downlinkOrder.trySend(sequence) {
                        directLanAudio.sendIfCurrent(direct) { it.path.send(packet, expires) }
                    }) {
                        OrderedPacketGate.Result.SENT -> {
                            audioRetryBudget.downlink(audio.callId, readyAt)
                            return
                        }
                        OrderedPacketGate.Result.STALE -> return
                        OrderedPacketGate.Result.FAILED -> Unit
                    }
                }
            }
            val accepted = downlinkHandlerFallback.submit {
                deliverDownlinkAudio(sequence, attempt, readiness, packet, readyAt, expires, lanPcm)
            }
            if (!accepted) {
                val total = downlinkHandlersDropped.incrementAndGet()
                if (total == 1L || total % 100L == 0L) {
                    Log.w("EzcallRelay", "Downlink audio handler rejected=$total")
                }
            }
        }

        private fun deliverDownlinkAudio(sequence: Long, attempt: Int, readiness: Int, packet: ByteArray,
                                         readyAt: Long, expires: Long, lanPcm: Boolean) {
            val id = audioCall
            if (id == null) {
                directLanAudio.invalidate()
                return
            }
            if (audioCommitted && audioPublished && attempt == audioAttempt && readiness == audioReadiness &&
                id != handsetAudioCall) {
                var queued = false
                val result = downlinkOrder.trySend(sequence) {
                    queued = if (pinnedMedia?.second == CallMedia.WIFI) {
                        if (lanPcmNegotiated && !lanPcm) false else lanAudio?.send(packet, expires) == true
                    } else sendBluetoothAudio(packet, expires)
                    queued
                }
                if (result == OrderedPacketGate.Result.STALE) return
                if (calibration.callId == id) calibration.packet(queued)
                val learning = learningRoute
                val stable = learning?.observe(readyAt, queued, transport?.gattLosses() ?: 0) == true
                if (!queued) {
                    updateDirectLanAudio()
                    return
                }
                val downlinkSubmitted = audioPathEvidence.any { it.direction == "downlink_sent" }
                if (downlinkSubmitted) audioRetryBudget.downlink(id, readyAt)
                if (stable && liveHealth?.recentPlayback(readyAt) == true && UplinkHealth.canLearnRoute(downlinkSubmitted,
                        learning.authenticatedUplink, automaticUplinkConfirmed)) {
                    learningRoute = null
                    routePlan?.let { plan ->
                        owner.claim?.takeIf { it.call == id }?.let {
                            UplinkHealth.rememberAutomaticRoute(this@RelayService, it.receiver, plan.normal)
                        }
                        Log.i("EzcallRelay", "Remembered ${if (plan.normal) "Normal" else "Redirect"} for the next SIM call")
                    }
                }
                updateDirectLanAudio()
            } else {
                directLanAudio.invalidate()
            }
        }

        override fun onUplinkCheck(attempt: Int, readiness: Int, result: Int, mode: Int, paths: DirectCallPaths) {
            handler.post {
                if (mailbox.owns(attempt)) {
                    if (attempt == readiness) mailbox.checked(attempt, result)
                    return@post
                }
                val id = audioCall ?: return@post
                if (stopped || stoppingAudio || attempt != audioAttempt || readiness != audioReadiness ||
                    !audioCommitted || !receiverHasAudio(id) || recoveringCall != null) return@post
                val testing = calibration.running && calibration.callId == id
                if (!testing && !canRetryAudio(id)) return@post
                if (result == AudioBridge.CHECK_DIGITAL_LOCAL || result == AudioBridge.CHECK_DIGITAL_REMOTE) {
                    if (testing && calibration.digital && calibration.route?.normal == (mode == AudioBridge.MODE_IN_CALL)) {
                        Log.i("EzcallRelay", "Digital check attempt=$attempt result=$result playback=${calibration.downlinkPlayed} direct=$paths")
                        if (calibration.digitalCheck(id, result, paths)) confirmCalibration(id)
                    }
                    return@post
                }
                if (result == AudioBridge.CHECK_ACOUSTIC) {
                    if (testing && calibration.route?.normal == (mode == AudioBridge.MODE_IN_CALL) &&
                        calibration.loopsMatched(id, paths)) {
                        Log.i("EzcallRelay", "Acoustic loops verified attempt=$attempt direct=$paths")
                        confirmCalibration(id)
                    }
                    return@post
                }
                if (testing && (calibration.tonesOnly || calibration.guidedNumber || calibration.liveConversation)) return@post
                val trial = testing && (calibration.micTrial || calibration.comparing)
                val saved = if (trial) UplinkHealth.result(result) else UplinkHealth.save(this@RelayService, result, mode)
                if (testing && saved == UplinkHealth.Result.REACHED) {
                    if (calibration.route?.normal == (mode == AudioBridge.MODE_IN_CALL)) {
                        val reachedBefore = calibration.uplinkReached
                        if (calibration.reached(id, SystemClock.elapsedRealtime(), paths)) confirmCalibration(id)
                        else if (!reachedBefore && calibration.uplinkReached) recordCalibration("active")
                    }
                }
                if (!trial && saved == UplinkHealth.Result.REACHED &&
                    activeAudioRoute == if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal") {
                    automaticUplinkConfirmed = true
                }
                Log.i("EzcallRelay", "Uplink check: $saved")
                ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.UPLINK_CHECK,
                    "result=$saved, mode=${if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal"}, attempt=$attempt, direct=$paths")
                RelayState.setAudio(RelayState.audio)
            }
        }
    }

    private val networkRecovery by lazy {
        NetworkRecovery(applicationContext, handler) {
            if (!stopped) {
                Log.i("EzcallInternet", "Default network restored")
                if (pairings.vpnReceiver != null) publishSenderStatus()
                transport?.internetRestored()
            }
        }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> publishSenderStatus()
                Intent.ACTION_SCREEN_OFF -> {
                    callAudioBubble.hide()
                    scheduleStatusPoll()
                }
                Intent.ACTION_SCREEN_ON -> scheduleStatusPoll()
                Intent.ACTION_USER_PRESENT -> updateCallAudioBubble(RelayState.current.connected)
                BluetoothAdapter.ACTION_STATE_CHANGED -> openTransport()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        ?: return
                    val linkType = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                    transport?.onAclDisconnected(device, linkType)
                }
                TelephonyManager.ACTION_PHONE_STATE_CHANGED, ACTION_SUBSCRIPTION_PHONE_STATE -> handleCall(intent)
            }
        }
    }
    private var smsReceivedRegistered = false
    private val smsReceived = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) handleSms(intent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopped) return START_NOT_STICKY
        if (loadingKeys) {
            if (intent?.action == ACTION_ADD_RECEIVER) pairingRequested = true
            return START_STICKY
        }
        if (started) {
            if (intent?.action == ACTION_ADD_RECEIVER) beginPairing()
            return START_STICKY
        }
        try {
            require(hasBluetoothPermissions(this))
            startVisible()
            val records = pairings.records()
            val manual = intent?.action in setOf(ACTION_START, ACTION_ADD_RECEIVER)
            if (!manual && records.isEmpty()) {
                stopWith(null)
                return START_NOT_STICKY
            }
            pairingRequested = records.isEmpty() || intent?.action == ACTION_ADD_RECEIVER
            loadingKeys = true
            worker.execute {
                val loaded = pairings.credentials(records).map { (record, key) ->
                    ReceiverCredential(record.id, key, record.legacy)
                }
                keyResults.post {
                    loadingKeys = false
                    if (stopped) loaded.forEach { it.key.fill(0) }
                    else startWithCredentials(loaded)
                }
            }
        } catch (error: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && error is android.app.ForegroundServiceStartNotAllowedException) {
                // Android restarted the relay from the background, where it may not start a foreground service.
                postResumeNotice()
                stopWith(null)
            } else stopWith("Could not start relay. Check Bluetooth and Nearby devices permissions.")
        }
        return if (stopped) START_NOT_STICKY else START_STICKY
    }

    private fun startWithCredentials(loaded: List<ReceiverCredential>) {
        credentials = loaded
        try {
            started = true
            ConnectionJournal.relayStarted(this)
            listen()
            localHotspot = SenderLocalHotspot(applicationContext, handler, object : SenderLocalHotspotCallbacks {
                override fun onOffer(offer: HotspotOffer) {
                    publishLocalHotspotOffer(offer)
                }

                override fun onStatusChanged() {
                    publishLocalHotspotStatus()
                }
            })
            updateLocalHotspot()
            networkRecovery.start()
            rikka.shizuku.Shizuku.addBinderReceivedListener(resumeShizuku)
            if (Build.VERSION.SDK_INT >= 30) runCatching {
                contentResolver.registerContentObserver(LocalAdb.wirelessSetting, false, wirelessObserver)
            }
            SenderInCallService.listeners.add(nativeCallListener)
            refreshNativeCalls()
            callAudio = CallAudio(applicationContext, audioEvents).also {
                if (CallAudio.Setup.enabled(this)) it.connect(launch = true)
                else if (SenderNetworkControl.allowed(this) || SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS)) {
                    networkWorker.execute {
                        if (CallAudio.Setup.method(this) != null) {
                            runCatching { CallAudio.Setup.launch(this).socket.close() }
                        }
                    }
                }
            }
            instance = this
            RelayState.cancelPairing = { finishPairing() }
            RelayState.addReceiver = ::beginPairing
            RelayState.pauseReceiver = ::pauseReceiver
            RelayState.forget = ::forgetPhone
            RelayState.refreshAudio = {
                if (CallAudio.Setup.enabled(this)) callAudio?.connect(launch = false)
                refreshNetwork()
                updateLocalHotspot()
            }
            RelayState.refreshSharing = ::refreshSharing
            RelayState.useHandsetAudio = { useHandsetAudio(it) }
            snapshotSharing = readableData()
            snapshotLiveSms = liveSmsAllowed()
            snapshotCallHistory = readableCallHistory()
            if (pairingRequested) beginPairing()
            openTransport()
            restoreLegacyRing()
            getSystemService(NotificationManager::class.java).cancel(RESUME_NOTICE_ID)
        } catch (error: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && error is android.app.ForegroundServiceStartNotAllowedException) {
                // Android restarted the relay from the background, where it may not start a foreground service.
                postResumeNotice()
                stopWith(null)
            } else stopWith("Could not start relay. Check Bluetooth and Nearby devices permissions.")
        }
    }

    // A verified helper can stay live after debugging is switched off. Reconnect only
    // when the user turns it back on and there is no active call or interactive setup.
    private val recoverWireless = Runnable {
        if (stopped || !started || call != null || audioCall != null || SenderTasks.audioSetup.running ||
            callAudio?.status != CallAudio.Status.NONE || !CallAudio.Setup.enabled(this) ||
            CallAudio.Setup.method(this) != CallAudio.Setup.Method.WIRELESS ||
            LocalAdb.wirelessEnabled(this) != true || !WirelessPairing.isPaired(this)) return@Runnable
        callAudio?.connect(launch = true)
    }
    private val wirelessObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(recoverWireless)
            if (!stopped && LocalAdb.wirelessEnabled(this@RelayService) == true)
                handler.postDelayed(recoverWireless, 1_000L)
        }
    }

    private val shizukuRecovery = ShizukuRecovery()
    private val recoverShizuku = Runnable {
        if (stopped || !started || audioCall != null || SenderTasks.audioSetup.running ||
            callAudio?.status != CallAudio.Status.NONE || !CallAudio.Setup.enabled(this) ||
            CallAudio.Setup.method(this) != CallAudio.Setup.Method.SHIZUKU) return@Runnable
        // Never request permission or change the chosen setup method in the background.
        if (ShizukuAudioLauncher.authorized()) callAudio?.connect(launch = true)
    }
    private val resumeShizuku = rikka.shizuku.Shizuku.OnBinderReceivedListener {
        handler.removeCallbacks(recoverShizuku)
        handler.post(recoverShizuku)
    }

    private fun scheduleShizukuRecovery(issue: AudioSetupDiagnostics.ShizukuIssue?) {
        // An active call owns its own bounded media recovery and handset fallback.
        if (audioCall != null || call != null || SenderTasks.audioSetup.running ||
            !CallAudio.Setup.enabled(this) || CallAudio.Setup.method(this) != CallAudio.Setup.Method.SHIZUKU) return
        val delay = shizukuRecovery.nextDelay(SystemClock.elapsedRealtime(), issue) ?: return
        handler.removeCallbacks(recoverShizuku)
        handler.postDelayed(recoverShizuku, delay)
    }

    private fun openTransport() {
        if (!started || stopped) return
        if (!hasBluetoothPermissions(this)) {
            stopWith("Nearby devices permission is needed to resume the relay.")
            return
        }
        handler.removeCallbacks(retryTransport)
        try {
            val peripheral = transport ?: Peripheral(this, handler, ::selectCredential, linkTiming = linkTiming,
                onReady = ::authenticated,
                onAudioAvailabilityChanged = {
                    sendCapabilities(it.id)
                    checkIdleAudio(it)
                    RelayState.listener?.invoke(RelayState.current)
                    val retry = audioRetry
                    val action = retry?.whenMediaReady(owner.owns(retry.callId, it.id))
                    if (action != null) {
                        clearAudioRetry()
                        action.run()
                    } else if (usingNativeCalls) refreshNativeCalls(force = true, recipient = it.id)
                },
                onCoCLost = ::coCLost,
                onRequest = ::handleRequest,
                onAudio = ::receiveAudio,
                onDisconnect = ::disconnected,
                onAdvertising = {
                    advertised = true
                    retryDelay = INITIAL_RETRY_MS
                    publishLinks()
                },
                onError = ::recoverTransport,
                onUnsupported = ::bluetoothUnavailable,
                onAudioSent = { media ->
                    noteAudioPath(if (media == CallMedia.COC) AudioPathEvidence.COC_DOWNLINK
                        else AudioPathEvidence.BLE_DOWNLINK)
                },
                onAudioDelivery = { RelayState.lastAudioDelivery = it }
            )
            transport = peripheral
            peripheral.selectAudioReceiver(owner.claim?.receiver)
            peripheral.setPairingVisible(enrollment != null)
            val adapter = getSystemService(BluetoothManager::class.java).adapter
            bluetoothOff = adapter?.isEnabled == false
            if (adapter == null) {
                peripheral.internetCredentials(credentials, urgent = true)
                return bluetoothUnavailable()
            }
            if (bluetoothOff) {
                advertiserRetries = 0
                if (peripheral.bluetoothRunning) {
                    ConnectionJournal.record(this, ConnectionJournal.Code.BLUETOOTH_OFF)
                    peripheral.stopBluetooth()
                }
                advertised = false
                retryDelay = INITIAL_RETRY_MS
                peripheral.internetCredentials(credentials, urgent = true)
                publishLinks(if (peripheral.links().isEmpty() && needsBluetoothForLink(enrollment != null, credentials))
                    "Waiting for Bluetooth to turn on." else null)
                startVisible(RelayState.current.connected)
                return
            }
            if (peripheral.bluetoothRunning) return
            peripheral.internetCredentials(credentials)
            if (adapter.bluetoothLeAdvertiser == null) {
                if (advertiserRetries++ < 3) recoverTransport("Retrying Bluetooth discovery.")
                else bluetoothUnavailable()
                return
            }
            advertiserRetries = 0
            publishLinks(if (peripheral.links().isEmpty()) "Starting Bluetooth" else null)
            peripheral.start(this)
        } catch (_: RuntimeException) {
            recoverTransport("Retrying Bluetooth discovery.")
        }
    }

    private fun bluetoothUnavailable() {
        if (credentials.none { !it.legacy }) return stopWith("Bluetooth LE advertising is unavailable.")
        advertised = false
        transport?.stopBluetooth()
        publishLinks("Bluetooth LE advertising is unavailable.")
        startVisible(RelayState.current.connected)
    }

    private fun recoverTransport(message: String) {
        ConnectionJournal.record(this, ConnectionJournal.Code.BLE_SERVER_RESTART, message)
        advertised = false
        transport?.stopBluetooth()
        if (stopped) return
        publishLinks(message)
        startVisible(RelayState.current.connected)
        handler.removeCallbacks(retryTransport)
        handler.postDelayed(retryTransport, retryDelay)
        retryDelay = nextRetryDelay(retryDelay)
    }

    // The local user's grant belongs to a pairing. Network and listener lifetimes
    // are shorter, and a receiver stopping a session never changes that grant.
    private var vpnPeer: ReceiverLink? = null
    private var vpnNetwork: android.net.Network? = null
    private var vpnShare: VpnShare? = null
    private var vpnGateway: VpnGateway? = null
    @Volatile private var vpnAttempt: Any? = null
    private val vpnManager by lazy { getSystemService(android.net.ConnectivityManager::class.java) }
    private var vpnDeadline = 0L
    private val vpnWatch = object : Runnable {
        override fun run() {
            val link = vpnPeer ?: return
            val address = vpnGateway?.local ?: vpnShare?.local
            val network = vpnNetwork
            val valid = runCatching {
                link in liveLinks && pairings.vpnReceiver == link.id && network != null &&
                    network == readyVpn() && SystemClock.elapsedRealtime() < vpnDeadline &&
                    (address == null || java.net.NetworkInterface.getByInetAddress(address) != null) &&
                    vpnGateway?.active(vpnManager.getLinkProperties(network)) != false
            }.getOrDefault(false)
            if (!valid) stopVpnSharing() else {
                updateVpnStatus()
                handler.postDelayed(this, 2000)
            }
        }
    }

    private fun updateVpnStatus() {
        RelayState.vpnStatus = when {
            stopped || pairings.vpnReceiver == null -> R.string.ez_health_inactive
            vpnGateway?.connected() == true -> R.string.ez_health_connected
            vpnShare != null -> R.string.ez_health_proxy
            vpnPeer != null -> R.string.ez_health_starting
            readyVpn() == null -> R.string.ez_health_vpn_wait
            else -> R.string.ez_health_ready
        }
    }

    private fun readyVpn(): android.net.Network? {
        val network = vpnManager.activeNetwork ?: return null
        return network.takeIf {
            vpnManager.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true &&
                vpnManager.getLinkProperties(it)?.supportsVpnSharing() == true
        }
    }

    private fun stopVpnSharing() {
        if (vpnPeer == null) return
        vpnAttempt = null
        vpnPeer = null
        vpnNetwork = null
        handler.removeCallbacks(vpnWatch)
        vpnGateway?.close()
        vpnGateway = null
        vpnShare?.close()
        vpnShare = null
        lastSenderStatus = null
        publishSenderStatus()
    }

    private fun serveVpn(link: ReceiverLink, address: String, request: String, tunnel: Boolean) {
        fun unavailable() {
            transport?.sendTo(link.id, PhoneData.packet("vpn_unavailable", request))
        }
        if (stopped || link !in liveLinks || pairings.vpnReceiver != link.id) return unavailable()
        val network = readyVpn() ?: return unavailable()
        val peer = LanAudio.parseAddress(address) ?: return unavailable()
        val host = runCatching { VpnShare.localFor(LanAudio.wifiAddresses(this), peer) }.getOrNull()
            ?: return unavailable()
        stopVpnSharing()
        vpnPeer = link
        vpnNetwork = network
        vpnDeadline = if (tunnel) Long.MAX_VALUE else SystemClock.elapsedRealtime() + 60 * 60_000L
        handler.post(vpnWatch)
        if (tunnel) {
            val properties = vpnManager.getLinkProperties(network) ?: run { stopVpnSharing(); return unavailable() }
            // Loading the native stack must not stall Bluetooth or call controls.
            val attempt = Any()
            vpnAttempt = attempt
            networkWorker.execute {
                if (vpnAttempt !== attempt) return@execute
                val gateway = runCatching { VpnGateway.open(network, properties, host, peer) }.getOrNull()
                keyResults.post {
                    if (vpnAttempt !== attempt || vpnPeer !== link || stopped || pairings.vpnReceiver != link.id) {
                        gateway?.close()
                        return@post
                    }
                    vpnGateway = gateway
                    if (gateway == null || readyVpn() != network || !gateway.active(vpnManager.getLinkProperties(network)) ||
                        transport?.sendTo(link.id, gateway.offer.put("type", "vpn_offer").put("id", request)) != true) {
                        stopVpnSharing()
                        unavailable()
                    }
                }
            }
        } else {
            // Compatibility with receivers that only understand HTTPS CONNECT.
            lateinit var proxy: VpnShare
            proxy = VpnShare(vpnManager, network, host, peer, vpnDeadline) {
                handler.post { if (vpnShare === proxy) stopVpnSharing() }
            }
            vpnShare = proxy
            runCatching { proxy.start() }.onSuccess { publishSenderStatus(link.id) }
                .onFailure { stopVpnSharing(); unavailable() }
        }
    }

    private fun closeTransport() {
        stopVpnSharing()
        val old = transport ?: return
        transport = null
        advertised = false
        old.stop()
        liveLinks.toList().forEach(::disconnected)
        pendingForget.clear()
        resetLink()
    }

    private fun listen() {
        // Registering twice would deliver each broadcast twice on older Android versions.
        unlisten()
        val actions = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(events, actions, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(events, actions)
        registered = true
        // Only the telephony stack holds BROADCAST_SMS, so other apps cannot inject messages for relaying.
        ContextCompat.registerReceiver(this, smsReceived, IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION),
            permission.BROADCAST_SMS, null, ContextCompat.RECEIVER_EXPORTED)
        smsReceivedRegistered = true
        Log.i("EzcallSms", "sender listening sdk=${Build.VERSION.SDK_INT} sharing=${Feature.SMS.optedIn(this)} " +
            "receivePermission=${hasPermission(permission.RECEIVE_SMS)} readPermission=${hasPermission(permission.READ_SMS)} " +
            "defaultSmsApp=${Telephony.Sms.getDefaultSmsPackage(this) == packageName}")
        val callActions = IntentFilter(ACTION_SUBSCRIPTION_PHONE_STATE).apply {
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, events, callActions, permission.MODIFY_PHONE_STATE, null,
            ContextCompat.RECEIVER_EXPORTED)
        val status = IntentFilter(ACTION_SMS_SENT).apply {
            addAction(ACTION_SMS_DELIVERED)
            addDataScheme("xcall-sms")
        }
        ContextCompat.registerReceiver(this, smsSent, status, ContextCompat.RECEIVER_NOT_EXPORTED)
        smsReceiverRegistered = true
        runCatching { smsOutbox.arm() }
    }

    private fun unlisten() {
        if (registered) runCatching { unregisterReceiver(events) }
        registered = false
        if (smsReceivedRegistered) runCatching { unregisterReceiver(smsReceived) }
        smsReceivedRegistered = false
        if (smsReceiverRegistered) runCatching { unregisterReceiver(smsSent) }
        smsReceiverRegistered = false
    }

    private fun restoreLegacyRing() {
        if (usingNativeCalls || call != null || !Feature.CALLS.active(this) ||
            !hasPermission(permission.READ_PHONE_STATE)) return
        val ringing = legacyCallStates().entries.singleOrNull { it.value == TelephonyManager.CALL_STATE_RINGING }
            ?.key ?: return
        sendCall("ringing", "", sim = ringing)
    }

    @Suppress("DEPRECATION")
    private fun legacyCallStates(): Map<Int, Int> {
        val simIDs = SenderSim(this).routes.lines.map { it.id }
        val telephony = getSystemService(TelephonyManager::class.java)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                simIDs.associateWith { telephony.createForSubscriptionId(it).callStateForSubscription }
            } else {
                simIDs.singleOrNull()?.let { mapOf(it to telephony.callState) }.orEmpty()
            }
        }.getOrDefault(emptyMap())
    }

    private fun subscriptionCallState(sim: Int): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim).callStateForSubscription
        }.getOrNull()
    }

    private fun startVisible(connected: Boolean = false) {
        val notifications = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(NOTIFICATION_CHANNEL, ezcallContext().getString(R.string.s_relay_channel), NotificationManager.IMPORTANCE_LOW)
        channel.lockscreenVisibility = Notification.VISIBILITY_SECRET
        notifications.createNotificationChannel(channel)
        val control = callAudioControl(connected)
        updateCallAudioBubble(connected)
        RelayState.handsetAudioCallId = control?.id
        val target = if (control == null) {
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        } else {
            Intent(this, SenderDialerActivity::class.java).setAction(SenderDialerActivity.SHOW_RELAY_CALL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val main = PendingIntent.getActivity(this, 0, target, PendingIntent.FLAG_IMMUTABLE)
        val bluetoothOff = hasBluetoothPermissions(this) && getSystemService(BluetoothManager::class.java).adapter?.isEnabled == false
        val status = when {
            control != null -> R.string.s_relay_open_call_audio
            connected -> R.string.s_relay_notice_connected
            bluetoothOff && !needsBluetoothForLink(enrollment != null, credentials) -> R.string.s_waiting_receiver
            bluetoothOff -> R.string.s_relay_wait_bt
            else -> R.string.s_relay_notice_wait
        }
        val notification = Notification.Builder(this, channel.id).setSmallIcon(R.drawable.ic_ezcall_notification)
            .setContentTitle(ezcallContext().getString(R.string.ez_brand))
            .setContentText(ezcallContext().getString(status))
            .setContentIntent(main).setVisibility(Notification.VISIBILITY_SECRET)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
            .setOnlyAlertOnce(true).setOngoing(true).build()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(17, notification)
            return
        }
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            if (Build.VERSION.SDK_INT >= 34 && Feature.SMS.active(this))
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        startForeground(17, notification, types)
    }

    private fun updateCallAudioBubble(connected: Boolean) {
        val control = callAudioControl(connected, floating = true)
        callAudioBubble.update(control?.id, control?.state == "ringing")
    }

    private fun callAudioControl(connected: Boolean, floating: Boolean = false) = call?.takeIf {
        !stopped && handsetAudioCall != it.id && Feature.CONTROL.active(this) && supportsPstnCallAudio() && CallAudio.Setup.enabled(this) &&
            (it.id == silentRecoveryCall && it.state == "active" || (connected || floating && it.state == "active") &&
                it.canShowHandsetAudio(relayedCall?.takeIf { id -> owner.claim?.call == id },
                    legacyRinging = !usingNativeCalls || floating))
    }

    @Suppress("DEPRECATION")
    private fun useHandsetAudio(id: String, answerRinging: Boolean = false): Boolean {
        if (mailbox.active) return false
        val current = callAudioControl(RelayState.current.connected, floating = answerRinging)
            ?.takeIf { it.id == id } ?: return false
        if (answerRinging && current.state == "ringing") {
            if (!controlAllowed(permission.ANSWER_PHONE_CALLS)) return false
            if (usingNativeCalls) {
                if (!nativeCalls.answerOnHandset(id)) return false
                handsetAudioCall = id
                refreshNativeCalls()
                return true
            }
            if (answeringCall != id && (!current.matchesLegacyForeground(id, legacyCallStates()) ||
                    SenderInCallService.emergency(this, current.address) || runCatching {
                        getSystemService(TelecomManager::class.java).acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY)
                    }.isFailure)) return false
        }
        if (usingNativeCalls) {
            val released = owner.claim?.receiver?.let { nativeCalls.release(id, it) } == true
            if (!released && silentRecoveryCall != id) return false
            restoreHandsetAudio(id)
            refreshNativeCalls()
            return true
        }
        restoreHandsetAudio(id)
        handsetAudioCall = id
        if (answeringCall == id) answeringCall = null
        relayedCall = null
        if (recoveringCall?.id == id) recoveringCall = null
        publishCall(current.copy(state = "ended"))
        startVisible(RelayState.current.connected)
        return true
    }

    private fun restoreHandsetAudio(id: String) {
        if (silentRecoveryCall == id) silentRecoveryCall = null
        if (recoveringCall?.id == id) recoveringCall = null
        if (cocRecovery?.call == id) cocRecovery = null
        if (completingCalibration == id) completingCalibration = null
        if (calibration.running && calibration.callId == id) {
            endCalibrationReport()
            calibration.cancel()
            refreshTestOffer()
            RelayState.set(RelayState.current)
        }
        if (audioRetry?.callId == id) clearAudioRetry()
        if (routePlan?.callId == id) routePlan = null
        if (pinnedMedia?.first == id) pinnedMedia = null
        if (audioCall == id) stopAudio(restoreHandset = true)
        else if (audioCall == null) callAudio?.end(restoreHandset = true)
    }

    private fun replaceCredential(id: String, replacement: ReceiverCredential? = null) {
        credentials.firstOrNull { it.id == id }?.key?.fill(0)
        credentials = credentials.filterNot { it.id == id } + listOfNotNull(replacement)
        transport?.internetCredentials(credentials)
    }

    private fun unlockReceiver(id: String) {
        val record = pairings.records().firstOrNull { it.id == id && !it.paused } ?: return
        liveWorker.execute {
            val key = pairings.credentials(listOf(record)).singleOrNull()?.second ?: return@execute
            keyResults.post {
                // A concurrent pause, forget or rotation must win over the background key read.
                if (stopped || credentials.any { it.id == id } || record !in pairings.records()) key.fill(0)
                else replaceCredential(id, ReceiverCredential(id, key, record.legacy))
            }
        }
    }

    private fun beginPairing() {
        if (stopped || enrollment != null || pairings.records().size >= PairedReceivers.LIMIT) return
        val ticket = ReceiverCredential(UUID.randomUUID().toString(), PairKey.random(), legacy = false)
        enrollment = ticket
        pairingExpiresAt = SystemClock.elapsedRealtime() + PAIRING_DURATION_MS
        publishLinks()
        handler.postDelayed({
            if (enrollment === ticket) finishPairing("Pairing code expired. Start pairing again.")
        }, PAIRING_DURATION_MS)
    }

    private fun finishPairing(detail: String? = null, stopWhenEmpty: Boolean = true) {
        enrollment?.key?.fill(0)
        enrollment = null
        pairingExpiresAt = 0L
        if (stopWhenEmpty && !PairedReceivers.exists(this)) stopWith(detail) else publishLinks(detail)
    }

    private fun selectCredential(request: ByteArray): ReceiverCredential? {
        val legacyReserved = request.size == 66 && pairings.records().any { it.legacy }
        return selectReceiverCredential(request, credentials, unexpiredEnrollment(), legacyReserved)
    }

    private fun unexpiredEnrollment() = enrollment?.takeIf { SystemClock.elapsedRealtime() < pairingExpiresAt }

    private fun authenticated(credential: ReceiverCredential, link: ReceiverLink, next: ByteArray?, receiverName: String?): Boolean {
        if (stopped) return false
        val ticket = enrollment
        val joining = ticket?.id == credential.id
        val active = if (joining) unexpiredEnrollment() else credentials.firstOrNull { it.id == credential.id }
        if (active == null || !active.key.contentEquals(credential.key)) return false
        val records = pairings.records()
        val record = records.firstOrNull { it.id == credential.id }
        val platform = ReceiverPlatform.fromRole(link.diagnosticRole)
        if (joining && (next == null || records.size >= PairedReceivers.LIMIT)) return false
        if (joining || next != null || receiverName != null && receiverName != record?.name ||
            platform != null && platform != record?.platform) {
            val saved = runCatching {
                pairings.save(record, credential.id, receiverName, credential.legacy,
                    next ?: credential.key.takeIf { joining }, platform)
                if (joining || next != null) {
                    replaceCredential(credential.id, ReceiverCredential(credential.id,
                        (next ?: credential.key).copyOf(), credential.legacy))
                }
            }.isSuccess
            if (!saved) return false
        }
        liveLinks.add(link)
        if (joining) finishPairing(stopWhenEmpty = false)
        handler.post {
            if (transport?.isCurrent(link) != true) return@post
            publishLinks()
            startVisible(connected = true)
            sendEndReceipt(link.id)
            sendCapabilities(link.id)
            checkIdleAudio(link)
            if (link.supportsLanHotspot) clearOutageRetention()
            sendLocalHotspotTo(link)
            updateLocalHotspot()
            val resumingOwnedCall = recoveringCall?.let { owner.owns(it.id, link.id) } == true
            if (!resumingOwnedCall) publishSenderStatus(link.id)
            radioCommand?.takeIf { it.acceptsAcknowledgement(link, it.id) }?.let {
                phoneToolResult(link, it.id, SenderPhoneTools.result("verify_link"))
            }
            // Resume signaling shares GATT indications with status snapshots and cannot jump a frame in progress.
            if (resumingOwnedCall) scheduleStatusPoll() else refreshNetwork()
            if (usingNativeCalls) {
                refreshNativeCalls(force = true, recipient = link.id)
            } else if (Feature.CALLS.active(this)) {
                call?.takeUnless { it.id == handsetAudioCall }?.let {
                    publishCall(it.withCallerSharing(Feature.CALLER.active(this)), link.id)
                    if (it.state == "ringing") prepareCallWifi(it.id, link.id)
                }
            }
        }
        return true
    }

    // A control-only connection can remain at the default ATT MTU. Give normal
    // negotiation time, then allow one idle reconnect per pairing per service run.
    private val checkedAudio = mutableSetOf<ReceiverLink>()
    private val resetAudioLinks = mutableSetOf<String>()

    private fun checkIdleAudio(link: ReceiverLink) {
        if (link.id in resetAudioLinks || !checkedAudio.add(link)) return
        handler.postDelayed({
            checkedAudio.remove(link)
            val channel = transport ?: return@postDelayed
            if (stopped || !channel.isCurrent(link) || !channel.stalledAudioLink(link) ||
                link.id in resetAudioLinks || !supportsPstnCallAudio() || !CallAudio.Setup.enabled(this) ||
                UplinkHealth.mediaPreference(this, link.id) != CallMediaPreference.HYBRID ||
                call != null || audioCall != null || owner.claim != null || recoveringCall != null ||
                doctor != null || calibration.running || calibration.phase == CallAudioCalibration.Phase.WAITING ||
                SenderTasks.audioSetup.running || radioCommand != null || vpnPeer === link ||
                link in pendingForget || link in snapshots || link in wifiPreparations ||
                !controlAllowed(permission.ANSWER_PHONE_CALLS) ||
                runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(true)) return@postDelayed
            if (channel.retryIdleAudioLink(link)) resetAudioLinks.add(link.id)
        }, 12_000)
    }

    private fun publishLocalHotspotStatus() {
        val snapshot = localHotspot?.snapshot() ?: LocalHotspotSnapshot()
        RelayState.setLocalHotspot(snapshot)
    }

    private fun publishLocalHotspotOffer(offer: HotspotOffer) {
        val packet = offer.write(JSONObject().put("type", LocalHotspotProtocol.MESSAGE))
        if (stopped) return
        transport?.links()?.filter { it.supportsLanHotspot }?.forEach { link ->
            transport?.sendTo(link.id, packet)
        }
    }

    private fun sendLocalHotspotTo(link: ReceiverLink) {
        if (!link.supportsLanHotspot) return
        val offer = localHotspot?.currentOffer() ?: return
        val packet = offer.write(JSONObject().put("type", LocalHotspotProtocol.MESSAGE))
        transport?.sendTo(link.id, packet)
    }

    private fun pruneLocalHotspotHolds() {
        val now = SystemClock.elapsedRealtime()
        localHotspotHolds.entries.removeAll { it.value <= now }
    }

    private fun scheduleLocalHotspotHoldExpiry() {
        handler.removeCallbacks(expireLocalHotspotHolds)
        val next = localHotspotHolds.values.minOrNull() ?: return
        handler.postDelayed(expireLocalHotspotHolds, (next - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    }

    private fun holdLocalHotspot(reason: String, durationMs: Long) {
        localHotspotHolds[reason] = SystemClock.elapsedRealtime() + durationMs
        scheduleLocalHotspotHoldExpiry()
        updateLocalHotspot()
    }

    private fun releaseLocalHotspot(reason: String) {
        if (localHotspotHolds.remove(reason) != null) {
            scheduleLocalHotspotHoldExpiry()
            updateLocalHotspot()
        }
    }

    private fun retainLocalHotspotDuringOutage() {
        if (stopped) return
        val status = localHotspot?.snapshot()?.status ?: return
        if (status != LocalHotspotStatus.ACTIVE && status != LocalHotspotStatus.STARTING &&
            status != LocalHotspotStatus.RETRYING) return
        outageRetentionUntil = SystemClock.elapsedRealtime() + OUTAGE_GRACE_MS
        handler.removeCallbacks(expireOutageRetention)
        handler.postDelayed(expireOutageRetention, OUTAGE_GRACE_MS)
    }

    private fun clearOutageRetention() {
        if (outageRetentionUntil == 0L) return
        outageRetentionUntil = 0L
        handler.removeCallbacks(expireOutageRetention)
    }

    private fun callHotspotPhase(): LocalHotspotCallPhase = when (call?.state) {
        "ringing" -> LocalHotspotCallPhase.RINGING
        "dialing" -> LocalHotspotCallPhase.DIALING
        "active" -> LocalHotspotCallPhase.ACTIVE
        else -> LocalHotspotCallPhase.IDLE
    }

    private fun updateLocalHotspotForCall() {
        if (callHotspotPhase() == LocalHotspotCallPhase.IDLE) clearOutageRetention()
        updateLocalHotspot()
    }

    private fun localHotspotAllowed() = !HotspotVpn.modem(android.os.Build.MODEL, android.os.Build.VERSION.SDK_INT) &&
        getSharedPreferences("local_call_wifi", MODE_PRIVATE).getBoolean("enabled", false)

    private fun localHotspotWanted(): Boolean {
        if (stopped || !localHotspotAllowed() || vpnGateway != null || vpnPeer != null || vpnShare != null ||
            pairings.vpnReceiver != null || transport?.internetAudio() == true) return false
        if (localHotspot?.currentOffer() == null && lanAudio?.ready() == true) return false
        pruneLocalHotspotHolds()
        val now = SystemClock.elapsedRealtime()
        if (outageRetentionUntil > 0L && now >= outageRetentionUntil) outageRetentionUntil = 0L
        val links = transport?.links().orEmpty().filter { it.supportsLanHotspot && it in liveLinks }
        val configured = Feature.CALLS.active(this) && Feature.CONTROL.active(this) && CallAudio.Setup.enabled(this) &&
            supportsPstnCallAudio()
        val preferred = links.any {
            val preference = UplinkHealth.mediaPreference(this, it.id)
            preference == CallMediaPreference.HYBRID || preference == CallMediaPreference.WIFI
        }
        val reportedHotspot: Boolean? = networkStatus?.opt(SenderNetwork.HOTSPOT.field) as? Boolean
        val suppressed = SenderHotspotSuppression.suppressed(manualHotspotPending, reportedHotspot)
        val demand = SenderHotspotDemand(
            stopped = stopped,
            manuallySuppressed = suppressed,
            configured = configured,
            capableReceiver = links.isNotEmpty(),
            preferredReceiver = preferred,
            callPhase = callHotspotPhase(),
            holdActive = localHotspotHolds.isNotEmpty(),
            outageRetained = outageRetentionUntil > now && callHotspotPhase() != LocalHotspotCallPhase.IDLE,
        )
        return SenderHotspotPolicy.wanted(demand)
    }

    private fun updateLocalHotspot() {
        val manager = localHotspot ?: return
        if (stopped) {
            manager.setDesired(false)
            return
        }
        manager.setDesired(localHotspotWanted())
    }

    private fun publishLinks(detail: String? = null) {
        updateVpnStatus()
        transport?.setPairingVisible(enrollment != null)
        val connected = transport?.links().orEmpty().map { it.id }.toSet()
        val receivers = runCatching { pairings.records() }.getOrDefault(emptyList()).map {
            it.device(connected = it.id in connected)
        }
        RelayState.set(RelayState(running = !stopped, connected = connected.isNotEmpty(),
            qr = enrollment?.takeIf { advertised }?.key?.let { PairKey.qr(it) }, detail = detail,
            tested = connected.isNotEmpty() && RelayState.current.tested,
            pairingExpiresAt = pairingExpiresAt.takeIf { enrollment != null }, receivers = receivers,
            localHotspot = localHotspot?.snapshot() ?: RelayState.current.localHotspot, bluetoothOff = bluetoothOff))
    }

    private fun disconnected(link: ReceiverLink) {
        NearbyFiles.interrupted(link.id)
        SharedAlerts.revoke(link.id)
        if (RelayState.pezhvakReceiver == link.id && RelayState.pezhvak.firstOrNull()?.running != true)
            RelayState.reportPezhvak(null, emptyList())
        if (link === vpnPeer) stopVpnSharing()
        liveLinks.remove(link)
        wifiPreparations.remove(link)?.path?.close()
        snapshots.remove(link)?.lan?.close()
        watchingLinks.remove(link)
        scheduleWatching.remove(link)
        closePhoneSession(link)
        if (watchingLinks.isEmpty()) stopWatchingData()
        pendingForget.remove(link)
        callLinkDisconnected(link)
        if (liveLinks.isEmpty()) resetLink()
        if (!stopped) {
            publishLinks()
            startVisible(RelayState.current.connected)
            updateLocalHotspot()
        }
    }

    private fun resetLink() {
        stopWatchingData()
        activeGeneration++
        radioStatus = null
        if (stopped || radioCommand?.reconnectable != true) radioCommand = null
        phoneCommand = null
        phoneSession = null
        phoneTools.stopFinding()
        phoneToolsWorker.execute { phoneTools.endSession() }
        scheduleWatching.clear()
        handler.removeCallbacks(statusPoll)
        networkStatus = null
        networkBusy = false
        networkCommand = null
        lastSenderStatus = null
        manualHotspotPending = null
        clearOutageRetention()
        snapshots.values.forEach { it.lan?.close() }
        snapshots.clear()
        watchingLinks.clear()
    }

    private fun callLinkDisconnected(link: ReceiverLink) {
        val claim = owner.claim?.takeIf { it.receiver == link.id }
        val changed = usingNativeCalls && !link.persistentCall &&
            nativeCalls.clearReceiver(link.id, except = claim?.call)
        if (claim != null) resetCallLink(link)
        if (usingNativeCalls && (changed || claim != null)) refreshNativeCalls()
    }

    private fun canKeepWifiAudio(id: String, receiver: String) =
        !stopped && !stoppingAudio && audioPublished && audioCommitted && audioCall == id &&
            pinnedMedia == (id to CallMedia.WIFI) && lastAudioOffer?.retainsWifi(id, receiver, audioAttempt) == true &&
            owner.owns(id, receiver) && call?.canRetryAudio(id, relayedCall, handsetAudioCall) == true &&
            (!usingNativeCalls || nativeCalls.receiverOwns(id, receiver) && nativeCalls.stateOf(id) == "active") &&
            controlAllowed(permission.ANSWER_PHONE_CALLS) && CallAudio.Setup.enabled(this) && lanAudio?.ready() == true

    private fun resetCallLink(link: ReceiverLink) {
        // CoC closure can precede the GATT disconnect by a few milliseconds. Its fallback
        // belongs only to that link, not to the next authenticated connection.
        cocRecovery?.let { recovery ->
            if (recovery.invalidatesFallback(link, pinnedMedia)) {
                pinnedMedia = null
                Log.i("EzcallRelay", "Discarding interrupted GATT fallback before reconnect")
            }
        }
        cocRecovery = null
        val tracked = call?.takeIf { it.id == relayedCall && (it.canRecoverCallLink || it.id == answeringCall) }
        val dialing = pendingDial?.takeIf { it.id == owner.claim?.call && SystemClock.elapsedRealtime() < it.deadline }
        val callId = tracked?.id ?: dialing?.id
        if (callId != null) retainLocalHotspotDuringOutage()
        val keepWifi = callId != null && link.persistentCall && canKeepWifiAudio(callId, link.id)
        if (!keepWifi) closeLanAudio()
        if (!stopped && callId != null) {
            if (!keepWifi && (recoveringCall?.id != callId || audioCommitted)) pauseAudioRoute(tracked?.id)
            if (recoveringCall?.id == callId) return
            if (keepWifi) Log.i("EzcallRelay", "Keeping authenticated Wi-Fi audio during Bluetooth recovery")
            // A radio timeout says nothing about LAN reachability. Preserve failed Wi-Fi evidence across reconnects.
            else if (tracked != null) {
                bluetoothDroppedCall = callId
                Log.i("EzcallRelay", "Bluetooth dropped during the call; waiting for an authenticated link")
            }
            val recovery = CallRecovery(callId, SystemClock.elapsedRealtime(),
                persistent = link.persistentCall && (tracked?.canRecoverCallLink == true || dialing != null))
            recoveringCall = recovery
            if (!recovery.persistent) handler.postDelayed({
                if (recoveringCall !== recovery) return@postDelayed
                abandonRecovery()
                if (usingNativeCalls) refreshNativeCalls()
            }, CallRecovery.WINDOW_MS)
            return
        }
        if (link.persistentCall && !stopped && usingNativeCalls) {
            stopAudio()
            return
        }
        abandonRecovery()
    }

    private fun abandonRecovery() {
        recoveringCall = null
        if (relayedCall != null && !usingNativeCalls) {
            answeringCall = null
            call?.takeIf { it.id == relayedCall }?.let {
                if (silentRecoveryCall != it.id) handsetAudioCall = it.id
                publishCall(it.copy(state = "ended"))
            }
        }
        relayedCall = null
        nativeAudioDesired = null
        pendingNativeStates.clear()
        if (usingNativeCalls) owner.claim?.receiver?.let(nativeCalls::clearReceiver)
        stopAudio()
    }

    private fun acquireCall(id: String, receiver: String): Boolean {
        if (!owner.acquire(id, receiver)) {
            sendCallError(id, "This call is being handled on another device.", receiver)
            return false
        }
        transport?.selectAudioReceiver(receiver)
        return true
    }

    private fun releaseCall(id: String) {
        clearCallWifiPreparation(id)
        if (completingCalibration == id) completingCalibration = null
        if (recoveringCall?.id == id) {
            if (audioCall == id && audioCommitted && lastAudioOffer?.keepsWifi == true) stopAudio()
            recoveringCall = null
        }
        if (wifiFallbackCall == id) wifiFallbackCall = null
        if (bluetoothDroppedCall == id) bluetoothDroppedCall = null
        if (ringbackFailedCall == id) ringbackFailedCall = null
        if (ringbackRetriedCall == id) ringbackRetriedCall = null
        if (calibration.running && calibration.callId == id) {
            endCalibrationReport()
            calibration.fail(id)
            refreshTestOffer()
            RelayState.set(RelayState.current)
        }
        if (audioRetry?.callId == id) clearAudioRetry()
        if (pinnedMedia?.first == id) pinnedMedia = null
        if (cocRecovery?.call == id) cocRecovery = null
        if (manualMediaRetry == id) manualMediaRetry = null
        owner.release(id)
        transport?.selectAudioReceiver(owner.claim?.receiver)
        updateLocalHotspotForCall()
    }

    private fun releaseReceiverAudio(receiver: String) {
        owner.claim?.takeIf { it.receiver == receiver }?.let { claim ->
            if (pendingDial?.id == claim.call) {
                pendingDial = null
                releaseCallSetupWakeLock()
            }
            abandonRecovery()
            releaseCall(claim.call)
        }
        if (usingNativeCalls) {
            nativeCalls.clearReceiver(receiver)
            refreshNativeCalls()
        }
    }

    private fun sendCapabilities(receiver: String? = null) {
        if (receiver == null) {
            transport?.links()?.forEach { sendCapabilities(it.id) }
            return
        }
        val calls = Feature.CALLS.active(this) && Feature.CONTROL.active(this)
        val (texts, contacts) = readableData()
        val packet = JSONObject().put("type", "capabilities")
            .put("control", calls && hasPermission(permission.ANSWER_PHONE_CALLS))
            .put("end_status", true)
            .put("decline_ringing", true)
            .put("call_wake", true)
            .put("end_call", (usingNativeCalls || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P || hanoferEndAvailable()) &&
                controlAllowed(permission.ANSWER_PHONE_CALLS))
            .put("compact_ready", true)
            .put("dial", calls && hasPermission(permission.CALL_PHONE))
            .put("resume_call", true)
            .put("persistent_call", true)
            .put("ring_presented", usingNativeCalls && calls && hasPermission(permission.ANSWER_PHONE_CALLS))
            .put("call_controls", usingNativeCalls && controlAllowed(permission.ANSWER_PHONE_CALLS) &&
                transport?.supportsCallControls(receiver) == true)
            .put("take_call", canTakeNativeCall(receiver))
            .put("sim_phone_accounts", true)
            .put("audio_route", true)
            .put("audio_route_v2", true)
            .put("audio_retry", true)
            .put("pezhvak", true)
            .put("active_call_id", call?.takeUnless { it.id == handsetAudioCall || it.state == "ended" }?.id.orEmpty())
            .put("audio", advertisedAudioMode(receiver).wire)
            .put("audio_path", transport?.audioReady(receiver, UplinkHealth.mediaPreference(this, receiver)) == true)
            .put("texts", texts || liveSmsAllowed())
            .put("incremental_sync", true)
            .put("sms_status", true)
            .put("sms_message_id", true)
            .put("sms_workflow", 1)
            .put("sms_read_write", runCatching { SenderSmsInbox(this).canMirrorRead() }.getOrDefault(false))
            .put("sms_read_generation", SenderSmsInbox(this).readGeneration())
            .put("sms_delete", runCatching { SenderSmsInbox(this).canDelete() }.getOrDefault(false))
            .put("call_decline_sms", usingNativeCalls &&
                calls && hasPermission(permission.ANSWER_PHONE_CALLS) && Feature.CALLER.active(this) &&
                Feature.SEND_SMS.active(this))
            .put("sms_schedule", Feature.SEND_SMS.active(this))
            .put("contacts", contacts)
            .put("call_history", readableCallHistory())
            .put("contact_write", SenderContacts.allowed(this))
            .put("contact_photo", contacts)
            .put("send_sms", Feature.SEND_SMS.active(this))
            .put(LocalHotspotProtocol.CAPABILITY, localHotspotAllowed())
            .put("tools_v1", true)
            .put("recordings", pairings.sharesRecordings(receiver))
        if (liveLinks.any { it.id == receiver && it.supportsSmsLan }) packet.put(LanSmsSync.CAPABILITY, true)
        transport?.sendTo(receiver, packet)
    }

    private fun readableCallHistory() = Feature.CALLS.active(this) && Feature.CALL_HISTORY.active(this)

    private fun readableData() =
        (Feature.SMS.active(this) && hasPermission(permission.READ_SMS)) to Feature.CONTACTS.active(this)

    private fun liveSmsAllowed() = Feature.SMS.optedIn(this) && hasPermission(permission.RECEIVE_SMS)

    private fun publishSenderStatus(receiver: String? = null) {
        updateVpnStatus()
        if (!RelayState.current.connected || stopped) return
        val allowed = SenderNetworkControl.allowed(this)
        val battery = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val signal = if (Build.VERSION.SDK_INT >= 28) runCatching {
            getSystemService(TelephonyManager::class.java)?.signalStrength?.level
        }.getOrNull() else null
        val packet = JSONObject().put("type", "sender_status")
            .put("battery", SenderNetwork.batteryPercent(battery)).put("network_allowed", allowed)
            .put(SenderNetwork.CELLULAR_SIGNAL_FIELD, SenderNetwork.cellularSignalLevel(signal))
            .put("phone_tools", phoneTools.snapshot(radioStatus))
        val outgoing = Feature.SEND_SMS.active(this) || Feature.CONTROL.active(this)
        if (outgoing || Feature.CALLS.active(this)) {
            val sender = SenderSim(this)
            val routes = if (outgoing) sender.routes else sender.incomingSlots
            if (routes.lines.isNotEmpty() || routes.configured != null) packet.put("sim_routes", routes.packet())
        }
        if (allowed) {
            packet.put("network_ready", networkStatus?.opt("network_ready"))
            packet.put("wifi_tools", networkStatus?.opt("wifi_tools")).put("wifi", networkStatus?.opt("wifi"))
            for (setting in SenderNetwork.entries) packet.put(setting.field, networkStatus?.opt(setting.field))
        }
        val permitted = pairings.vpnReceiver
        val selected = permitted?.let { id -> liveLinks.firstOrNull { it.id == id } }
        if (selected != null && (receiver == null || receiver == selected.id)) {
            val personal = JSONObject(packet.toString()).put("vpn_tunnel", true).put("vpn_allowed", readyVpn() != null)
            vpnShare?.let { personal.put("vpn_host", it.local.hostAddress).put("vpn_port", it.port) }
            if (receiver != null) {
                transport?.sendTo(selected.id, personal)
                return
            }
            // Avoid broadcasting unchanged battery, SIM and tool data on every VPN status poll.
            val snapshot = selected.id + ":" + personal.toString()
            if (snapshot == lastSenderStatus) return
            var delivered = transport?.sendTo(selected.id, personal) == true
            liveLinks.filter { it !== selected }.forEach {
                if (transport?.sendTo(it.id, packet) != true) delivered = false
            }
            lastSenderStatus = if (delivered) snapshot else null
            return
        }
        val serialized = packet.toString()
        if (receiver != null) transport?.sendTo(receiver, packet)
        else if (serialized != lastSenderStatus && transport?.send(packet) == true) lastSenderStatus = serialized
    }

    private fun scheduleStatusPoll() {
        handler.removeCallbacks(statusPoll)
        if (!stopped && RelayState.current.connected) {
            // Battery, signal and radio status come from shell commands; poll less often while nobody uses the phone.
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive != false
            handler.postDelayed(statusPoll, statusPollDelay(interactive))
        }
    }

    private fun refreshNetwork(requestID: String? = null, payload: ByteArray = byteArrayOf(), link: ReceiverLink? = null) {
        scheduleStatusPoll()
        val connected = !stopped && RelayState.current.connected
        val legacyAllowed = SenderNetworkControl.allowed(this)
        val radioAllowed = SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS)
        if (!connected || (!legacyAllowed && !radioAllowed)) {
            networkStatus = null
            radioStatus = null
            if (requestID != null) sendNetworkResult(checkNotNull(link), requestID, false)
            return
        }
        if (requestID != null && !legacyAllowed) return sendNetworkResult(checkNotNull(link), requestID, false)
        if (requestID == null && networkBusy) return
        if (requestID != null) {
            if (networkCommand != null) {
                sendNetworkResult(checkNotNull(link), requestID, false)
                return
            }
            networkCommand = requestID
        }
        val generation = activeGeneration
        networkBusy = true
        networkWorker.execute {
            fun authorized() = generation == activeGeneration && (link == null || link in liveLinks) &&
                SenderNetworkControl.allowed(this)
            val status = if (authorized()) SenderNetworkControl.request(this, payload, ::authorized) else null
            val radios = if (requestID == null && radioAllowed) requestRadio(JSONObject().put("action", "status"), generation)
                else null
            handler.post {
                if (stopped || generation != activeGeneration) return@post
                if (requestID != null) networkCommand = null
                networkBusy = networkCommand != null
                networkStatus = status.takeIf { SenderNetworkControl.allowed(this) }
                if (requestID == null && radioCommand == null) radioStatus = radios
                if (requestID != null) manualHotspotPending = null
                // Derive manual-hotspot suppression from the current reported radio state; a rejected command
                // cannot keep the automatic hotspot disabled and a hotspot that reports off clears it.
                updateLocalHotspot()
                publishSenderStatus()
                if (requestID != null) sendNetworkResult(checkNotNull(link), requestID, networkStatus?.opt("ok") == true)
            }
        }
    }

    private fun sendNetworkResult(link: ReceiverLink, id: String, ok: Boolean) {
        transport?.takeIf { it.isCurrent(link) }?.sendTo(link.id, PhoneData.packet("network_result", id).put("ok", ok))
    }

    private fun requestRadio(request: JSONObject, generation: Int, link: ReceiverLink? = null): JSONObject? {
        fun authorized() = generation == activeGeneration && (link == null || link in liveLinks) && SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS)
        if (!authorized()) return null
        val lines = SenderSim(this).routes.lines
        val sim = request.opt("sim")
        if (request.optString("action") in setOf("data_sim", "network_type") && lines.none { it.id == sim }) {
            return SenderPhoneTools.result("unsupported")
        }
        return SenderRadioTools.request(this, request.put("sims", org.json.JSONArray(lines.map { it.id })), ::authorized)
    }

    private fun closePhoneSession(link: ReceiverLink) {
        val session = phoneSession?.takeIf { it.first === link } ?: return
        phoneSession = null
        phoneToolsWorker.execute { phoneTools.endSession(session.second) }
    }

    private fun phoneToolResult(link: ReceiverLink, id: String, result: JSONObject) {
        if (link in liveLinks && !stopped) transport?.sendTo(link.id, result.put("type", "phone_tools_result").put("id", id))
    }

    private fun usePhoneTool(link: ReceiverLink, id: String, request: JSONObject) {
        val generation = activeGeneration
        val action = request.opt("action") as? String ?: return
        when (action) {
            in SenderWifiControl.actions -> {
                fun authorized() = generation == activeGeneration && link in liveLinks && SenderNetworkControl.allowed(this)
                if (!authorized() || networkStatus?.opt("wifi_tools") != true) {
                    return phoneToolResult(link, id, SenderPhoneTools.result("unsupported"))
                }
                if (radioCommand != null || networkCommand != null) {
                    return phoneToolResult(link, id, SenderPhoneTools.result("busy"))
                }
                networkCommand = id
                networkBusy = true
                networkWorker.execute {
                    val result = SenderRadioTools.request(this, request, ::authorized) ?: SenderPhoneTools.result("unknown")
                    handler.post {
                        if (stopped || generation != activeGeneration || networkCommand != id) return@post
                        networkCommand = null
                        networkBusy = false
                        (result.opt("wifi") as? Boolean)?.let { enabled ->
                            networkStatus?.put("wifi", enabled)
                            publishSenderStatus()
                        }
                        if (authorized()) phoneToolResult(link, id, result)
                        refreshNetwork()
                    }
                }
            }
            "airplane", "airplane_ack", "bt_tether", "data_sim", "network_type" -> {
                val ack = action == "airplane_ack"
                val pending = radioCommand
                if (!SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS) ||
                    (!ack && request.opt("confirmed") != true) ||
                    (ack && pending?.acceptsAcknowledgement(link, id) != true)) {
                    return phoneToolResult(link, id, SenderPhoneTools.result("unsupported"))
                }
                if (!ack && (radioCommand != null || networkCommand != null)) {
                    return phoneToolResult(link, id, SenderPhoneTools.result("busy"))
                }
                val command = if (ack) checkNotNull(pending) else {
                    RadioCommand(link.id, id, action == "airplane" && request.opt("enabled") == true)
                }
                command.awaitingAcknowledgement = false
                radioCommand = command
                radioStatus = null
                publishSenderStatus()
                networkWorker.execute {
                    val result = requestRadio(request, generation, link) ?: SenderPhoneTools.result("unknown")
                    handler.post {
                        if (stopped || radioCommand !== command ||
                            (generation != activeGeneration && !command.reconnectable)) return@post
                        val waitingForLink = result.optString("outcome") == "verify_link"
                        val recipient = if (command.reconnectable) {
                            transport?.links()?.firstOrNull { it.id == command.receiver }
                        } else link
                        if (ack && transport?.isCurrent(link) != true && result.optString("outcome") == "unknown") {
                            command.awaitingAcknowledgement = true
                            recipient?.let { phoneToolResult(it, id, SenderPhoneTools.result("verify_link")) }
                            return@post
                        }
                        command.awaitingAcknowledgement = waitingForLink
                        recipient?.let { phoneToolResult(it, id, result) }
                        if (!waitingForLink) {
                            radioCommand = null
                            refreshNetwork()
                        } else handler.postDelayed({
                            if (radioCommand === command) {
                                radioCommand = null
                                refreshNetwork()
                            }
                        }, 48_000)
                    }
                }
            }
            "find", "ringer", "ussd_send", "ussd_reply", "ussd_cancel" -> {
                fun authorized() = generation == activeGeneration && link in liveLinks && SenderPhoneTools.allowed(this, SenderPhoneTools.PHONE)
                if (!authorized()) return phoneToolResult(link, id, SenderPhoneTools.result("unsupported"))
                if (phoneCommand != null) return phoneToolResult(link, id, SenderPhoneTools.result("busy"))
                if (action in setOf("ussd_reply", "ussd_cancel") && phoneSession != (link to request.optString("session"))) {
                    return phoneToolResult(link, id, SenderPhoneTools.result("unsupported"))
                }
                val ownedSession = phoneSession?.takeIf { it.first === link }?.second
                phoneCommand = action
                phoneToolsWorker.execute {
                    val result = runCatching {
                        if (!authorized()) SenderPhoneTools.result("unknown") else when (action) {
                            "find" -> (request.opt("enabled") as? Boolean)?.let { enabled ->
                                phoneTools.find(enabled, ::publishSenderStatus)
                            } ?: SenderPhoneTools.result("invalid")
                            "ringer" -> phoneTools.setRinger(request.optString("mode"))
                            else -> phoneTools.ussd(request, ownedSession, ::authorized)
                        }
                    }.getOrElse { SenderPhoneTools.result("unknown") }
                    handler.post {
                        if (generation != activeGeneration || stopped) return@post
                        phoneCommand = null
                        publishSenderStatus()
                        phoneToolResult(link, id, if (authorized()) result else SenderPhoneTools.result("unknown"))
                        val token = result.opt("session") as? String
                        if (action.startsWith("ussd") && phoneSession?.first === link && phoneSession?.second != token) {
                            phoneSession = null
                        }
                        if (token != null && phoneSession != (link to token)) {
                            if (authorized()) {
                                phoneSession = link to token
                                handler.postDelayed({
                                    if (phoneSession == (link to token)) closePhoneSession(link)
                                }, 60_000)
                            } else phoneToolsWorker.execute { phoneTools.endSession(token) }
                        }
                    }
                }
            }
            else -> phoneToolResult(link, id, SenderPhoneTools.result("unsupported"))
        }
    }

    private var snapshotSharing = false to false
    private var snapshotLiveSms = false
    private var snapshotCallHistory = false
    private var dataChangePending = false
    private var smsChangePending = false
    private class DataWatch(val started: Long, val alerted: MutableSet<String> = mutableSetOf())
    private val watchingLinks = mutableMapOf<ReceiverLink, DataWatch>()
    // Keep both probes and registry writes on the same worker as snapshots and remote deletion.
    private val smsRowHistory by lazy {
        SmsRowHistory(this) { verify ->
            handler.postDelayed({
                if (!stopped) worker.execute {
                    if (runCatching { verify() }.getOrDefault(false)) handler.post {
                        if (!stopped && readableData().first) {
                            smsChangePending = true
                            if (!dataChangePending) dataChangePending = handler.post(notifyDataChanged)
                        }
                    }
                }
            }, 2500)
        }
    }

    private val notifyDataChanged = Runnable {
        dataChangePending = false
        val smsChanged = smsChangePending
        smsChangePending = false
        if (!stopped && (readableData() != (false to false) || readableCallHistory())) {
            val packet = JSONObject().put("type", "sync_changed")
            if (smsChanged && readableData().first) packet.put("sms_changed", true)
            val queued = watchingLinks.keys.count { transport?.sendTo(it.id, packet) == true }
            Log.d("EzcallSms", "sender sync_changed queued=$queued watchers=${watchingLinks.size}")
        }
    }
    private val relayRecentSms = Runnable {
        val channel = transport ?: return@Runnable
        if (stopped || watchingLinks.isEmpty() || !readableData().first) return@Runnable
        val since = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(3)
        liveWorker.execute {
            val messages = runCatching { SenderSmsInbox(this).recentUnread(since) }.getOrNull() ?: return@execute
            handler.post {
                if (channel !== transport || stopped || !readableData().first) return@post
                val ids = messages.mapTo(mutableSetOf()) { it.getString("id") }
                for ((link, watch) in watchingLinks) {
                    if (!channel.isCurrent(link)) continue
                    watch.alerted.retainAll(ids)
                    for (sms in messages.asReversed()) {
                        val id = sms.getString("id")
                        if (sms.getLong("date") >= watch.started && id !in watch.alerted &&
                            channel.sendTo(link.id, sms.put("type", "sms"))) watch.alerted.add(id)
                    }
                }
            }
        }
    }
    private val dataObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (watchingData && (uri == null || uri.authority == "sms")) {
                smsChangePending = true
                handler.removeCallbacks(relayRecentSms)
                handler.postDelayed(relayRecentSms, 250)
            }
            if (watchingData && !dataChangePending) {
                if (uri?.authority == "sms") Log.d("EzcallSms", "sender provider_changed")
                dataChangePending = handler.postDelayed(notifyDataChanged, 1_000)
            }
        }
    }
    private val recheckSms = object : Runnable {
        override fun run() {
            if (stopped || watchingLinks.isEmpty() || !readableData().first) return
            // A row becoming visible to this app need not change the provider or notify observers.
            if (!dataChangePending) notifyDataChanged.run()
            handler.postDelayed(this, SMS_RECHECK_INTERVAL_MS)
        }
    }
    private var watchingData = false

    private fun watchData(link: ReceiverLink) {
        watchingLinks.getOrPut(link) { DataWatch(System.currentTimeMillis()) }
        watchData()
    }

    private fun watchData() {
        if (watchingData || watchingLinks.isEmpty()) return
        val (sms, contacts) = readableData()
        try {
            if (sms) {
                contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, dataObserver)
                watchingData = true
                handler.postDelayed(recheckSms, SMS_RECHECK_INTERVAL_MS)
                Log.d("EzcallSms", "sender provider_observing")
            }
            if (contacts) {
                contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, dataObserver)
                watchingData = true
            }
            if (readableCallHistory()) {
                contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, dataObserver)
                watchingData = true
            }
        } catch (_: SecurityException) {
            Log.w("EzcallSms", "sender provider_observer_denied")
            stopWatchingData()
        }
    }

    private fun stopWatchingData() {
        if (watchingData) contentResolver.unregisterContentObserver(dataObserver)
        watchingData = false
        handler.removeCallbacks(notifyDataChanged)
        handler.removeCallbacks(relayRecentSms)
        handler.removeCallbacks(recheckSms)
        dataChangePending = false
        smsChangePending = false
    }
    private data class OutgoingSms(val receiver: String, val id: String, val token: String,
                                   val parts: SmsParts, val number: String, val body: String,
                                   var providerRow: Long? = null, var confirming: Boolean = false) {
        fun matches(receiver: String, id: String) = this.receiver == receiver && this.id.equals(id, ignoreCase = true)
    }
    private var outgoingSms: OutgoingSms? = null
    private data class DeclineReply(val receiver: String, val request: String, val callID: String,
                                    val native: android.telecom.Call, val number: String, val body: String, val sim: Int)
    private var declineReply: DeclineReply? = null
    private val smsResults = mutableMapOf<String, SmsSendReceipts>()
    private val scheduleWatching = mutableSetOf<ReceiverLink>()
    private val smsOutbox by lazy { SenderSmsOutbox(this) }
    private var smsReceiverRegistered = false
    private class Delivery(val receiver: String, val id: String, val parts: SmsParts)
    private val deliveries = linkedMapOf<String, Delivery>()

    private fun reportDelivery(token: String) {
        val delivery = deliveries[token] ?: return
        if (delivery.parts.remaining != 0 && !delivery.parts.failed) return
        val sent = smsResults[delivery.receiver]?.get(delivery.id) ?: return
        deliveries.remove(token)
        if (sent.error != null || !readableData().first || !Feature.SEND_SMS.active(this)) return
        transport?.sendTo(delivery.receiver, PhoneData.packet("sms_delivery", delivery.id)
            .put("message_id", sent.messageID).put("delivered", !delivery.parts.failed))
    }

    private val smsSent = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val (token, index) = intent.data?.pathSegments?.takeIf { it.size == 2 } ?: return
            if (intent.action == ACTION_SMS_DELIVERED) {
                val delivery = deliveries[token] ?: return
                val pdu = intent.getByteArrayExtra("pdu") ?: return
                val format = intent.getStringExtra("format") ?: return
                val status = runCatching { android.telephony.SmsMessage.createFromPdu(pdu, format)?.status }
                    .getOrNull() ?: return
                val success = deliveryOutcome(format, status) ?: return
                if (delivery.parts.record(index.toIntOrNull() ?: return, success)) reportDelivery(token)
                return
            }
            val sending = outgoingSms ?: return
            if (token != sending.token || !sending.parts.record(index.toIntOrNull() ?: return, resultCode == Activity.RESULT_OK)) return
            if (resultCode == Activity.RESULT_OK) {
                sentSmsProviderRow(intent.getStringExtra("uri"))?.let { sending.providerRow = it }
            }
            if (sending.parts.remaining != 0) return
            val row = sending.providerRow
            val error = if (sending.parts.failed) "Some or all of the SMS could not be sent. Check Android before retrying." else null
            if (error == null && row != null && readableData().first) {
                sending.confirming = true
                fun finishConfirmation(messageID: String?) {
                    if (outgoingSms !== sending) return
                    outgoingSms = null
                    completeSms(sending.receiver, sending.id, null, messageID)
                    reportDelivery(token)
                }
                handler.postDelayed({ finishConfirmation(null) }, 2_000)
                liveWorker.execute {
                    val messageID = runCatching { SenderSmsInbox(this@RelayService).sentMessageID(row, sending.number, sending.body) }.getOrNull()
                    handler.post { finishConfirmation(messageID) }
                }
            } else {
                outgoingSms = null
                completeSms(sending.receiver, sending.id, error)
                if (error == null) reportDelivery(token) else deliveries.remove(token)
            }
        }
    }

    private fun refreshSharing() {
        if (stopped) return
        if (!SenderPhoneTools.allowed(this, SenderPhoneTools.PHONE)) {
            phoneTools.stopFinding()
            phoneToolsWorker.execute { phoneTools.endSession() }
        }
        if (!Feature.SEND_SMS.active(this)) runCatching { smsOutbox.revokePending() }
        val sharing = readableData()
        val liveSms = liveSmsAllowed()
        val callHistory = readableCallHistory()
        if (snapshotSharing != sharing || snapshotLiveSms != liveSms || snapshotCallHistory != callHistory) {
            stopWatchingData()
            snapshotSharing = sharing
            snapshotLiveSms = liveSms
            snapshotCallHistory = callHistory
            transport?.clearBulk()
            snapshots.forEach { (link, snapshot) ->
                snapshot.lan?.close()
                sendSyncError(link, snapshot.id)
            }
            snapshots.clear()
            watchData()
        }
        if (usingNativeCalls || nativeCalls.enabled()) refreshNativeCalls(force = true)
        SenderInCallService.current?.refreshNotices()
        val current = call
        val visible = current?.withCallerSharing(Feature.CALLER.active(this))
        call = visible
        if (!Feature.CALLS.active(this)) {
            stopOutgoingAnswerMonitor()
            cancelAnonymousRing()
            if (call != null) sendCall("ended", "")
            current?.let { releaseCall(it.id) }
            call = null
        } else if (visible != null && visible !== current && visible.id != handsetAudioCall) {
            publishCall(visible)
        }
        if (!Feature.CALLS.active(this) || !Feature.CONTROL.active(this)) {
            if (relayedCall != null) abandonRecovery()
        }
        startVisible(RelayState.current.connected)
        sendCapabilities()
        refreshNetwork()
        publishSenderStatus()
    }

    private fun toolsBusy() = stopped || call != null || audioCall != null || pendingDial != null ||
        calibration.running || SenderInCallService.calls().isNotEmpty()

    private fun handleRequest(link: ReceiverLink, message: JSONObject) {
        // The frame already passed the authenticated session. A request this version can't read is dropped,
        // as protocol v1 has no generic error reply; closing the link would cut calls and SMS for a newer Receiver.
        val type = message.opt("type") as? String
        val id = message.opt("id") as? String
        if (type == null || id == null || !requestId(id)) {
            Log.w("EzcallRelay", "Ignored a malformed request")
            return
        }
        val isPong = type == "pong"
        if (isPong) {
            Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$id pong_decoded")
            if (connectionTestLink === link) ConnectionCheck.receivedPong(id)
        }
        pendingForget[link]?.let {
            if (isPong && connectionTestLink === link) ConnectionCheck.receivedPong(id, rejected = true)
            if (isPong) Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$id pong_rejected reason=unpair_pending")
            if (type == "unpair_ack" && id == it) transport?.disconnectReceiver(link.id)
            return
        }
        if (link !in liveLinks) {
            if (isPong && connectionTestLink === link) ConnectionCheck.receivedPong(id, rejected = true)
            if (isPong) Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$id pong_rejected reason=inactive_link")
            return
        }
        val receiver = link.id
        val callId = id.lowercase(java.util.Locale.ROOT)
        when (type) {
            DiagnosticReportWire.REPLY -> {
                val request = diagnosticRequest?.takeIf { it.id == id && link in it.waiting } ?: return
                val role = link.diagnosticRole ?: return
                message.optJSONObject("report")?.let { DiagnosticReportWire.receiverReport(it, role) }
                    ?.let(request.reports::add)
                request.waiting.remove(link)
                if (request.waiting.isEmpty()) request.finish()
            }
            "ping" -> {
                val diagnostic = message.optString("diagnostic") == "1"
                if (ConnectionCheck.respond(this, "sender", hasBluetoothPermissions(this), !stopped, id, diagnostic) {
                        transport?.sendTo(receiver, PhoneData.packet("pong", id)) == true
                    }) {
                    RelayState.set(RelayState.current.copy(tested = true))
                } else if (diagnostic) RelayState.set(RelayState.current)
            }
            "pong" -> if (connectionTestLink === link) {
                ConnectionCheck.reply(id)
            } else {
                Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$id pong_rejected reason=wrong_link")
            }
            "vpn_join", "vpn_tunnel" -> serveVpn(link, message.optString("address"), id, type == "vpn_tunnel")
            "vpn_stop" -> if (vpnPeer === link) stopVpnSharing()
            "network_set" -> {
                val setting = SenderNetwork.fromField(message.opt("setting") as? String)
                val enabled = message.opt("enabled") as? Boolean
                if (radioCommand != null || setting == null || enabled == null || !setting.supports(enabled) ||
                    networkStatus?.opt(setting.field) !is Boolean) {
                    sendNetworkResult(link, id, false)
                } else {
                    if (setting == SenderNetwork.HOTSPOT || setting == SenderNetwork.INTERNET ||
                        setting == SenderNetwork.INTERNET_TOGGLE) {
                        manualHotspotPending = enabled
                        updateLocalHotspot()
                    }
                    refreshNetwork(id, setting.command(enabled), link)
                }
            }
            LocalHotspotProtocol.REPORT -> if (link.supportsLanHotspot) {
                HotspotReport.read(message)?.let { localHotspot?.onReceiverReport(it) }
            }
            "phone_tools_set" -> usePhoneTool(link, id, message)
            "sync" -> {
                if (message.optBoolean("watch")) watchData(link)
                val since = if (message.has("smsCursor")) {
                    (message.opt("smsCursor") as? String)?.let(SmsCursor::decode) ?: return sendSyncError(link, id)
                } else null
                val contactsVersion = (message.opt("contactsVersion") as? String)?.takeIf { it.length == 64 }
                sync(link, id, since, contactsVersion, message.optInt("smsWorkflow") == 1,
                    message.optBoolean("callHistory"), (message.opt("callHistoryVersion") as? String)
                        ?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }, callHistoryLimit(message.opt("callHistoryLimit")),
                    photos = message.opt("contact_photo") == true,
                    wantsLan = link.supportsSmsLan && message.opt(LanSmsSync.CAPABILITY) == true)
            }
            "contact_save" -> saveContact(link, id, message)
            "tools_ready" -> {
                link.supportsTools = true
                link.acceptsNotices = message.opt("alerts") == true
                if (!link.acceptsNotices) SharedAlerts.revoke(link.id)
            }
            "notice_reply" -> if (link.supportsTools && link.acceptsNotices) {
                val ok = !toolsBusy() && SharedAlerts.reply(this, link.id, id, message.optString("body"))
                transport?.sendTo(link.id, PhoneData.packet("notice_result", id).put("ok", ok))
            }
            "file_invite", "file_accept", "file_done", "file_cancel" -> if (link.supportsTools) {
                NearbyFiles.dispatch(link.id, message, toolsBusy()) { transport?.sendTo(link.id, it) }
            }
            "recordings", "recording_fetch" -> when {
                !pairings.sharesRecordings(link.id) -> transport?.sendTo(link.id,
                    PhoneData.packet("recording_error", id).put("message", getString(R.string.s_recording_denied)))
                type == "recordings" -> listRecordings(link, id)
                else -> fetchRecording(link, id, message)
            }
            "call_control" -> controlNativeCall(callId, receiver, message.opt("action") as? String)
            "call_answer" -> answer(callId, receiver)
            "ring_presented" -> if (usingNativeCalls && Feature.CALLS.active(this) &&
                controlAllowed(permission.ANSWER_PHONE_CALLS)) SenderInCallService.current?.receiverPresentedRing(callId)
            "call_wake" -> {
                // A suspended phone can still have an authenticated but stale WebRTC channel.
                transport?.sendTo(receiver, PhoneData.packet("call_wake_ack", id))
                if (!Feature.CALLS.active(this) || callId == handsetAudioCall) return
                if (usingNativeCalls) {
                    if (nativeCalls.stateOf(callId) == "ringing") refreshNativeCalls(force = true, recipient = receiver)
                } else call?.takeIf { it.id == callId && it.state == "ringing" }?.let {
                    publishCall(it.withCallerSharing(Feature.CALLER.active(this)), receiver)
                }
            }
            "call_decline" -> hangUp(callId, receiver, ringingOnly = true)
            "call_end" -> {
                if (owner.owns(callId, receiver)) ConnectionJournal.record(this, ConnectionJournal.Code.RECEIVER_END_REQUEST)
                hangUp(callId, receiver)
            }
            "call_end_status" -> sendEndReceipt(receiver, callId)
            "audio_retry_support" -> link.supportsAudioRetry = true
            "pezhvak_support" -> link.supportsPezhvak = true
            "pezhvak_request" -> if (link.supportsPezhvak) beginDoctor(receiver, id, link)
            "pezhvak_status" -> {
                val run = doctor ?: return
                val mic = message.opt("mic") as? Boolean ?: return
                if (run.receive(link, id, mic, message.optBoolean("restricted"), message.optBoolean("alerts", true))) {
                    link.supportsPezhvak = true
                    pollDoctor(run)
                }
            }
            "pezhvak_accept" -> {
                if (!link.supportsPezhvak || !calibration.requireMic || calibration.waitingFor != receiver ||
                    !owner.owns(callId, receiver) || audioCall != callId || stoppingAudio || !audioCommitted ||
                    recoveringCall != null || !calibrationCallActive(callId) ||
                    !controlAllowed(permission.ANSWER_PHONE_CALLS) || message.optInt("audio_session") != audioAttempt ||
                    message.optInt("ready_id") != audioReadiness) return
                val probe = callAudio?.numberTest(audioAttempt, audioReadiness) ?: return
                val mic = probe.microphone ?: return
                if (calibration.number !== probe || !mic.accept(SystemClock.elapsedRealtime())) return
                sendMicStage(callId, probe, mic, speaking = true)
            }
            BleAudioChannel.SWITCH_ACK -> {
                val recovery = cocRecovery ?: return
                if (callId != audioCall || callId != recovery.call || !owner.owns(callId, receiver) ||
                    !receiverHasAudio(callId) || !audioCommitted || stoppingAudio || recoveringCall != null ||
                    pinnedMedia != (callId to CallMedia.GATT) || transport?.audioLink() !== link ||
                    !recovery.accepts(link, audioAttempt, audioReadiness, message.optInt("audio_session"),
                        message.optInt("ready_id"), SystemClock.elapsedRealtime())) return
                cocRecovery = null
                handoverEvent("confirmed")
                verifyGattLater(recovery)
            }
            "audio_health" -> {
                if (!owner.owns(callId, receiver) || callId != audioCall || !audioCommitted || stoppingAudio ||
                    message.optInt("audio_session") != audioAttempt || message.optInt("ready_id") != audioReadiness) return
                val mic = calibration.number?.microphone
                if (mic != null && calibration.requireMic && calibration.waitingFor == receiver &&
                    calibrationCallActive(callId) && recoveringCall == null && transport?.audioLink() === link) {
                    if (mic.observe(audioAttempt, audioReadiness, message.optInt("window"), SystemClock.elapsedRealtime(),
                            message.opt("received") as? Boolean ?: return, message.opt("sending") as? Boolean ?: return,
                            callAudio?.lastDecodedAt(audioAttempt, audioReadiness) ?: return,
                            message.opt("mic_expected") as? Boolean ?: return)) {
                        mic.discard()
                        calibration.retryNumberOnce()
                        stopAudio(reason = getString(R.string.s_pezhvak_gap))
                    }
                } else if (canRetryAudio(callId)) receiveAudioHealth(callId, message)
            }
            "audio_calibration_played" -> {
                if (owner.owns(callId, receiver) && audioCall == callId && audioCommitted &&
                    message.optInt("audio_session") == audioAttempt && message.optInt("ready_id") == audioReadiness) {
                    val playedBefore = calibration.downlinkPlayed
                    val now = SystemClock.elapsedRealtime()
                    val complete = calibration.played(callId, now)
                    if (!playedBefore && calibration.downlinkPlayed) {
                        recordCalibration("active")
                        if (calibration.guidedNumber) {
                            Log.i("EzcallRelay", "Number test reply played attempt=$audioAttempt ready=$audioReadiness")
                            RelayState.set(RelayState.current)
                        }
                        if (calibration.digital) {
                            Log.i("EzcallRelay", "Digital playback attempt=$audioAttempt ready=$audioReadiness " +
                                "ms=${calibration.pilotElapsed(now)}")
                            RelayState.set(RelayState.current)
                        }
                    }
                    if (complete) {
                        val probe = calibration.number
                        if (probe != null) handleNumberAnswer(callId, probe, GuidedNumber.Answer.CORRECT)
                        else confirmCalibration(callId)
                    }
                }
            }
            "call_resume" -> {
                val held = link.persistentCall && usingNativeCalls && nativeCalls.receiverOwns(callId, receiver) &&
                    nativeCalls.stateOf(callId) == "held"
                if (held) {
                    if (transport?.sendTo(receiver, PhoneData.packet("call_resumed", callId).put("audio", false)) == true &&
                        recoveringCall?.id == callId) recoveringCall = null
                } else if (owner.owns(callId, receiver)) resumeCall(callId, link, message.optString("audio") == "1")
                else sendCallError(callId, "This call is unavailable on this device.", receiver)
            }
            "audio_ready", "audio_paused" -> {
                if (!owner.owns(callId, receiver) || call?.id != callId || relayedCall != callId || audioCall != callId ||
                    !audioPublished || handsetAudioCall == callId || recoveringCall != null) return
                val ready = type == "audio_ready"
                if (audioRouteV2) {
                    if (message.optInt("audio_session") != audioAttempt) return
                    val revision = message.optInt("ready_id")
                    if (ready && revision > lastAudioReadiness) {
                        readyAudioRoute(revision)
                    } else if (ready && !stoppingAudio && receiverHasAudio(callId) &&
                        activationReply.reserve(revision, audioReadiness, audioCommitted)) {
                        // A duplicate readiness message only asks for the lost acknowledgement.
                        val mode = activeAudioRoute ?: return
                        transport?.sendToAudio(PhoneData.packet("audio_active", callId)
                            .put("audio_session", audioAttempt).put("ready_id", revision).put("mode", mode))
                    } else if (!ready && revision > 0 && revision == audioReadiness) {
                        if (audioCommitted && cocRecovery?.call == callId) {
                            restartGatt(callId)
                            return
                        }
                        pauseAudioRoute()
                        awaitAudioRoute(AUDIO_RECEIVER_TIMEOUT_MS)
                    }
                } else if (ready && audioReadiness == 0) {
                    readyAudioRoute(lastAudioReadiness + 1)
                } else if (!ready && audioReadiness != 0) {
                    pauseAudioRoute()
                    awaitAudioRoute(AUDIO_RECEIVER_TIMEOUT_MS)
                }
            }
            "audio_number_digit", "call_dtmf" -> {
                val digit = (message.opt("digit") as? String)?.singleOrNull()
                // Older Receivers send keypad events without a session tag. Consume them
                // only during the explicitly armed call. Never dial an answer on the SIM.
                if (type == "audio_number_digit" || calibration.handlesNumberKeys(callId)) {
                    if (type == "audio_number_digit" && (message.optInt("audio_session") != audioAttempt ||
                            message.optInt("ready_id") != audioReadiness)) return
                    if (digit != null && calibration.guidedNumber && calibration.waitingFor == receiver &&
                        owner.owns(callId, receiver) && callId == audioCall && audioCommitted && !stoppingAudio &&
                        calibrationCallActive(callId) && recoveringCall == null && controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                        val current = callAudio?.numberTest(audioAttempt, audioReadiness) ?: return
                        val answer = calibration.answerNumber(callId, current, digit, SystemClock.elapsedRealtime())
                        handleNumberAnswer(callId, current, answer)
                    }
                    return
                }
                if (digit != null && digit in AudioBridge.DTMF_DIGITS && usingNativeCalls &&
                    controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                    nativeCalls.tone(callId, receiver, digit)
                } else if (owner.owns(callId, receiver) && digit != null && digit in AudioBridge.DTMF_DIGITS &&
                    call?.id == callId && call?.state == "active" && relayedCall == callId &&
                    audioCall == callId && audioCommitted && handsetAudioCall != callId && recoveringCall == null &&
                    controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                    callAudio?.sendDtmf(callId, digit)
                }
            }
            "call_dial" -> dial(callId, receiver, message.opt("address") as? String ?: "", message.opt("sim"))
            "sms_send" -> sendSms(receiver, id, message.opt("address") as? String, message.opt("body") as? String, message.opt("sim"))
            "sms_status" -> sendSmsStatus(receiver, id)
            "sms_read" -> syncSmsRead(link, id, message)
            "sms_delete" -> deleteSms(link, id, message)
            "call_decline_sms" -> declineWithSms(receiver, id, message)
            "sms_schedule", "sms_cancel", "sms_schedule_list" -> handleSmsSchedule(link, type, id, message)
            else -> Log.w("EzcallRelay", "Ignored unsupported request type ${type.take(40).filter { it.isLetterOrDigit() || it == '_' }}")
        }
    }

    private fun collectReceiverReports(done: (List<JSONObject>) -> Unit) {
        val channel = transport ?: return done(emptyList())
        val targets = channel.links().filter { it.diagnosticRole != null }
            .sortedByDescending { it === connectionTestLink }.take(2)
        if (targets.isEmpty() || diagnosticRequest != null) return done(emptyList())
        val id = UUID.randomUUID().toString()
        val finish: () -> Unit = {
            val request = diagnosticRequest
            if (request?.id == id) {
                diagnosticRequest = null
                done(request.reports.toList())
            }
        }
        val request = DiagnosticRequest(id, targets.toMutableSet(), mutableListOf(), finish)
        diagnosticRequest = request
        targets.forEach { link ->
            if (!channel.enqueue(link.id, listOf(PhoneData.packet(DiagnosticReportWire.REQUEST, id)))) {
                request.waiting.remove(link)
            }
        }
        if (request.waiting.isEmpty()) finish() else handler.postDelayed(finish, 4_000)
    }

    @Suppress("DEPRECATION")
    private fun answer(id: String, receiver: String) {
        if (mailbox.active || handsetAudioCall == id) {
            sendCallError(id, "This call is unavailable on this device.", receiver)
            return
        }
        if (usingNativeCalls) {
            if (nativeCalls.answerPending(id, receiver)) return
            if (!controlAllowed(permission.ANSWER_PHONE_CALLS) || !nativeCalls.answer(id, receiver)) {
                sendCallError(id, "The call is no longer ringing.", receiver)
            } else {
                refreshNativeCalls()
                handler.postDelayed({
                    if (nativeCalls.answerPending(id, receiver)) {
                        nativeCalls.release(id, receiver)
                        refreshNativeCalls()
                        sendCallError(id, "Android couldn't answer the call. You can still answer on Android if it's ringing.", receiver)
                    }
                }, 8_000)
            }
            return
        }
        val current = call
        if (current?.id == id && answeringCall == id && owner.owns(id, receiver)) {
            if (recoveringCall?.id == id) recoveringCall = null
            return
        }
        val telecom = getSystemService(TelecomManager::class.java)
        when {
            current == null || current.id != id || current.state != "ringing" ->
                sendCallError(id, "The call is no longer ringing.", receiver)
            !controlAllowed(permission.ANSWER_PHONE_CALLS) -> sendCallError(id, "Allow call control in ezcall on Android.", receiver)
            else -> {
                if (!acquireCall(id, receiver)) return
                relayedCall = id
                answeringCall = id
                publishCall(current)
                Log.i("EzcallRelay", "Answering incoming cellular call through Telecom")
                if (runCatching { telecom.acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY) }.isFailure) {
                    answerFailed(id)
                } else {
                    handler.postDelayed({ if (answeringCall == id) answerFailed(id) }, 8_000)
                }
            }
        }
    }

    private fun answerFailed(id: String) {
        answeringCall = null
        if (relayedCall == id) relayedCall = null
        if (recoveringCall?.id == id) recoveringCall = null
        Log.i("EzcallRelay", "Telecom did not confirm the cellular answer")
        sendCallError(id, "Android couldn't answer the call. You can still answer on Android if it's ringing.")
        releaseCall(id)
        call?.takeIf { it.id == id && it.state == "ringing" && handsetAudioCall != id }?.let { publishCall(it) }
    }

    private fun hangUp(id: String, receiver: String, ringingOnly: Boolean = false) {
        if (handsetAudioCall == id) return
        if (ringingOnly) {
            if (sendEndReceipt(receiver, id)) return
            val state = if (usingNativeCalls) nativeCalls.stateOf(id) else call?.takeIf { it.id == id }?.state
            if (state != "ringing" || !controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                sendCallError(id, "The call is no longer ringing.", receiver)
                return
            }
        }
        if (usingNativeCalls) {
            if (sendEndReceipt(receiver, id)) return
            if (canceledNativeDial?.let { it.dial.id == id && it.receiver == receiver } == true) return
            val dial = pendingDial
            if (owner.owns(id, receiver) && dial?.canCancel(id, call, SystemClock.elapsedRealtime()) == true) {
                canceledNativeDial = CanceledDial(dial, receiver)
                pendingDial = null
                releaseCallSetupWakeLock()
            } else if (controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                if (!nativeCalls.end(id, receiver, ringingOnly)) {
                    sendCallError(id, "This call is unavailable on this device.", receiver)
                }
            }
            return
        }
        endLegacyCall(id, receiver)
    }

    private fun hanoferEndAvailable() = HanoferAudio.matchesDevice() && CallAudio.Setup.enabled(this) &&
        CallAudio.Setup.method(this) == CallAudio.Setup.Method.ROOT && callAudio?.status == CallAudio.Status.TWO_WAY

    @Suppress("DEPRECATION")
    private fun endLegacyCall(id: String, receiver: String) {
        if (endingLegacyCall?.callId == id || sendEndReceipt(receiver, id)) return
        val current = call
        val canManage = owner.owns(id, receiver) || (current?.state == "ringing" && owner.claim == null)
        // shortcut: the platform only exposes the foreground call without the Phone role. Use InCallService for multiple calls.
        if (controlAllowed(permission.ANSWER_PHONE_CALLS) &&
            canManage && ambiguousLegacyCall != id && current != null &&
            current.matchesLegacyForeground(id, legacyCallStates()) && !SenderInCallService.emergency(this, current.address) &&
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                runCatching { getSystemService(TelecomManager::class.java).endCall() }.getOrDefault(false)
            else hanoferEndAvailable() && callAudio?.requestHanoferEnd(current.state == "ringing") == true)) {
            val request = LegacyEnd(id, receiver, SystemClock.elapsedRealtime() + LEGACY_END_RECEIPT_MS)
            endingLegacyCall = request
            handler.postDelayed({
                if (endingLegacyCall === request) {
                    endingLegacyCall = null
                    if (call?.id == id) sendCallError(id, "End this call on Android.", receiver)
                }
            }, 8_000)
        } else {
            sendCallError(id, "End this call on Android.", receiver)
        }
    }

    private fun sendEndReceipt(receiver: String, callId: String? = null): Boolean {
        val now = SystemClock.elapsedRealtime()
        endReceipts.removeAll { it.expiresAt <= now }
        val channel = transport ?: return false
        if (channel.links().none { it.id == receiver && it.supportsEndReceipt }) return false
        var sent = false
        for (receipt in endReceipts.filter { it.matches(receiver, callId, now) }) {
            if (channel.sendTo(receiver, PhoneData.packet("call_end_confirmed", receipt.callId))) sent = true
        }
        return sent
    }

    private fun confirmCellularEnd(id: String, receiver: String) {
        endReceipts.removeAll { it.callId == id && it.receiver == receiver }
        endReceipts.add(LegacyEnd(id, receiver, SystemClock.elapsedRealtime() + LEGACY_END_RECEIPT_MS))
        sendEndReceipt(receiver, id)
    }

    private fun resumeCall(id: String, link: ReceiverLink, wantsAudio: Boolean) {
        val receiver = link.id
        val recovery = recoveringCall
        val tracked = call?.takeIf { it.id == id && it.id == relayedCall && it.canRecoverCallLink }
        val relayed = tracked != null &&
            Feature.CALLS.active(this) && Feature.CONTROL.active(this)
        if (recovery == null && relayed) {
            link.resumeReply(id, SystemClock.elapsedRealtime())?.let { retained ->
                transport?.sendTo(receiver, PhoneData.packet("call_resumed", id).put("audio",
                    retained && wantsAudio && audioCall == id && audioPublished && !stoppingAudio))
            }
            return
        }
        if (recovery?.accepts(id, SystemClock.elapsedRealtime()) != true || !relayed) {
            sendCallError(id, "The call is no longer available on the receiving phone.")
            return
        }
        val channel = transport ?: return
        val media = pinnedMedia?.takeIf { it.first == id }?.second
        val retainedWifi = wantsAudio && channel.supportsLanAudioKeep(receiver) && canKeepWifiAudio(id, receiver)
        val audio = retainedWifi || (wantsAudio && mediaPayloadLimit(channel, media) > 0 &&
            tracked?.state == "active" && audioCall == id && audioPublished &&
            !audioRouteV2 && !channel.supportsAudioRouteV2())
        if (!channel.sendTo(receiver, PhoneData.packet("call_resumed", id).put("audio", audio))) return
        link.acknowledgedResume(id, audio, SystemClock.elapsedRealtime())
        recoveringCall = null
        Log.i("EzcallRelay", "Bluetooth call recovered; retained audio=$audio")
        if (retainedWifi) {
            channel.selectMedia(CallMedia.WIFI)
            channel.setAudioActive(true)
            publishAudioLanOffer()
        }
        else if (audio) awaitAudioRoute(AUDIO_RECEIVER_TIMEOUT_MS)
        else if (tracked?.state == "active") {
            audioRetryBudget.reset()
            if (audioCall == null) startAudio(id)
            else stopAudio(restart = true, retryDelayMs = 0)
        }
    }

    private fun dial(id: String, receiver: String, address: String, requestedSim: Any?) {
        val number = dialable(address)
        val waiting = pendingDial?.takeIf { SystemClock.elapsedRealtime() < it.deadline }
        when {
            number == null || SenderInCallService.emergency(this, number) -> sendCallError(id, "That number can't be dialed.", receiver)
            UssdMenu.dialsCode(number) ||
                UssdMenu.dialsCode(android.telephony.PhoneNumberUtils.extractNetworkPortion(number).orEmpty()) ->
                sendCallError(id, "Use Carrier code (USSD) in Phone Tools to send this code.", receiver)
            call != null || usingNativeCalls && nativeCalls.busy() || waiting != null ||
                canceledNativeDial != null -> sendCallError(id, "Finish the current call on Android first.", receiver)
            !controlAllowed(permission.CALL_PHONE) -> sendCallError(id, "Allow call control in ezcall on Android.", receiver)
            else -> {
                val (sim, extras) = runCatching {
                    val sender = SenderSim(this)
                    val sim = sender.resolve(requestedSim, calls = true)
                    sim to Bundle().apply {
                        if (usingNativeCalls) putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS,
                            Bundle().apply { putString(SenderCallControls.DIAL_ID, id) })
                        sim?.let {
                            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, checkNotNull(sender.callAccount(it)))
                        }
                    }
                }.getOrElse {
                    return sendCallError(id, "Choose an available SIM, or set the default calling SIM in Android Settings.", receiver)
                }
                pendingDial?.let { releaseCall(it.id) }
                if (!acquireCall(id, receiver)) return
                // Telecom and the audio component can finish setting up after the BLE request returns.
                callSetupWakeLock.acquire(DIAL_TIMEOUT_MS)
                val pending = Dial(id, number, SystemClock.elapsedRealtime() + DIAL_TIMEOUT_MS, sim)
                pendingDial = pending
                val placed = runCatching {
                    getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", number, null), extras)
                }.isSuccess
                if (!placed) {
                    pendingDial = null
                    releaseCallSetupWakeLock()
                    sendCallError(id, "Android couldn't place the call.", receiver)
                    releaseCall(id)
                } else {
                    prepareCallConnection(receiver)
                    prepareCallWifi(id, receiver, outgoing = true)
                    handler.postDelayed({
                        if (pendingDial === pending) {
                            pendingDial = null
                            releaseCallSetupWakeLock()
                            sendCallError(id, "Android couldn't place the call.", receiver)
                            releaseCall(id)
                        } else if (canceledNativeDial?.dial === pending) {
                            refreshNativeCalls()
                        }
                    }, DIAL_TIMEOUT_MS)
                }
            }
        }
    }

    private fun controlAllowed(name: String) =
        Feature.CALLS.active(this) && Feature.CONTROL.active(this) && hasPermission(name)

    private fun advertisedAudioMode(receiver: String): CallAudio.Status {
        val status = callAudio?.status?.takeIf { CallAudio.Setup.enabled(this) } ?: CallAudio.Status.NONE
        // Some phones expose telephony TX only in a live call. Scope the offer to the selected peer.
        if (status == CallAudio.Status.LISTEN && supportsPstnCallAudio() &&
            (calibration.offersTestTo(receiver) || UplinkHealth.calibration(this, receiver) != null)) {
            return CallAudio.Status.TWO_WAY
        }
        return status
    }

    private fun refreshTestOffer() {
        if (callAudio?.status == CallAudio.Status.LISTEN) sendCapabilities()
    }

    private fun sendCallError(id: String, message: String, receiver: String? = owner.claim?.takeIf { it.call == id }?.receiver) {
        transport?.sendTo(receiver, PhoneData.packet("call_error", id).put("message", message))
    }

    private fun handleSmsSchedule(link: ReceiverLink, type: String, id: String, message: JSONObject) {
        val allowed = Feature.SEND_SMS.active(this)
        if (allowed) scheduleWatching.add(link)
        val ok = allowed && runCatching {
            when (type) {
                "sms_schedule" -> {
                    val number = (message.opt("address") as? String)?.let(::smsAddress) ?: return@runCatching false
                    val text = (message.opt("body") as? String)?.takeIf(Wire::validSmsBody) ?: return@runCatching false
                    smsOutbox.schedule(link.id, id, number, text, message.optLong("at"), message.opt("sim"))
                }
                "sms_cancel" -> smsOutbox.cancel(link.id, message.optString("schedule"))
                else -> true
            }
        }.getOrDefault(false)
        val packet = PhoneData.packet("sms_schedule_result", id).put("ok", ok)
        if (allowed) runCatching { smsOutbox.list(link.id) }
            .onSuccess { packet.put("items", it) }
            .onFailure { if (type == "sms_schedule_list") packet.put("ok", false) }
        transport?.sendTo(link.id, packet)
    }

    private fun declineWithSms(receiver: String, request: String, message: JSONObject) {
        if (declineReply?.let { it.receiver == receiver && it.request == request } == true ||
            outgoingSms?.matches(receiver, request) == true || smsResults[receiver]?.get(request) != null ||
            runCatching { smsOutbox.receipt(receiver, request) != null }.getOrDefault(true)) {
            sendSmsStatus(receiver, request)
            return
        }
        val callID = message.optString("call").lowercase(java.util.Locale.ROOT)
        val body = (message.opt("body") as? String)?.takeIf(Wire::validSmsBody)
        if (!controlAllowed(permission.ANSWER_PHONE_CALLS) || !Feature.CALLER.active(this) ||
            !Feature.SEND_SMS.active(this) || body == null || outgoingSms != null || declineReply != null) {
            completeSms(receiver, request, "Android could not decline the call with an SMS.")
            return
        }
        val destination = nativeCalls.ringingDestination(callID).takeIf { usingNativeCalls }
        val number = destination?.number?.let(::smsAddress)
        val sims = SenderSim(this)
        val subscription = destination?.subscription ?: sims.routes.lines.singleOrNull()?.id
        if (destination == null || number == null || subscription == null ||
            !runCatching { smsManager(sims.resolve(subscription, calls = false)).divideMessage(body).size in 1..8 }
                .getOrDefault(false)) {
            completeSms(receiver, request, "Android could not identify the caller or their SIM, or the message is too long.")
            return
        }
        val pending = DeclineReply(receiver, request, callID, destination.native, number, body, subscription)
        declineReply = pending
        if (!nativeCalls.decline(callID, receiver)) {
            declineReply = null
            completeSms(receiver, request, "The call is no longer available to decline with an SMS.")
            return
        }
        handler.postDelayed({
            if (declineReply !== pending) return@postDelayed
            declineReply = null
            nativeCalls.release(callID, receiver)
            completeSms(receiver, request, "Android could not confirm the call was declined. No reply was sent.")
            refreshNativeCalls()
        }, 6_000)
    }

    private fun confirmedDecline(): String? {
        val pending = declineReply ?: return null
        val state = pending.native.stateCompat
        if (state == android.telecom.Call.STATE_RINGING || state == android.telecom.Call.STATE_DISCONNECTING) return null
        declineReply = null
        nativeCalls.release(pending.callID, pending.receiver)
        val rejected = state == android.telecom.Call.STATE_DISCONNECTED &&
            pending.native.details.disconnectCause.code == android.telecom.DisconnectCause.REJECTED
        if (rejected && usingNativeCalls && Feature.CALLER.active(this) && Feature.SEND_SMS.active(this) &&
            pairings.records().any { it.id == pending.receiver }) {
            sendSms(pending.receiver, pending.request, pending.number, pending.body, pending.sim)
        } else {
            completeSms(pending.receiver, pending.request, "Android could not confirm the call was declined. No reply was sent.")
        }
        return pending.callID.takeIf { rejected }
    }

    private fun sendSms(receiver: String, id: String, address: String?, body: String?, requestedSim: Any?) {
        if (outgoingSms?.matches(receiver, id) == true || smsResults[receiver]?.get(id) != null ||
            runCatching { smsOutbox.receipt(receiver, id) != null }.getOrDefault(true))
            return sendSmsStatus(receiver, id)
        val number = address?.let(::smsAddress)
        val text = body?.takeIf(Wire::validSmsBody)
        when {
            !Feature.SEND_SMS.active(this) ->
                completeSms(receiver, id, "Allow Send SMS from the receiving phone in ezcall on Android.")
            number == null || text == null ->
                completeSms(receiver, id, "Enter a phone number and a shorter message.")
            outgoingSms != null ->
                completeSms(receiver, id, "Wait for Android to finish sending the previous SMS.")
            else -> {
                val manager = runCatching { smsManager(SenderSim(this).resolve(requestedSim, calls = false)) }
                    .getOrElse { return completeSms(receiver, id, SIM_UNAVAILABLE) }
                val parts = runCatching { manager.divideMessage(text) }.getOrNull()
                if (parts == null || parts.size !in 1..8) {
                    completeSms(receiver, id, "This SMS is too long to send.")
                    return
                }
                if (!runCatching { smsOutbox.reserve(receiver, id) }.getOrDefault(false)) {
                    return sendSmsStatus(receiver, id)
                }
                val sending = OutgoingSms(receiver, id, UUID.randomUUID().toString(), SmsParts.waiting(parts.size), number, body)
                val callbacks = arrayListOf<PendingIntent>()
                val reports = arrayListOf<PendingIntent>()
                deliveries[sending.token] = Delivery(receiver, id, SmsParts.waiting(parts.size))
                if (deliveries.size > 64) deliveries.remove(deliveries.keys.first())
                outgoingSms = sending
                val sent = runCatching {
                    for (part in parts.indices) {
                        val intent = Intent(ACTION_SMS_SENT).setPackage(packageName)
                            .setData(Uri.parse("xcall-sms://sent/${sending.token}/$part"))
                        // Allow the platform to return the exact SMS provider URI in its result.
                        val flags = PendingIntent.FLAG_ONE_SHOT or
                            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                        callbacks += PendingIntent.getBroadcast(this, 0, intent, flags)
                        val report = Intent(ACTION_SMS_DELIVERED).setPackage(packageName)
                            .setData(Uri.parse("xcall-sms://delivery/${sending.token}/$part"))
                        // Temporary network reports may precede the final status.
                        reports += PendingIntent.getBroadcast(this, 0, report, flags and PendingIntent.FLAG_ONE_SHOT.inv())
                    }
                    manager.sendMultipartTextMessage(number, null, parts, callbacks, reports)
                }.isSuccess
                if (!sent) {
                    outgoingSms = null
                    callbacks.forEach(PendingIntent::cancel)
                    reports.forEach(PendingIntent::cancel)
                    deliveries.remove(sending.token)
                    completeSms(receiver, id, "Android could not send the SMS. Check the SIM and permissions.")
                    return
                }
                handler.postDelayed({
                    if (outgoingSms !== sending || sending.confirming) return@postDelayed
                    outgoingSms = null
                    callbacks.forEach(PendingIntent::cancel)
                    reports.forEach(PendingIntent::cancel)
                    deliveries.remove(sending.token)
                    completeSms(receiver, id, "Android could not confirm the SMS. Check Android before retrying.")
                }, 30_000)
            }
        }
    }

    private fun completeSms(receiver: String, id: String, error: String?, messageID: String? = null) {
        if (error == null) runCatching { smsOutbox.confirm(receiver, id, messageID) }
        if (pairings.records().none { it.id == receiver }) return
        smsResults.getOrPut(receiver, ::SmsSendReceipts).record(id, error, messageID)
        sendSmsResult(receiver, id, error, messageID)
    }

    private fun sendSmsStatus(receiver: String, id: String) {
        smsResults[receiver]?.get(id)?.let { return sendSmsResult(receiver, id, it.error, it.messageID) }
        val pending = outgoingSms?.matches(receiver, id) == true ||
            declineReply?.let { it.receiver == receiver && it.request == id } == true
        if (!pending) {
            val receipt = runCatching { smsOutbox.receipt(receiver, id) }.getOrElse {
                return sendSmsResult(receiver, id, "Android could not confirm the SMS. Check Android before retrying.")
            }
            if (receipt != null) {
                return sendSmsResult(receiver, id,
                    if (receipt.state == "sent") null else "Android could not confirm the SMS. Check Android before retrying.",
                    receipt.messageID)
            }
        }
        transport?.sendTo(receiver, PhoneData.packet("sms_status", id)
            .put("state", if (pending) "pending" else "unknown"))
    }

    private fun sendSmsResult(receiver: String, id: String, error: String?, messageID: String? = null) {
        val packet = PhoneData.packet("sms_result", id).put("sent", error == null)
        if (error != null) packet.put("message", error)
        else if (readableData().first) packet.put("message_id", messageID)
        transport?.sendTo(receiver, packet)
    }

    private fun startAudio(id: String) {
        val audio = callAudio ?: return
        if (audioRetry?.callId == id || !receiverHasAudio(id)) return
        clearAudioRetry()
        if (!supportsPstnCallAudio() || !CallAudio.Setup.enabled(this)) {
            transport?.sendToAudio(PhoneData.packet("audio_stop", id).put("message", HANDSET_AUDIO_MESSAGE))
            return
        }
        if (recoveringCall != null) {
            if (recoveringCall?.id == id && silentRecoveryCall != id && !audioCommitted) pauseAudioRoute(id)
            return
        }
        val channel = transport ?: return
        if (audioCall == id || usingNativeCalls && audioCall != null) return
        if (!audioRetryBudget.start(id)) return
        val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
        val peer = channel.audioLink()?.takeIf { owner.owns(id, it.id) }
        val configured = peer?.let { UplinkHealth.mediaPreference(this, it.id) } ?: CallAudio.Setup.mediaPreference(this)
        if (configured.usesCoC || calibration.phase == CallAudioCalibration.Phase.WAITING) channel.offerCoC()
        if (peer != null && calibration.accepts(peer.id, call?.let { !it.fromReceiver && it.direction != "out" } == true) &&
            calibrationCallActive(id)) {
            val paths = if (channel.internetAudio()) listOf(CallMedia.GATT) else listOfNotNull(
                CallMedia.COC.takeIf { channel.coCReady() },
                CallMedia.GATT.takeIf { mediaPayloadLimit(channel, it) > 0 },
                CallMedia.WIFI.takeIf { wifiMediaSupported(channel) }
            )
            val candidates = if (channel.supportsAudioRouteV2()) CallAudioCalibration.candidates(
                firmware.calibrationPaths(configured, paths, calibration.liveConversation, calibration.guidedNumber),
                normalFirst = CallAudio.Setup.normalCallMode(this) ||
                    UplinkHealth.preferredAutomaticRouteIsNormal(this, peer.id) != false,
                redirect = supportsHandsetAudioIsolation() && !firmware.automaticNormalOnly,
                compareModesPerTransport = firmware.compareCalibrationModesPerTransport
            ) else emptyList()
            calibration.bind(id, candidates, samsungRecorder = Samsung13Recorder.selected(this),
                samsungRedirect = Samsung13Recorder.selected(this) && !CallAudio.Setup.normalCallMode(this),
                testPorts = supportsHandsetAudioIsolation(), internet = channel.internetAudio(),
                prioritizeTx = firmware.prioritizeTx, deferRedirect = firmware.deferRedirect,
                earlyRx = firmware == SenderFirmware.XIAOMI_MI_10T_PRO_AUDIO,
                android13Tx = firmware.supportsAndroid13Tx(Build.VERSION.SDK_INT),
                liveCallSource = firmware.supportsPath(SimPath.CALL_RX, Build.VERSION.SDK_INT),
                autoMinimum = Build.VERSION.SDK_INT >= 33,
                redmiTx = firmware == SenderFirmware.REDMI_OCEAN_AUDIO && firmware.supportsPath(SimPath.TX_16, Build.VERSION.SDK_INT),
                android15Tx = firmware.supportsRateTrials(Build.VERSION.SDK_INT))
            if (!calibration.running) {
                refreshTestOffer()
                stopReceiverAudio(id)
                RelayState.set(RelayState.current)
                return
            }
            if (calibration.guidedNumber) handler.postDelayed({
                if (!stopped && calibration.guidedNumber && calibration.running && calibration.callId == id &&
                    calibration.waitingFor == peer.id && owner.owns(id, peer.id)) {
                    endCalibrationReport()
                    calibration.fail(id)
                    audioRetryBudget.stop(id)
                    stopAudio(reason = getString(R.string.s_calibration_failed))
                    refreshTestOffer()
                    RelayState.set(RelayState.current)
                }
            }, GuidedNumber.CALL_LIMIT_MS)
            if (calibration.digital) handler.postDelayed({
                if (!stopped && calibration.digital && calibration.running && calibration.callId == id &&
                    calibration.waitingFor == peer.id && owner.owns(id, peer.id)) {
                    calibration.fail(id)
                    audioRetryBudget.stop(id)
                    stopAudio(reason = getString(R.string.s_digital_failed))
                    finishDigitalCall(id, peer.id)
                    refreshTestOffer()
                    RelayState.set(RelayState.current)
                }
            }, DigitalCalibration.CALL_LIMIT_MS)
            RelayState.set(RelayState.current)
        }
        var testing = calibration.callId == id
        if (testing) {
            if (peer == null || peer.id != calibration.waitingFor) {
                calibration.fail(id)
                refreshTestOffer()
                stopReceiverAudio(id)
                return
            }
            while (calibration.route?.let { mediaPayloadLimit(channel, it.media) == 0 } == true) calibration.advance()
            if (calibration.route == null && calibration.hasWinner) {
                // Only a speech comparison may reopen the winner as an ordinary relay.
                val backup = calibration.backup()
                val winner = checkNotNull(calibration.confirm())
                val internalOnly = calibration.phase == CallAudioCalibration.Phase.INTERNAL
                if (!internalOnly) {
                    UplinkHealth.saveCalibration(this, peer.id, winner, backup)
                    UplinkHealth.save(this, AudioBridge.CHECK_REACHED,
                        if (winner.normal) AudioBridge.MODE_IN_CALL else AudioBridge.MODE_REDIRECT)
                }
                if (calibration.tonesOnly) {
                    // A tone-only session must never reopen live microphone audio.
                    audioRetryBudget.stop(id)
                    sendAudioState(id, getString(if (internalOnly) R.string.s_digital_local else R.string.s_calibration_passed))
                    finishDigitalCall(id, peer.id)
                    refreshTestOffer()
                    RelayState.set(RelayState.current)
                    return
                }
                completingCalibration = id
                testing = false
                refreshTestOffer()
                RelayState.set(RelayState.current)
            } else if (!calibration.running) {
                refreshTestOffer()
                finishDigitalCall(id, peer.id)
                stopReceiverAudio(id)
                RelayState.set(RelayState.current)
                return
            }
        }
        val fixed = if (testing) calibration.route else peer?.let { UplinkHealth.calibration(this, it.id) }
        val currentPin = pinnedMedia?.takeIf { it.first == id }?.second
        val preference = if (testing || channel.internetAudio()) configured else
            CoCGattRecovery.attemptPreference(configured, fixed, currentPin, mediaPayloadLimit(channel, fixed?.media) > 0, firmware)
        val probing = wifiPreparations[peer]?.call == id
        val recoveringBluetooth = bluetoothDroppedCall == id
        val bluetoothReady = channel.coCReady() || mediaPayloadLimit(channel, CallMedia.GATT) > 0
        val keepBluetooth = bluetoothReady && preference == CallMediaPreference.HYBRID &&
            firmware.sharesBluetoothMinimum(fixed, channel.internetAudio(), testing)
        val useWifi = !keepBluetooth && CoCGattRecovery.switchesToWifi(preference, id, bluetoothDroppedCall, wifiFallbackCall,
            peer?.id in wifiProvenReceivers, wifiMediaSupported(channel), probing, bluetoothReady)
        val pinned = currentPin?.takeUnless { useWifi }
        if (useWifi) Log.i("EzcallRelay", "Starting call audio on Wi-Fi")
        else if (recoveringBluetooth) Log.i("EzcallRelay", "Wi-Fi audio skipped: preference=$preference " +
            "bluetoothReady=$bluetoothReady wifiFailed=${wifiFallbackCall == id}")
        val allowHybridRecovery = peer != null && channel.supportsAudioRouteV2() && canRetryAudio(id)
        // A Wi-Fi switch picks Wi-Fi directly; the ring-time preparation would hold an incoming call on Bluetooth.
        // Reopen the winner on its tested transport before resuming ordinary hybrid routing.
        val reopening = completingCalibration == id && fixed != null && preference == CallMediaPreference.HYBRID &&
            mediaPayloadLimit(channel, fixed.media) > 0 && !recoveringBluetooth && wifiFallbackCall != id
        val prepareWifi = !testing && !reopening && !useWifi && pinned == null && fixed?.method?.reduced != true &&
            preference == CallMediaPreference.HYBRID && peer != null && channel.supportsLanAudioPrepare(peer.id) &&
            (call?.let { it.id == id && it.direction == "in" } == true || probing)
        val preferGatt = !testing && !reopening && pinned == null && !useWifi && peer != null &&
            preference == CallMediaPreference.HYBRID && fixed?.media != CallMedia.WIFI &&
            fixed?.method?.reduced != true && (fixed == null || fixed.sim == SimPath.SYSTEM) &&
            UplinkHealth.preferGatt(this, peer.id)
        // WebRTC carries the same Opus framing as GATT, independent of local route preferences.
        fun selectMedia() = if (channel.internetAudio()) CallMedia.GATT else fixed?.media?.takeIf { testing || reopening } ?: CoCGattRecovery.selectForAttempt(preference, pinned, channel.coCReady(),
            mediaPayloadLimit(channel, CallMedia.GATT), wifiMediaSupported(channel), allowHybridRecovery,
            preferred = CallMedia.WIFI.takeIf { useWifi } ?: CallMedia.GATT.takeIf { preferGatt } ?: fixed?.media?.takeUnless {
                it == CallMedia.WIFI && (wifiFallbackCall == id || recoveringBluetooth)
            },
            prepareWifi = prepareWifi, wifiReady = prepareWifi && wifiFallbackCall != id && preparedWifi(id, peer) != null)
        val media = selectMedia()
        val payloadLimit = mediaPayloadLimit(channel, media)
        if (media == null || payloadLimit == 0) {
            pauseAudioRoute(id)
            if (canRetryAudio(id)) {
                if (audioRetryBudget.reserve(id)) {
                    sendAudioState(id, retrying = true)
                    scheduleAudioRetry(id, mediaReady = { mediaPayloadLimit(channel, selectMedia()) > 0 })
                } else stopReceiverAudio(id, unavailableMedia(media, preference))
            }
            return
        }
        // Proof can arrive while the cellular streams open. Never wait for it or change a pinned retry.
        tryPreparedWifi = prepareWifi && wifiFallbackCall != id && probing
        if (pinned == CallMedia.COC && media == CallMedia.GATT && peer != null) {
            recordGattRecovery(id, peer)
            handoverEvent("restart")
        }
        pinnedMedia = id to media
        channel.selectMedia(media)
        val isolationSupported = supportsHandsetAudioIsolation()
        val normalRequested = CallAudio.Setup.normalCallMode(this)
        val manualMode = if (testing) null else peer?.let { UplinkHealth.overrides(this, it.id).mode }
        val savedSamsung = !testing && !normalRequested && manualMode == null && !channel.internetAudio() &&
            Samsung13Recorder.savedRedirect(fixed, media) && Samsung13Recorder.selected(this)
        val normalOnly = !isolationSupported || (normalRequested && manualMode == null)
        val learnedNormal = UplinkHealth.preferredAutomaticRouteIsNormal(this, peer?.id)
        callSetupWakeLock.acquire(AUDIO_SETUP_TIMEOUT_MS)
        directLanAudio.invalidate()
        audioCall = id
        audioAttempt++
        audioRouteV2 = channel.supportsAudioRouteV2()
        audioReadiness = 0
        lastAudioReadiness = 0
        audioCommitted = false
        audioPublished = false
        val plan = routePlan?.takeIf { it.callId == id } ?:
            (fixed?.takeIf { testing || savedSamsung }?.let { CallAudioRoute(id, it.normal, canSwitch = false, canRemember = false) } ?:
                CallAudioRoute.initial(id, normalOnly,
                    Build.MODEL, Build.VERSION.INCREMENTAL, learnedNormal,
                    calibratedNormal = fixed?.normal,
                    manualNormal = manualMode?.let { it == CallAudioMode.NORMAL })).also {
                routePlan = it
                RelayState.lastAudioDelivery = null
                RelayState.lastUplinkReception = null
                RelayState.lastAudioSetup = null
            }
        val actualTransport = ConnectionJournal.audioTransport(media, channel.internetAudio())
        Log.i("EzcallRelay", "Opening ${if (plan.normal) "Normal" else "Redirect"} SIM audio over $actualTransport")
        clearAudioPathEvidence()
        activeAudioRoute = null
        val selection = when {
            testing -> "calibration"
            savedSamsung -> "saved_calibration"
            !isolationSupported -> "platform_normal"
            manualMode == CallAudioMode.REDIRECT -> "manual_redirect"
            normalRequested || manualMode == CallAudioMode.NORMAL -> "manual_normal"
            firmware.automaticNormalOnly -> "firmware_normal"
            plan.usingBackup || plan.useSystem || (!plan.canSwitch && plan.canRemember) -> "fallback"
            fixed != null -> "saved_calibration"
            learnedNormal != null -> "learned"
            else -> "automatic"
        }
        val direction = call?.takeIf { it.id == id }?.let { if (it.fromReceiver) "out" else it.direction }
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_ATTEMPT,
            "route=${if (plan.normal) "normal" else "redirect"}, guided=${testing && !calibration.liveConversation}, attempt=$audioAttempt" +
                ", selection=$selection" + (direction?.let { ", call_dir=$it" } ?: ""))
        calibrationDiagnosticId = if (testing) UUID.randomUUID().toString() else null
        calibrationDiagnosticId?.let { diagnosticId ->
            recordCalibration("started")
            peer?.takeIf { it.diagnosticRole != null }?.let {
                channel.sendTo(it.id, PhoneData.packet(DiagnosticReportWire.AUDIO_PROBE, diagnosticId))
            }
        }
        // Reserve the BLE indication slot for call setup while the component opens the SIM route.
        channel.setAudioActive(true)
        awaitAudioRoute(AUDIO_SETUP_TIMEOUT_MS)
        // Check the same offer again on the codec thread after opening the SIM streams.
        // Never delay Bluetooth for a probe. A verified late path needs the shared system codec.
        val preparation = wifiPreparations[peer]?.takeIf { tryPreparedWifi && it.call == id }
        // The acoustic test uses regular media on the Receiver. Keep the guided speech codec unchanged.
        val directOpus = NativeCallOpus.preferred(media, channel.supportsLibOpusDownlink(),
            guided = testing && !calibration.tonesOnly && !calibration.liveConversation)
        val pairedDownlink = !directOpus && channel.supportsAudioPairs() && firmware.allowsPairedDownlink(media)
        val selected = if (plan.usingBackup) {
            if (fixed != null && peer != null && !testing) UplinkHealth.backup(this, peer.id, fixed) else null
        } else fixed
        val method = plan.handsetMethod(firmware, selected, media, channel.internetAudio(), testing)
        activeSimPath = if (plan.useSystem) SimPath.SYSTEM else selected?.simFor(plan.normal, media) ?: SimPath.SYSTEM
        val isolate = isolationSupported || firmware.supportsAndroid13Tx(Build.VERSION.SDK_INT) ||
            fixed != null && fixed.method != HandsetMethod.DEFAULT
        if (isolate) silentRecoveryCall = id
        audio.begin(id, audioAttempt, payloadLimit, media, supportsPairs = pairedDownlink,
            normal = plan.normal, lanPcm = media == CallMedia.WIFI && !tryPreparedWifi && channel.supportsLanPcm(),
            calibration = testing, acoustic = testing && calibration.acoustic, digital = testing && calibration.digital,
            guidedCall = if (testing) calibration.guidedCall else null,
            micTrial = testing && calibration.micTrial && peer != null && calibration.waitingFor == peer.id,
            isolateHandset = isolate, method = method,
            allowMinimumGatt = keepBluetooth && plan.normal && !plan.usingBackup && !plan.useSystem,
            sim = activeSimPath, monitorRate = !testing && manualMode == null && plan.canSwitch && plan.canRemember,
            directOpus = directOpus, preparedWifiReady = { preparation?.path?.ready() == true })
        startVisible(RelayState.current.connected)
    }

    private fun wifiMediaSupported(channel: Peripheral) =
        channel.supportsPinnedMedia() && channel.supportsAudioRouteV2() && channel.supportsLanAudio()

    private fun mediaPayloadLimit(channel: Peripheral?, media: CallMedia?) = when {
        channel == null -> 0
        media == CallMedia.COC && channel.coCReady() -> BleAudioChannel.PAYLOAD_LIMIT
        media == CallMedia.WIFI && wifiMediaSupported(channel) -> BleAudioChannel.PAYLOAD_LIMIT
        media == CallMedia.GATT && channel.audioReady() -> channel.audioPayloadLimit()
        else -> 0
    }

    internal class CoCGattRecovery(val call: String, val peer: ReceiverLink, private val sourceAttempt: Int,
                                   val deadline: Long) {
        private var pendingRevision = 0

        fun requestLive(revision: Int, capable: Boolean, payload: Int, required: Int): Boolean {
            if (!capable || revision <= 0 || required <= 0 || payload < required) return false
            pendingRevision = revision
            return true
        }

        fun waitingOn(link: ReceiverLink?, attempt: Int, revision: Int) =
            pendingRevision > 0 && pendingRevision == revision && link === peer && attempt == sourceAttempt

        fun accepts(link: ReceiverLink, attempt: Int, revision: Int, session: Int, ready: Int, now: Long) =
            waitingOn(link, attempt, revision) && ready == revision && session == attempt &&
                now < deadline - COC_RECOVERY_TIMEOUT_MS + GATT_ACK_MS

        fun invalidatesFallback(disconnected: ReceiverLink, pin: Pair<String, CallMedia>?) =
            peer === disconnected && pin == (call to CallMedia.GATT)

        enum class AfterStop { TRY_GATT, HANDSET, CALL_LINK }

        fun canStart(peer: ReceiverLink?, stoppedAttempt: Int, now: Long) =
            peer === this.peer && stoppedAttempt == sourceAttempt && now < deadline

        fun afterStop(peer: ReceiverLink?, ownerMatches: Boolean, stoppedAttempt: Int, now: Long, eligible: Boolean) = when {
            peer !== this.peer || !ownerMatches -> AfterStop.CALL_LINK
            eligible && canStart(peer, stoppedAttempt, now) -> AfterStop.TRY_GATT
            else -> AfterStop.HANDSET
        }

        companion object {
            // A direct SIM port is valid only on its tested transport. Apply the choice before
            // both Wi-Fi history and late LAN preparation, without changing the saved preference.
            fun attemptPreference(configured: CallMediaPreference, saved: CallAudioCalibration.Route?,
                                  pinned: CallMedia?, available: Boolean,
                                  firmware: SenderFirmware = SenderFirmware.STANDARD): CallMediaPreference {
                // Both LAN offers timed out on this A25. Its verified CoC route used system SIM ports.
                val keepSystem = firmware == SenderFirmware.GALAXY_A25_AUDIO &&
                    saved?.normal == true && saved.media == CallMedia.COC
                if (configured != CallMediaPreference.HYBRID || saved == null || !available ||
                    (saved.sim == SimPath.SYSTEM && !keepSystem) || saved.media == CallMedia.WIFI ||
                    (pinned != null && pinned != saved.media)) return configured
                return CallMediaPreference.only(saved.media)
            }

            // A live Wi-Fi session is retained in resumeCall. On a cold restart, don't spend the
            // verification window on a new LAN socket when a working Bluetooth channel is already bound.
            fun switchesToWifi(preference: CallMediaPreference, call: String, droppedCall: String?,
                               fallbackCall: String?, proven: Boolean, wifi: Boolean, probing: Boolean = false,
                               bluetoothReady: Boolean = false): Boolean {
                if (preference != CallMediaPreference.HYBRID || !wifi || fallbackCall == call) return false
                return if (droppedCall == call) !bluetoothReady else proven && !probing
            }

            fun allowed(preference: CallMediaPreference, gattPayloadLimit: Int, sessionAware: Boolean) =
                preference == CallMediaPreference.HYBRID && gattPayloadLimit > 0 && sessionAware

            fun selectForAttempt(preference: CallMediaPreference, pinned: CallMedia?, coc: Boolean,
                                 gattPayloadLimit: Int, wifi: Boolean, allowHybridRecovery: Boolean,
                                 preferred: CallMedia? = null, prepareWifi: Boolean = false, wifiReady: Boolean = false): CallMedia? {
                if (prepareWifi && preference == CallMediaPreference.HYBRID && pinned != CallMedia.COC) {
                    // Proven Wi-Fi audio survives Bluetooth reconnects; Bluetooth audio restarts after every link drop.
                    if (wifi && wifiReady) return CallMedia.WIFI
                    val bluetooth = preferred?.takeIf {
                        it != CallMedia.WIFI && CallMediaPreference.only(it).select(coc, gattPayloadLimit > 0, false) != null
                    } ?: preference.select(coc, gattPayloadLimit > 0, false, pinned?.takeIf { it == CallMedia.GATT })
                    return bluetooth ?: CallMedia.WIFI.takeIf { wifi && wifiReady }
                }
                if (pinned == CallMedia.COC && !coc && allowed(preference, gattPayloadLimit, allowHybridRecovery)) {
                    return CallMedia.GATT
                }
                val compatiblePin = when (preference) {
                    CallMediaPreference.HYBRID -> pinned?.takeUnless { it == CallMedia.WIFI && preferred != CallMedia.WIFI }
                    else -> pinned?.takeIf { it == preference.fixed }
                }
                val usablePreferred = if (preference == CallMediaPreference.HYBRID) preferred?.takeIf {
                    CallMediaPreference.only(it).select(coc, gattPayloadLimit > 0, wifi) != null
                } else null
                return preference.select(coc, gattPayloadLimit > 0, wifi, compatiblePin ?: usablePreferred)
            }
        }
    }

    private fun coCLost(peer: ReceiverLink) {
        val channel = transport ?: return
        if (channel.audioLink() !== peer || recoveringCall != null) return
        val id = audioCall ?: return
        if (stoppingAudio || !owner.owns(id, peer.id) || pinnedMedia != (id to CallMedia.COC)) return
        val reason = getString(R.string.s_audio_coc_unavailable)
        if (calibration.running && calibration.callId == id) {
            stopAudio(reason = reason)
            return
        }
        if (!receiverHasAudio(id)) return
        val preference = UplinkHealth.mediaPreference(this, peer.id)
        val payload = mediaPayloadLimit(channel, CallMedia.GATT)
        if (canRetryAudio(id) && CoCGattRecovery.allowed(preference, payload, sessionAware = audioRouteV2)) {
            val recovery = recordGattRecovery(id, peer)
            pinnedMedia = id to CallMedia.GATT
            // Only the packet carrier changes. Keep the seal, codec, SIM streams and isolation watchdog running.
            val required = callAudio?.gattSwitchPayload(audioAttempt, audioReadiness) ?: 0
            if (recovery.requestLive(audioReadiness, audioPublished && audioCommitted && channel.supportsLiveGatt(), payload, required) &&
                channel.sendToAudio(PhoneData.packet(BleAudioChannel.SWITCH_REQUEST, id)
                    .put("audio_session", audioAttempt).put("ready_id", audioReadiness))) {
                channel.selectMedia(CallMedia.GATT)
                clearAudioPathEvidence()
                learningRoute = null
                liveHealth?.transportChanged(SystemClock.elapsedRealtime())
                handoverEvent("requested")
                handler.postDelayed({
                    if (cocRecovery === recovery && !stoppingAudio && audioCall == id && receiverHasAudio(id) &&
                        recovery.waitingOn(transport?.audioLink(), audioAttempt, audioReadiness)) {
                        restartGatt(id)
                    }
                }, GATT_ACK_MS)
            } else restartGatt(id)
            return
        }
        pauseAudioRoute(id)
        if (preference == CallMediaPreference.COC && canRetryAudio(id)) {
            stopAudio(restart = true, reason = reason)
        } else {
            audioRetryBudget.stop(id)
            stopAudio(reason = reason)
        }
    }

    private fun restartGatt(id: String) {
        handoverEvent("restart")
        pauseAudioRoute(id)
        stopAudio()
    }

    private fun recordGattRecovery(id: String, peer: ReceiverLink): CoCGattRecovery =
        CoCGattRecovery(id, peer, audioAttempt, SystemClock.elapsedRealtime() + COC_RECOVERY_TIMEOUT_MS)
            .also { cocRecovery = it }

    private fun handoverEvent(stage: String) {
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_TRANSPORT,
            "path=bluetooth, media=gatt, fallback=true, handover=$stage, attempt=$audioAttempt")
    }

    private fun verifyGattLater(recovery: CoCGattRecovery) {
        val health = liveHealth ?: return
        val since = SystemClock.elapsedRealtime()
        handler.postDelayed({
            val id = recovery.call
            if (liveHealth !== health || !audioCommitted || stoppingAudio || audioCall != id || !receiverHasAudio(id) ||
                transport?.audioLink() !== recovery.peer || pinnedMedia != (id to CallMedia.GATT) ||
                AudioPathEvidence.BLE_UPLINK !in audioPathEvidence || AudioPathEvidence.BLE_DOWNLINK !in audioPathEvidence ||
                !health.verifiedSince(since, SystemClock.elapsedRealtime(),
                    callAudio?.lastDecodedAt(audioAttempt, audioReadiness) ?: 0L)) return@postDelayed
            if (UplinkHealth.verifiedGattRecovery(this, recovery.peer.id)) handoverEvent("learned")
        }, 12_000L)
    }

    private fun audioMediaStillAvailable(id: String): Boolean {
        val channel = transport
        val media = pinnedMedia?.takeIf { it.first == id }?.second
        if (media == CallMedia.COC && channel?.coCReady() != true) {
            channel?.audioLink()?.let(::coCLost)
            return false
        }
        val fallback = cocRecovery?.takeIf { it.call == id } ?: return true
        if (channel?.audioLink() === fallback.peer && mediaPayloadLimit(channel, CallMedia.GATT) > 0 &&
            SystemClock.elapsedRealtime() < fallback.deadline) return true
        stopAudio(reason = HANDSET_AUDIO_MESSAGE)
        return false
    }

    private fun unavailableMedia(media: CallMedia?, preference: CallMediaPreference) = when {
        media == CallMedia.WIFI || preference == CallMediaPreference.WIFI -> getString(R.string.s_audio_wifi_unavailable)
        media == CallMedia.COC || preference == CallMediaPreference.COC -> getString(R.string.s_audio_coc_unavailable)
        else -> HANDSET_AUDIO_MESSAGE
    }

    private fun changeCallMedia(receiverId: String? = null) {
        updateLocalHotspot()
        val preference = receiverId?.let { UplinkHealth.mediaPreference(this, it) } ?: CallAudio.Setup.mediaPreference(this)
        if (preference.usesCoC) transport?.prepareCoC()
        if (usingNativeCalls && owner.claim == null) refreshNativeCalls(force = true)
        if (receiverId != null) return
        val id = owner.claim?.call ?: return
        if (calibration.running && calibration.callId == id ||
            owner.claim?.receiver?.let { UplinkHealth.calibration(this, it) } != null) return
        if (!canRetryAudio(id)) return
        cocRecovery = null
        clearAudioRetry()
        audioRetryBudget.reset()
        if (audioCall == id) {
            manualMediaRetry = id
            stopAudio()
        } else {
            pinnedMedia = null
            startAudio(id)
        }
    }

    private fun receiveAudioHealth(id: String, message: JSONObject) {
        val health = liveHealth ?: return
        val playedBefore = health.playbackObserved
        val gap = health.report(audioAttempt, audioReadiness, message.optInt("window"), SystemClock.elapsedRealtime(),
            message.opt("received") as? Boolean ?: return, message.opt("sending") as? Boolean ?: return,
            message.opt("played") as? Boolean ?: return, callAudio?.lastDecodedAt(audioAttempt, audioReadiness) ?: return,
            message.opt("mic_expected") as? Boolean)
        if (!playedBefore && health.playbackObserved) {
            Log.i("EzcallRelay", "Receiver played downlink speech, attempt=$audioAttempt ready=$audioReadiness")
        }
        if (gap == null) return
        val reason = "Live call audio gap: $gap"
        if (!audioRetryBudget.repairMedia(id)) {
            audioRetryBudget.stop(id)
            stopAudio(reason = HANDSET_AUDIO_MESSAGE)
            return
        }
        Log.w("EzcallRelay", "$reason, rebuilding media")
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_FAILED, "$reason, attempt=$audioAttempt")
        // A media gap is not a failed SIM mode. Keep the selected mode and handset isolation.
        if (!retryWifiOnBluetooth(id)) stopAudio(restart = true, retryDelayMs = 250)
    }

    private fun readyAudioRoute(revision: Int) {
        // Drop the off-main path before changing readiness or commit state so the audio thread
        // cannot submit one packet against the previous activation during this transition.
        directLanAudio.invalidate()
        val id = audioCall ?: return
        if (!audioMediaStillAvailable(id)) return
        reportAudioSetup("Receiver ready; activating cellular audio")
        audioReadiness = revision
        lastAudioReadiness = revision
        activationReply.reset()
        audioCommitted = false
        transport?.setAudioActive(true)
        awaitAudioRoute()
        val attempt = audioAttempt
        val readyAt = SystemClock.elapsedRealtime()
        fun activate() {
            if (attempt != audioAttempt || audioReadiness != revision || !audioPublished || stoppingAudio ||
                !receiverHasAudio(id)) return
            if (pinnedMedia?.second == CallMedia.WIFI && lanAudio?.ready() != true) {
                // A working Wi-Fi path verifies within about 1.5 s of the receiver being ready; waiting for the
                // 8 s setup timeout left the call silent when the iPhone never verified it.
                val giveUp = offeredPreparedWifi || SystemClock.elapsedRealtime() - readyAt >= WIFI_VERIFY_TIMEOUT_MS
                val bluetoothBack = bluetoothDroppedCall == id && transport?.let {
                    it.coCReady() || mediaPayloadLimit(it, CallMedia.GATT) > 0
                } == true
                if (!(giveUp || bluetoothBack) || !retryWifiOnBluetooth(id)) handler.postDelayed(::activate, 200)
                return
            }
            callAudio?.setReceiverReady(revision)
            if (pinnedMedia?.second == CallMedia.WIFI) {
                verifiedWifiAttempt = attempt
                handler.removeCallbacks(watchWifiMedia)
                handler.post(watchWifiMedia)
            }
        }
        activate()
    }

    private fun pauseAudioRoute(recoveringId: String? = audioCall) {
        // Close the direct gate before readiness and commit state change; an audio-thread
        // snapshot from the active route must fail its sendIfCurrent check during the pause.
        directLanAudio.invalidate()
        val silenceHandset = recoveringId != null && receiverHasAudio(recoveringId) && call?.let { it.id == recoveringId && it.state == "active" } == true &&
            (supportsHandsetAudioIsolation() || silentRecoveryCall == recoveringId) && CallAudio.Setup.enabled(this)
        if (silenceHandset) silentRecoveryCall = recoveringId
        clearAudioDeadline()
        audioReadiness = 0
        audioCommitted = false
        lanAudio?.discardPending()
        transport?.setAudioActive(false)
        callAudio?.setReceiverReady(0, silenceHandset)
    }

    private fun sendBluetoothAudio(packet: ByteArray, expires: Long): Boolean {
        return transport?.sendAudio(packet, expires, expires - AudioBridge.LIVE_QUEUE_MS) == true
    }

    private fun clearAudioPathEvidence() {
        audioPathEvidence.clear()
        audioPathRecorded = 0
    }

    private fun noteAudioPath(evidence: AudioPathEvidence) {
        if (Looper.myLooper() !== handler.looper) {
            // Audio packets arrive on Bluetooth threads; only the bookkeeping moves, with one pending post per kind.
            val bit = 1 shl evidence.ordinal
            if ((audioPathRecorded and bit) == 0 && (audioPathPosts.getAndUpdate { it or bit } and bit) == 0) handler.post {
                audioPathPosts.getAndUpdate { it and bit.inv() }
                noteAudioPath(evidence)
            }
            return
        }
        val route = activeAudioRoute?.takeIf { audioCommitted } ?: return
        if (pinnedMedia?.second != evidence.media) return
        if (evidence.direction == "uplink_received") learningRoute?.receivedUplink()
        if (!audioPathEvidence.add(evidence)) return
        audioPathRecorded = audioPathRecorded or (1 shl evidence.ordinal)
        // A successful network probe alone does not demonstrate two-way call audio.
        if (AudioPathEvidence.WIFI_DOWNLINK in audioPathEvidence && AudioPathEvidence.WIFI_UPLINK in audioPathEvidence) {
            owner.claim?.takeIf { it.call == audioCall }?.let { wifiProvenReceivers.add(it.receiver) }
        }
        val path = ConnectionJournal.audioPath(evidence.media, transport?.internetAudio() == true, evidence.stage)
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_TRANSPORT,
            "route=$route, $path, direction=${evidence.direction}, attempt=$audioAttempt")
    }

    private fun publishAudioLanOffer() {
        handler.removeCallbacks(publishLanOffer)
        val published = lastAudioOffer ?: return
        val session = published.session ?: return
        if (stopped || stoppingAudio || !audioPublished || recoveringCall != null || session != audioAttempt ||
            audioCall != published.call || relayedCall != published.call || handsetAudioCall == published.call ||
            !owner.owns(published.call, published.receiver)) return
        val channel = transport?.takeIf { it.supportsLanAudioRefresh(published.receiver) } ?: return
        val offer = lanAudio?.offer ?: return
        if (offer.revision <= advertisedLanRevision) return
        val packet = offer.write(PhoneData.packet(LanAudio.REFRESH_MESSAGE, published.call).put("audio_session", session))
        if (channel.sendTo(published.receiver, packet)) advertisedLanRevision = offer.revision
        else handler.postDelayed(publishLanOffer, 1_000L)
    }

    private fun updateDirectLanAudio() {
        val id = audioCall
        val path = lanAudio
        val active = id != null && path != null && audioCommitted && audioPublished &&
            pinnedMedia?.let { it.first == id && it.second == CallMedia.WIFI } == true && id != handsetAudioCall
        directLanAudio.publish(if (!active) null else DirectLanAudio(
            callId = id,
            attempt = audioAttempt,
            readiness = audioReadiness,
            lanPcmNegotiated = lanPcmNegotiated,
            path = path,
            needsMain = calibration.callId == id || learningRoute != null
        ))
    }

    private fun closeLanAudio() {
        directLanAudio.invalidate()
        handler.removeCallbacks(watchWifiMedia)
        wifiMissingAt = null
        handler.removeCallbacks(publishLanOffer)
        advertisedLanRevision = 0
        offeredPreparedWifi = false
        lanPcmNegotiated = false
        lanAudio?.close()
        lanAudio = null
    }

    private fun checkWifiMedia() {
        val id = audioCall ?: return
        if (stoppingAudio || lanAudio == null) return
        if (recoveringCall != null) {
            val receiver = owner.claim?.receiver
            if (receiver != null && recoveringCall?.id == id && canKeepWifiAudio(id, receiver)) {
                wifiMissingAt = null
                handler.postDelayed(watchWifiMedia, 500)
            } else {
                closeLanAudio()
                if (audioCommitted) pauseAudioRoute(id)
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lanAudio?.ready() == true || !audioCommitted) wifiMissingAt = null
        else {
            val since = wifiMissingAt ?: now.also { wifiMissingAt = it }
            // LanAudio carries the audio over Bluetooth meanwhile, so give Wi-Fi time to recover from a short gap.
            if (now - since >= WIFI_RECOVERY_MS) {
                if (!retryWifiOnBluetooth(id)) {
                    stopAudio(restart = canRetryAudio(id), reason = getString(R.string.s_audio_wifi_unavailable))
                }
                return
            }
        }
        handler.postDelayed(watchWifiMedia, 500)
    }

    private fun retryWifiOnBluetooth(id: String): Boolean {
        val receiver = owner.claim?.takeIf { it.call == id }?.receiver ?: return false
        if (pinnedMedia != (id to CallMedia.WIFI) || !canRetryAudio(id) ||
            UplinkHealth.mediaPreference(this, receiver) != CallMediaPreference.HYBRID ||
            (verifiedWifiAttempt != audioAttempt && !tryPreparedWifi && bluetoothDroppedCall != id &&
                receiver !in wifiProvenReceivers &&
                UplinkHealth.calibration(this, receiver)?.media != CallMedia.WIFI)) return false
        Log.i("EzcallRelay", "Wi-Fi fallback: ${lanAudio?.probePhase() ?: "no_listener"}")
        wifiProvenReceivers.remove(receiver)
        wifiFallbackCall = id
        pinnedMedia = null
        stopAudio(restart = true, retryDelayMs = 0)
        return true
    }

    private fun awaitAudioRoute(timeout: Long = AUDIO_ROUTE_TIMEOUT_MS) {
        clearAudioDeadline()
        val attempt = audioAttempt
        audioTimeout = Runnable {
            val id = audioCall ?: return@Runnable
            if (attempt != audioAttempt || audioCommitted || recoveringCall != null) return@Runnable
            val stage = when {
                !audioPublished -> "opening cellular audio"
                audioReadiness == 0 -> "waiting for the receiver"
                else -> "activating cellular audio"
            }
            reportAudioSetup("Call audio timed out while $stage")
            if (audioPublished && audioReadiness == 0 && pinnedMedia == (id to CallMedia.WIFI) &&
                SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL) == SenderFirmware.NOTHING_PHONE_2A_CALIBRATION) {
                calibration.skipUnreadyWifi(id)
            }
            if (retryWifiOnBluetooth(id)) return@Runnable
            val media = pinnedMedia?.second
            stopAudio(restart = canRetryAudio(id), reason = unavailableMedia(media, CallAudio.Setup.mediaPreference(this)))
        }.also {
            val recovery = cocRecovery?.takeIf { pending -> pending.call == audioCall }
            val remaining = recovery?.let { pending -> pending.deadline - SystemClock.elapsedRealtime() } ?: timeout
            handler.postDelayed(it, minOf(timeout, remaining.coerceAtLeast(0L)))
        }
    }

    private fun reportAudioSetup(detail: String) {
        RelayState.lastAudioSetup = detail
        Log.i("EzcallRelay", detail)
    }

    private fun canRetryAudio(id: String): Boolean = !stopped && recoveringCall == null &&
        calibrationCallActive(id) &&
        controlAllowed(permission.ANSWER_PHONE_CALLS) &&
        supportsPstnCallAudio() && CallAudio.Setup.enabled(this) &&
        !(calibration.running && calibration.callId == id)

    private fun receiverHasAudio(id: String): Boolean {
        val claim = owner.claim?.takeIf { it.call == id } ?: return false
        return id != handsetAudioCall && if (usingNativeCalls) {
            nativeCalls.receiverOwns(id, claim.receiver) && !nativeCalls.localAudioActive()
        } else relayedCall == id
    }

    private fun calibrationCallActive(id: String) =
        receiverHasAudio(id) && call?.canRetryAudio(id, relayedCall, handsetAudioCall) == true

    private fun finishDigitalCall(id: String, receiver: String?) {
        if (!calibration.digital || !calibration.endAfterTest || receiver == null ||
            !calibrationCallActive(id) || !owner.owns(id, receiver)) return
        val current = call ?: return
        if (current.id != id || current.fromReceiver || current.direction == "out" ||
            SenderInCallService.emergency(this, current.address)) return
        hangUp(id, receiver)
    }

    private var doctor: PezhvakDoctor? = null
    private var lastRemoteCheck = -10_000L
    private val doctorTick = Runnable { doctor?.let(::pollDoctor) }

    private fun beginDoctor(receiver: String, id: String, remote: ReceiverLink?) {
        val now = SystemClock.elapsedRealtime()
        if (doctor != null || (remote != null && now - lastRemoteCheck < 750)) {
            if (remote != null) transport?.sendTo(receiver, PhoneData.packet("pezhvak_result", id).put("result", "BUSY"))
            else if (doctor?.remote != null) RelayState.reportPezhvak(receiver, listOf(Pezhvak.BUSY))
            return
        }
        if (remote != null) lastRemoteCheck = now
        val run = PezhvakDoctor(receiver, id, remote, now)
        doctor = run
        pollDoctor(run)
    }

    private fun pollDoctor(run: PezhvakDoctor) {
        if (doctor !== run) return
        handler.removeCallbacks(doctorTick)
        val now = SystemClock.elapsedRealtime()
        val channel = transport
        val link = channel?.links()?.firstOrNull { it.id == run.receiver }
        fun finish(issue: Pezhvak? = null) {
            doctor = null
            val result = run.result(issue, Pezhvak.restricted(this), Pezhvak.notifications(this))
            if (link != null && (link === run.verified || link === run.remote) && link !in pendingForget) {
                channel.sendTo(link.id, PhoneData.packet("pezhvak_result", run.id)
                    .put("result", result.joinToString(",") { it.name }))
            }
            if (run.remote == null || RelayState.pezhvakReceiver == run.receiver)
                RelayState.reportPezhvak(run.receiver, result)
        }
        fun waitFor(status: Pezhvak) {
            if (run.remote == null) RelayState.reportPezhvak(run.receiver, listOf(status))
            handler.postDelayed(doctorTick, 350)
        }
        if (stopped || !started || now - run.start >= 15_000 || link in pendingForget ||
            (run.remote != null && run.remote !== link)) return finish(Pezhvak.OFFLINE)
        if (call != null || audioCall != null || owner.claim != null || recoveringCall != null ||
            SenderTasks.audioSetup.running || calibration.running || calibration.phase == CallAudioCalibration.Phase.WAITING)
            return finish(Pezhvak.BUSY)
        if (link == null) {
            if (RelayState.current.receivers.any { it.id == run.receiver && it.paused }) return finish(Pezhvak.PAUSED)
            if (!hasBluetoothPermissions(this)) return finish(Pezhvak.BT)
            if (RelayState.current.waitingForBluetooth) {
                channel?.internetRestored()
                return finish(Pezhvak.BT)
            }
            if (!run.searched) {
                run.searched = true
                if (!RelayState.current.connected) channel?.internetRestored()
                if (!RelayState.current.connected) retryConnectionTest()
            }
            return waitFor(Pezhvak.CONNECTING)
        }
        if (run.verified !== link) {
            if (run.pending !== link || !run.retried && now - run.pingAt >= 2000) {
                run.retried = run.pending === link
                run.pending = link
                run.pingAt = now
                channel.sendTo(link.id, PhoneData.packet("pezhvak_check", run.id))
            } else if (now - run.pingAt >= 3000) {
                return finish(if (link.supportsPezhvak) Pezhvak.OFFLINE else Pezhvak.UPDATE)
            }
            return waitFor(Pezhvak.CHECKING)
        }
        if (!controlAllowed(permission.ANSWER_PHONE_CALLS)) return finish(Pezhvak.CONTROL)
        if (!supportsPstnCallAudio()) return finish(Pezhvak.UNSUPPORTED)
        if (runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(true))
            return finish(Pezhvak.BUSY)
        if (!CallAudio.Setup.enabled(this)) return finish(Pezhvak.SETUP)
        if (callAudio?.status?.let { it != CallAudio.Status.NONE } != true) {
            val method = CallAudio.Setup.method(this)
            if (method == CallAudio.Setup.Method.SHIZUKU && !ShizukuAudioLauncher.authorized())
                return finish(Pezhvak.SHIZUKU)
            if (run.restartedAt < 0) {
                run.restartedAt = now
                // Reopen a known socket. Launch only the already authorized, selected backend.
                val launch = method == CallAudio.Setup.Method.SHIZUKU ||
                    (method == CallAudio.Setup.Method.WIRELESS && WirelessPairing.isPaired(this) &&
                        LocalAdb.wirelessEnabled(this) == true && run.remote == null)
                callAudio?.connect(launch)
            }
            if (now - run.restartedAt < 5000) return waitFor(Pezhvak.ENGINE)
            return finish(if (method == CallAudio.Setup.Method.WIRELESS) Pezhvak.WIRELESS else Pezhvak.SETUP)
        }
        val preference = UplinkHealth.mediaPreference(this, run.receiver)
        if (!channel.audioReady(run.receiver, preference)) {
            if (run.preparingAt < 0) {
                run.preparingAt = now
                if (preference.usesCoC) channel.preparePreferredCallMedia(run.receiver)
            }
            if (now - run.preparingAt < 2100) return waitFor(Pezhvak.REPAIRING)
            if (!run.reconnected && preference == CallMediaPreference.HYBRID && run.remote == null &&
                link !in snapshots && vpnPeer !== link && radioCommand == null && run.mic && channel.retryIdleAudioLink(link)) {
                run.reconnected = true
                run.preparingAt = -1
                return waitFor(Pezhvak.REPAIRING)
            }
            return finish(Pezhvak.MEDIA)
        }
        finish()
    }

    private fun sendMicStage(id: String, probe: GuidedNumber, mic: PezhvakMic, speaking: Boolean) {
        val attempt = audioAttempt
        val ready = audioReadiness
        val packet = PhoneData.packet(if (speaking) "pezhvak_say" else "pezhvak_mic", id)
            .put("audio_session", attempt).put("ready_id", ready)
        if (speaking) packet.put("digits", mic.digits)
        val queued = transport?.sendToAudio(packet) == true
        RelayState.set(RelayState.current)
        handler.postDelayed({
            if (audioCall != id || audioAttempt != attempt || audioReadiness != ready || stoppingAudio ||
                calibration.number !== probe || mic.accepted != speaking || mic.verified) return@postDelayed
            mic.discard()
            // A missing user confirmation or silence cannot condemn a route or start another mic turn.
            if (!queued || !speaking || !mic.hasSpeech) {
                endCalibrationReport()
                calibration.fail(id)
                audioRetryBudget.stop(id)
                refreshTestOffer()
            }
            stopAudio(reason = getString(if (speaking && !mic.hasSpeech) R.string.s_pezhvak_no_input
                else R.string.s_pezhvak_inconclusive))
            RelayState.set(RelayState.current)
        }, if (!queued) 0L else if (speaking) PezhvakMic.SPEAK_MS else PezhvakMic.ACCEPT_MS)
    }

    private fun handleNumberAnswer(id: String, probe: GuidedNumber, answer: GuidedNumber.Answer) {
        if (answer == GuidedNumber.Answer.IGNORED || answer == GuidedNumber.Answer.FIRST) return
        Log.i("EzcallRelay", "Number test result=$answer attempt=$audioAttempt ready=$audioReadiness")
        when (answer) {
            GuidedNumber.Answer.PENDING -> if (probe.checkingSpeech) RelayState.set(RelayState.current)
            GuidedNumber.Answer.CORRECT -> {
                if (calibration.requireMic && probe.microphone == null) {
                    val mic = probe.requestMicrophone(SystemClock.elapsedRealtime()) ?: return
                    sendMicStage(id, probe, mic, speaking = false)
                } else confirmCalibration(id)
            }
            GuidedNumber.Answer.UNAVAILABLE -> {
                endCalibrationReport()
                calibration.speechUnavailable(id)
                audioRetryBudget.stop(id)
                stopAudio(reason = getString(R.string.s_calibration_speech_unavailable))
                refreshTestOffer()
                RelayState.set(RelayState.current)
            }
            GuidedNumber.Answer.WRONG, GuidedNumber.Answer.SPOKEN_WRONG, GuidedNumber.Answer.UNCLEAR -> {
                if (probe.playback || answer != GuidedNumber.Answer.UNCLEAR) calibration.retryNumberOnce()
                val duration = callAudio?.numberFeedback(probe, answer) ?: 0L
                handler.postDelayed({
                    if (audioCall == id && calibration.number === probe && !stoppingAudio &&
                        callAudio?.numberTest(audioAttempt, audioReadiness) === probe) stopAudio()
                }, if (duration > 0) duration + 350L else 0L)
            }
            else -> Unit
        }
    }

    private fun applyManualMethod(probe: GuidedNumber? = null, live: CallAudioCalibration.LiveStep? = null,
                                  next: Boolean = false): Boolean {
        val id = calibration.callId ?: return false
        val receiver = calibration.waitingFor ?: return false
        val route = calibration.route ?: return false
        if (stopped || stoppingAudio || !audioCommitted || audioCall != id || !owner.owns(id, receiver) ||
            !calibrationCallActive(id) || recoveringCall != null ||
            activeAudioRoute != (if (route.normal) "normal" else "redirect") ||
            activeSimPath != route.sim || pinnedMedia != (id to route.media)) return false
        if (live != null) {
            if (calibration.micTrial) return false
            if (calibration.liveStep !== live || live.attempt != audioAttempt || live.readiness != audioReadiness) return false
            if (next) {
                if (!live.hasNext) return false
                endCalibrationReport("next")
                stopAudio()
                return true
            }
        } else if (probe == null || calibration.manualProbe !== probe ||
            callAudio?.numberTest(audioAttempt, audioReadiness) !== probe) return false
        // A user choice is not evidence that the speech or microphone checks passed.
        endCalibrationReport("saved")
        val selected = (if (live != null) calibration.saveLive(live)
            else calibration.saveManually(checkNotNull(probe))) ?: return false
        UplinkHealth.saveCalibration(this, receiver, selected)
        // Both Receivers ignore early "done" before the mic test. Reoffer ordinary audio
        // on the pinned route so the keypad and microphone leave test mode together.
        if (live == null) stopAudio(restart = true, retryDelayMs = 0L)
        refreshTestOffer()
        RelayState.set(RelayState.current)
        return true
    }

    private fun confirmCalibration(id: String) {
        val receiver = owner.claim?.takeIf { it.call == id }?.receiver ?: return
        if (stoppingAudio || !calibrationCallActive(id) || calibration.waitingFor != receiver) return
        if (calibration.directionsVerified) {
            recordCalibration("passed")
            // Stopping a successful candidate to compare the next one is not a failed/unfinished test.
            calibrationDiagnosticId = null
        }
        if (calibration.comparing) {
            if (calibration.verifiedCandidate()) stopAudio()
            return
        }
        val number = calibration.number
        val route = calibration.confirm() ?: return
        if (number != null) callAudio?.numberFeedback(number, GuidedNumber.Answer.CORRECT)
        if (!calibration.passedMicTrial) UplinkHealth.saveCalibration(this, receiver, route)
        sendCalibrationDone(id)
        if (calibration.passedMicTrial) {
            // End the one-time exception immediately, even if the caller stays on the line.
            audioRetryBudget.stop(id)
            stopAudio()
        }
        refreshTestOffer()
        RelayState.set(RelayState.current)
    }

    private fun sendCalibrationDone(id: String) {
        transport?.sendToAudio(PhoneData.packet("audio_calibration_done", id)
            .put("audio_session", audioAttempt).put("ready_id", audioReadiness))
    }

    private fun recordCalibration(state: String) {
        val id = calibrationDiagnosticId ?: return
        val route = calibration.route ?: return
        if (calibration.digital && (state == "ended" || state == "passed")) {
            Log.i("EzcallRelay", "Digital finish attempt=$audioAttempt route=${route.encode()} " +
                "playback=${calibration.downlinkPlayed} reached=${calibration.uplinkReached} " +
                "verified=${calibration.directionsVerified} ms=${calibration.pilotElapsed(SystemClock.elapsedRealtime())}")
        }
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_CALIBRATION,
            "diagnostic_id=$id, attempt=$audioAttempt, mode=${if (route.normal) "normal" else "redirect"}, " +
                "media=${route.media.wire}, state=$state, active_mode=${activeAudioRoute.orEmpty()}, " +
                "downlink_played=${calibration.downlinkPlayed}, uplink_reached=${calibration.uplinkReached}")
    }

    private fun endCalibrationReport(action: String = "ended") {
        if (calibrationDiagnosticId != null && calibration.liveConversation) {
            ConnectionJournal.record(this, ConnectionJournal.Code.LIVE_TEST_ACTION,
                "attempt=$audioAttempt, action=$action, media=${calibration.route?.media?.wire}")
        }
        recordCalibration("ended")
        calibrationDiagnosticId = null
    }

    private fun stopReceiverAudio(id: String, message: String = HANDSET_AUDIO_MESSAGE) {
        audioRetryBudget.stop(id)
        if (recoveringCall?.id == id && audioCall == id && lastAudioOffer?.keepsWifi == true) stopAudio()
        else callAudio?.end()
        reportAudioSetup(message)
        sendAudioState(id, message)
        startVisible(RelayState.current.connected)
    }

    internal class AudioRetryBudget(private val maxRetries: Int) {
        private var callId: String? = null
        private var retries = 0
        private var retriedTx = false
        private var mediaRepairs = 0
        private var fellBack = false
        private var stableAt = Long.MAX_VALUE

        @Synchronized
        fun start(id: String): Boolean {
            if (callId != id) {
                callId = id
                retries = 0
                retriedTx = false
                mediaRepairs = 0
                fellBack = false
                stableAt = Long.MAX_VALUE
            }
            return !fellBack
        }

        @Synchronized
        fun retryLateTx(id: String): Boolean {
            if (!start(id) || retriedTx || !reserve(id)) return false
            retriedTx = true
            return true
        }

        // Successful local submissions cannot replenish a budget for remote packet loss.
        @Synchronized
        fun repairMedia(id: String): Boolean {
            if (!start(id) || mediaRepairs >= maxRetries) return false
            mediaRepairs++
            return true
        }

        @Synchronized
        fun reserve(id: String): Boolean {
            if (!start(id)) return false
            stableAt = Long.MAX_VALUE
            if (retries == maxRetries) {
                fellBack = true
                return false
            }
            retries++
            return true
        }

        @Synchronized
        fun routeActive(id: String, stableAt: Long) {
            if (callId == id && !fellBack && retries > 0) this.stableAt = stableAt
        }

        @Synchronized
        fun downlink(id: String, now: Long) {
            if (callId == id && !fellBack && now >= stableAt) {
                retries = 0
                stableAt = Long.MAX_VALUE
            }
        }

        @Synchronized
        fun stop(id: String) {
            start(id)
            fellBack = true
        }

        @Synchronized
        fun reset() { callId = null }
    }

    internal class ActivationReply {
        private var repeated = false
        fun reset() { repeated = false }
        fun reserve(requested: Int, current: Int, committed: Boolean): Boolean {
            if (repeated || !committed || requested <= 0 || current != requested) return false
            repeated = true
            return true
        }
    }

    internal class ScheduledAudioRetry(val callId: String, val action: Runnable, private val mediaReady: (() -> Boolean)?) {
        fun whenMediaReady(ownsCall: Boolean): Runnable? = action.takeIf { ownsCall && mediaReady?.invoke() == true }
    }

    private fun scheduleAudioRetry(id: String, delayMs: Long = AUDIO_RETRY_MS, mediaReady: (() -> Boolean)? = null) {
        clearAudioRetry()
        val retry = Runnable {
            audioRetry = null
            val earlyMedia = usingNativeCalls && !stopped && recoveringCall == null && owner.claim?.call == id &&
                handsetAudioCall != id && nativeCalls.carriesRingback(id) && controlAllowed(permission.ANSWER_PHONE_CALLS)
            if (!earlyMedia && !canRetryAudio(id)) return@Runnable
            val receiver = owner.claim?.receiver ?: return@Runnable
            if (usingNativeCalls) refreshNativeCalls(force = true, recipient = receiver)
            else {
                call?.let { publishCall(it, recipient = receiver) }
                startAudio(id)
            }
        }
        audioRetry = ScheduledAudioRetry(id, retry, mediaReady)
        handler.postDelayed(retry, delayMs)
    }

    private fun clearAudioRetry() {
        audioRetry?.action?.let(handler::removeCallbacks)
        audioRetry = null
    }

    private fun sendAudioState(id: String, reason: String? = null, retrying: Boolean = false) {
        val offer = lastAudioOffer?.takeIf { it.call == id }
        val receiver = offer?.receiver ?: owner.claim?.takeIf { it.call == id }?.receiver ?: return
        if (!retrying && offer != null) lastAudioOffer = null
        val channel = transport ?: return
        val type = channel.links().firstOrNull { it.id == receiver }?.audioStateType(retrying) ?: return
        val packet = PhoneData.packet(type, id)
        offer?.session?.let { packet.put("audio_session", it) }
        if (reason != null) packet.put("message", reason)
        channel.sendTo(receiver, packet)
    }

    private fun clearAudioDeadline() {
        audioTimeout?.let(handler::removeCallbacks)
        audioTimeout = null
    }

    private fun stopAudio(restart: Boolean = false, reason: String? = null, retryDelayMs: Long = AUDIO_RETRY_MS,
                          restoreHandset: Boolean = false) {
        releaseCallSetupWakeLock()
        clearAudioDeadline()
        clearAudioRetry()
        closeLanAudio()
        if (audioCall == null) {
            if (!restart) {
                lastAudioOffer?.let { sendAudioState(it.call, reason) }
                callAudio?.end(restoreHandset = restoreHandset)
            }
            return
        }
        directLanAudio.invalidate()
        restartAudioAfterStop = retryDelayMs.takeIf { restart }
        stoppingAudio = true
        audioPublished = false
        audioReadiness = 0
        audioCommitted = false
        transport?.setAudioActive(false)
        callAudio?.end(reason, restoreHandset = restoreHandset)
    }

    private fun releaseCallSetupWakeLock() {
        if (callSetupWakeLock.isHeld) callSetupWakeLock.release()
    }

    private fun syncSmsRead(link: ReceiverLink, id: String, message: JSONObject) {
        val items = message.optJSONArray("items") ?: return
        if (items.length() !in 1..50) return
        val read = message.opt("read") as? Boolean ?: return
        val generation = activeGeneration
        worker.execute {
            val applied = org.json.JSONArray()
            val inbox = SenderSmsInbox(this)
            for (index in 0 until items.length()) {
                if (generation != activeGeneration || link !in liveLinks) return@execute
                val item = items.optJSONObject(index) ?: continue
                val row = item.optLong("row", -1)
                val sms = item.optString("id")
                if (runCatching {
                    inbox.mark(row, sms, read) { generation == activeGeneration && !stopped && link in liveLinks }
                }.getOrDefault(false)) applied.put(sms)
            }
            handler.post {
                if (generation == activeGeneration && link in liveLinks) {
                    transport?.sendTo(link.id, PhoneData.packet("sms_read_result", id).put("applied", applied))
                }
            }
        }
    }

    private fun deleteSms(link: ReceiverLink, id: String, message: JSONObject) {
        val items = message.optJSONArray("items") ?: return
        if (items.length() !in 1..50) return
        val generation = activeGeneration
        fun authorized() = generation == activeGeneration && !stopped && link in liveLinks
        worker.execute {
            val applied = org.json.JSONArray()
            val inbox = SenderSmsInbox(this)
            val requested = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
            val unknown = requested.filter { it.optLong("row", -1) <= 0 }.map { it.optString("id") }.toSet()
            val resolved = if (unknown.isEmpty() || !authorized()) emptyMap()
                else runCatching { inbox.findRowsForDeletion(unknown) }.getOrDefault(emptyMap())
            val deleted = mutableListOf<SenderSmsInbox.Deletion>()
            val accepted = mutableMapOf<String, Long?>()
            for (item in requested) {
                if (!authorized()) break
                val sms = item.optString("id")
                val row = item.optLong("row", -1).takeIf { it > 0 } ?: resolved[sms]
                if (row == null) {
                    if (runCatching { inbox.confirmedDeletion(sms) }.getOrDefault(false)) accepted[sms] = null
                } else if (runCatching { inbox.delete(row, sms, ::authorized) { deleted.add(it) } }.getOrDefault(false)) {
                    accepted[sms] = row
                }
            }
            if (deleted.isNotEmpty()) inbox.rememberDeletions(deleted)
            accepted.keys.forEach { applied.put(it) }
            val removedByRow = deleted.associateBy { it.row }
            val rows = if (link.supportsSmsTombstones) accepted.mapNotNull { (sms, row) ->
                val receipt = removedByRow[row] ?: runCatching { inbox.deletionReceipt(sms, row) }.getOrNull()
                receipt?.takeIf { it.row != null }?.packet()
            } else emptyList()
            handler.post {
                if (authorized()) transport?.sendTo(link.id,
                    PhoneData.packet("sms_delete_result", id).put("applied", applied).apply {
                        if (rows.isNotEmpty()) put("rows", org.json.JSONArray(rows))
                    })
                if (deleted.isNotEmpty() && generation == activeGeneration && !dataChangePending) {
                    dataChangePending = handler.post(notifyDataChanged)
                }
            }
        }
    }

    private fun saveContact(link: ReceiverLink, id: String, message: JSONObject) {
        val channel = transport ?: return
        val generation = activeGeneration
        val result = { status: String ->
            channel.sendTo(link.id, PhoneData.packet("contact_result", id).put("status", status))
        }
        if (!SenderContacts.allowed(this)) {
            result("denied")
            return
        }
        if (contactWritePending) {
            result("busy")
            return
        }
        contactWritePending = true
        worker.execute {
            val status = try {
                SenderContacts(this).save(message) {
                    generation == activeGeneration && !stopped && link in liveLinks && SenderContacts.allowed(this)
                }
            } catch (_: android.content.OperationApplicationException) {
                "stale"
            } catch (_: SecurityException) {
                "denied"
            } catch (_: Exception) {
                "failed"
            }
            handler.post {
                contactWritePending = false
                if (generation == activeGeneration && link in liveLinks && !stopped) result(status)
            }
        }
    }

    private var contactWritePending = false

    private fun sync(link: ReceiverLink, id: String, since: SmsCursor?, contactsVersion: String?, smsWorkflow: Boolean,
                     wantCallHistory: Boolean, callHistoryVersion: String?, callHistoryLimit: Int, photos: Boolean, wantsLan: Boolean) {
        snapshots[link]?.let { previous ->
            if (!previous.wantsLan || wantsLan) {
                Log.w("EzcallSms", "sender sync_busy")
                sendSyncError(link, id)
                return
            }
            // A fresh BLE request supersedes a LAN attempt for this authenticated link only.
            previous.lan?.close()
        }
        val channel = transport ?: return
        val snapshot = Snapshot(id, wantsLan)
        val sharing = readableData()
        val callHistory = wantCallHistory && readableCallHistory()
        Log.d("EzcallSms", "sender sync_requested sms=${sharing.first} incremental=${since != null}")
        snapshots[link] = snapshot
        val batchBytes = snapshotBatchBytes(channel.snapshotCapacity(link.id), wantsLan)
        worker.execute {
            val result = runCatching {
                PhoneData(this, batchBytes).snapshot(id, since, contactsVersion, smsWorkflow, sharing, callHistory, callHistoryVersion,
                    callHistoryLimit, smsTombstones = link.supportsSmsTombstones, photos = photos, history = smsRowHistory)
            }.onFailure { Log.w("EzcallSms", "sender sync_read_failed exception=${it.javaClass.simpleName}") }.getOrNull()
            handler.post {
                if (channel !== transport || snapshots[link] !== snapshot || !channel.isCurrent(link) || stopped) return@post
                if (result == null) {
                    snapshots.remove(link)
                    sendSyncError(link, id)
                } else if (!offerLanSnapshot(channel, link, snapshot, result, sharing, callHistory)) {
                    sendSnapshot(channel, link, snapshot, result, sharing, callHistory)
                }
            }
        }
    }

    private fun offerLanSnapshot(channel: Peripheral, link: ReceiverLink, snapshot: Snapshot,
                                 frames: List<JSONObject>, sharing: Pair<Boolean, Boolean>, callHistory: Boolean): Boolean {
        fun sharingValid() = sharing == readableData() && (!callHistory || readableCallHistory())
        if (!snapshot.wantsLan || !sharing.first || frames.size <= 2 || channel.callAudioActive() || !sharingValid()) return false
        val lan = runCatching { LanSmsSync.listen(LanAudio.wifiAddresses(this)) }.getOrNull() ?: return false
        val endpoints = lan.endpoints.map {
            JSONObject().put("host", it.address.hostAddress).put("port", it.port)
        }
        val offer = PhoneData.packet("sync_lan", snapshot.id)
            .put("key", Base64.encodeToString(lan.key, Base64.NO_WRAP))
            .put("endpoints", JSONArray(endpoints)).put("frames", frames.size - 1)
        if (!channel.sendTo(link.id, offer)) {
            lan.close()
            return false
        }
        snapshot.lan = lan
        fun finish(sent: Boolean) {
            lan.close()
            if (channel !== transport || snapshots[link] !== snapshot || !channel.isCurrent(link) || stopped) return
            snapshots.remove(link)
            if (!sent || !sharingValid() || channel.callAudioActive() || !channel.sendTo(link.id, frames.last())) {
                sendSyncError(link, snapshot.id)
            }
        }
        fun watchLan() {
            if (snapshots[link] !== snapshot) return
            if (lan.stalled() || channel.callAudioActive() || !sharingValid()) finish(false)
            else handler.postDelayed(::watchLan, 200)
        }
        handler.postDelayed(::watchLan, 200)
        kotlin.concurrent.thread(name = "ezcall-sms-lan") {
            val sent = lan.send(frames.asSequence().take(frames.size - 1).map { it.toString().toByteArray() })
            handler.post { finish(sent) }
        }
        return true
    }

    private fun sendSnapshot(channel: Peripheral, link: ReceiverLink, snapshot: Snapshot,
                             frames: List<JSONObject>, sharing: Pair<Boolean, Boolean>, callHistory: Boolean) {
        // A full contact snapshot can exceed the transport's queue even when every frame fits.
        var next = 0
        var lastEnqueued = SystemClock.elapsedRealtime()
        fun enqueueMore() {
            if (channel !== transport || snapshots[link] !== snapshot || !channel.isCurrent(link) || stopped) return
            val before = next
            val paused = channel.snapshotPaused(link.id)
            val sharingChanged = sharing != readableData() || callHistory && !readableCallHistory()
            // Yield the relay handler between batches, including on the first large contact sync.
            if (!paused && !sharingChanged) {
                next = enqueueSnapshotFrames(frames, next, maxBatches = 1) { channel.enqueue(link.id, it) }
                if (snapshots[link] !== snapshot) return
            }
            val now = SystemClock.elapsedRealtime()
            if (next != before || paused) lastEnqueued = now
            if (next != frames.size && !sharingChanged && now - lastEnqueued < 60_000) {
                if (next != before) handler.post(::enqueueMore) else handler.postDelayed(::enqueueMore, 500)
                return
            }
            snapshots.remove(link)
            // Discard any queued frames if sharing changed before refreshSharing ran.
            if (sharingChanged) channel.clearBulk()
            if (next != frames.size || sharingChanged) {
                Log.w("EzcallSms", "sender sync_queue_incomplete queued=$next frames=${frames.size} sharingChanged=$sharingChanged")
                sendSyncError(link, snapshot.id)
            } else if (sharing.first) Log.d("EzcallSms", "sender sync_queued frames=${frames.size}")
        }
        enqueueMore()
    }

    private fun sendSyncError(link: ReceiverLink, id: String) {
        transport?.takeIf { it.isCurrent(link) }?.sendTo(link.id,
            PhoneData.packet("error", id).put("message", "Sync could not finish. Try again."))
    }

    private fun handleSms(intent: Intent) {
        val connected = RelayState.current.connected
        val sharing = Feature.SMS.optedIn(this)
        val allowed = hasPermission(permission.RECEIVE_SMS)
        if (!connected || !sharing || !allowed) {
            Log.i("EzcallSms", "sender broadcast_skipped connected=$connected sharing=$sharing receivePermission=$allowed")
            return
        }
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent).filterNotNull() }.getOrNull()
        val first = parts?.firstOrNull()
        if (parts == null || first == null) {
            Log.w("EzcallSms", "sender broadcast_decode_failed")
            return
        }
        val date = System.currentTimeMillis()
        val address = first.originatingAddress.orEmpty()
        val body = parts.joinToString("") { it.messageBody.orEmpty() }
        val originalTime = first.timestampMillis
        val sim = carrierCallSubscription(intent)
        val channel = transport ?: return
        val generation = activeGeneration
        liveWorker.execute {
            if (stopped || generation != activeGeneration || !liveSmsAllowed()) return@execute
            val message = SenderSmsInbox(this).liveMessage(address, body, date, originalTime, sim).put("type", "sms")
            handler.post {
                if (stopped || channel !== transport || generation != activeGeneration || !liveSmsAllowed()) return@post
                val id = message.getString("id")
                val queued = channel.links().count { link ->
                    channel.sendTo(link.id, message).also { sent ->
                        if (sent) watchingLinks[link]?.alerted?.add(id)
                    }
                } > 0
                Log.i("EzcallSms", "sender broadcast parts=${parts.size} named=${address.any(Char::isLetter)} queued=$queued")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun canTakeNativeCall(receiver: String) = !mailbox.active && usingNativeCalls && controlAllowed(permission.ANSWER_PHONE_CALLS) &&
        transport?.supportsCallControls(receiver) == true &&
        transport?.audioReady(receiver, UplinkHealth.mediaPreference(this, receiver)) == true &&
        advertisedAudioMode(receiver) == CallAudio.Status.TWO_WAY && supportsPstnCallAudio()

    private fun controlNativeCall(id: String, receiver: String, action: String?) {
        if (!usingNativeCalls || transport?.supportsCallControls(receiver) != true ||
            !controlAllowed(permission.ANSWER_PHONE_CALLS)) return
        val accepted = when (action) {
            "hold" -> nativeCalls.hold(id, receiver, true)
            "resume" -> nativeCalls.hold(id, receiver, false)
            "swap" -> nativeCalls.swap(id, receiver)
            "take" -> canTakeNativeCall(receiver) && nativeAudioDesired == null && nativeCalls.take(id, receiver)
            "handset" -> (nativeCalls.stateOf(id) == "active" && nativeCalls.release(id, receiver))
                .also { if (it) restoreHandsetAudio(id) }
            else -> false
        }
        if (!accepted) {
            sendCallError(id, "The sending phone could not complete the call action.", receiver)
            return
        }
        val expected = when (action) {
            "hold" -> "held"
            "resume", "swap" -> "active"
            else -> null
        }
        if (expected != null) {
            val confirmation = expected to Any()
            pendingNativeStates[id] = confirmation
            handler.postDelayed({
                if (!pendingNativeStates.remove(id, confirmation)) return@postDelayed
                nativeCalls.expireSwap(id)
                if (nativeCalls.receiverOwns(id, receiver) && nativeCalls.stateOf(id) != null) {
                    sendCallError(id, "The sending phone could not complete the call action.", receiver)
                }
            }, 6_000)
        }
        refreshNativeCalls()
    }

    private fun refreshNativeCalls(force: Boolean = false, recipient: String? = null) {
        if (stopped) return
        val enabled = nativeCalls.enabled()
        if (!enabled && !usingNativeCalls && canceledNativeDial == null) return
        val channel = transport
        if (usingNativeCalls != enabled) {
            call?.takeIf { it.id != handsetAudioCall }?.let { publishCall(it.copy(state = "ended")) }
            call = null
            handsetAudioCall = null
            relayedCall = null
            nativeAudioDesired = null
            silentRecoveryCall = null
            stopAudio(restoreHandset = true)
            cancelAnonymousRing()
            stopOutgoingAnswerMonitor()
            usingNativeCalls = enabled
            sendCapabilities()
        }
        if (!controlAllowed(permission.ANSWER_PHONE_CALLS)) nativeCalls.clearReceivers()
        val rejected = confirmedDecline()
        val now = SystemClock.elapsedRealtime()
        var rows = nativeCalls.refresh(declineReply?.native) { number, request ->
            val canceled = canceledNativeDial
            val dial = (pendingDial ?: canceled?.dial)?.takeIf {
                now < it.deadline && it.id == request && it.address == dialable(number)
            }
            if (dial != null && dial === pendingDial) pendingDial = null
            dial?.let { pending ->
                val receiver = if (canceled != null && canceled.dial === pending) {
                    canceled.receiver.takeIf { controlAllowed(permission.ANSWER_PHONE_CALLS) }
                } else owner.claim?.takeIf { it.call == pending.id }?.receiver
                receiver?.let { pending.id to it }
            }
        }
        if (enabled) nativeCalls.collectEnded(::confirmCellularEnd)
        handsetAudioCall?.let { handset ->
            if (rows.any { it.call.id == handset && it.call.state == "ringing" }) {
                rows = rows.filterNot { it.call.id == handset }
            } else handsetAudioCall = null
        }
        canceledNativeDial?.let { canceled ->
            val dial = canceled.dial
            val lateCall = rows.any { it.call.id == dial.id }
            if (lateCall && !canceled.disconnectRequested && now < dial.deadline &&
                controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                canceled.disconnectRequested = nativeCalls.end(dial.id, canceled.receiver)
            }
            when {
                lateCall && canceled.hides(dial.id, now) -> rows = rows.filterNot { canceled.hides(it.call.id, now) }
                lateCall || !enabled || now >= dial.deadline && !canceled.disconnectRequested -> {
                    canceledNativeDial = null
                    sendCallError(dial.id, "Call status was not confirmed. Check the sending phone.", canceled.receiver)
                }
                canceled.disconnectRequested -> {
                    canceledNativeDial = null
                    publishCall(Call(dial.id, dial.address, System.currentTimeMillis(), "ended", fromReceiver = true,
                        sim = dial.sim, direction = "out"), recipient = canceled.receiver)
                    releaseCall(dial.id)
                }
            }
        }
        recoveringCall?.takeIf { recovery ->
            val receiver = owner.claim?.takeIf { it.call == recovery.id }?.receiver
            recovery.id != pendingDial?.id && rows.none {
                receiver != null && it.owner == receiver && it.call.id == recovery.id &&
                    (it.call.canRecoverCallLink || recovery.persistent && it.call.state == "held")
            }
        }?.let { recovery ->
            recoveringCall = null
            owner.claim?.takeIf { it.call == recovery.id }?.let { claim ->
                if (nativeCalls.release(claim.call, claim.receiver)) {
                    rows = rows.map { if (it.call.id == claim.call) it.copy(owner = null) else it }
                }
            }
        }
        if (rows.isNotEmpty()) NearbyFiles.interrupted()
        mailbox.update(rows)
        val controlled = rows.filter { it.owner != null }
        pendingNativeStates.entries.removeAll { (id, confirmation) ->
            val row = controlled.firstOrNull { it.call.id == id }
            row == null || row.call.state == confirmation.first
        }
        val active = controlled.firstOrNull { it.call.state == "active" }
        val ringing = rows.filter { it.call.state == "ringing" }.mapTo(mutableSetOf()) { it.call.id }
        (ringing - nativeRings).forEach(::requestCallWake)
        nativeRings = ringing
        val previous = call
        if (active != null && previous?.isReceiverDialing == true && previous.id == active.call.id) {
            // An unanswered call must never consume the answered call's retry budget.
            audioRetryBudget.reset()
            clearAudioRetry()
            ringbackFailedCall = null
        }
        val primary = controlled.firstOrNull { it.call.id == previous?.id && it.call.state != "held" }
            ?: rows.firstOrNull { it.call.state == "ringing" }
        val localAudio = enabled && nativeCalls.localAudioActive()
        val releasedAudio = silentRecoveryCall?.takeIf { id ->
            rows.none { it.call.id == id && it.call.keepsReceiverControls(it.owner != null, localAudio) }
        }
        if (releasedAudio != null) restoreHandsetAudio(releasedAudio)
        call = active?.call ?: primary?.call ?: controlled.firstOrNull()?.call
            ?: rows.firstOrNull { it.call.id == silentRecoveryCall && it.call.state == "active" }?.call
        stopRecordingIfCallInactive()
        // A dialing call carries the network's ringback tone, so its audio opens before the answer.
        nativeAudioDesired = if (localAudio) null else (active ?: controlled.firstOrNull {
            it.call.state == "dialing" && it.call.id != ringbackFailedCall && nativeCalls.carriesRingback(it.call.id)
        })?.call?.id
        relayedCall = active?.call?.id ?: controlled.firstOrNull()?.call?.id
        if (audioCall == null && recoveringCall == null) {
            if (active == null) {
                owner.claim?.let { claim ->
                    if (claim.call != pendingDial?.id && claim.call != canceledNativeDial?.dial?.id &&
                        controlled.none { it.owner == claim.receiver && it.call.id == claim.call && it.call.isReceiverDialing }) {
                        releaseCall(claim.call)
                    }
                }
            } else if (!owner.owns(active.call.id, checkNotNull(active.owner))) {
                owner.claim?.call?.let(::releaseCall)
                acquireCall(active.call.id, checkNotNull(active.owner))
            }
        }
        channel?.links()?.filter { recipient == null || it.id == recipient }?.forEach { link ->
            if (channel.supportsCallControls(link.id)) {
                nativeCalls.publish(rows, canTakeNativeCall(link.id) && nativeAudioDesired == null, link.id, force, rejected) {
                    channel.sendTo(link.id, it)
                }
            } else {
                val current = active?.call ?: primary?.call ?: controlled.firstOrNull { it.call.state == "dialing" }?.call
                if (previous != null && previous.id != current?.id) {
                    if (previous.id == rejected) {
                        channel.sendTo(link.id, previous.copy(state = "ended").packet().put("disposition", "rejected"))
                    } else publishCall(previous.copy(state = "ended"), link.id)
                }
                if (current != null && (force || current != previous)) publishCall(current, link.id)
            }
        }
        val offered = nativeAudioDesired
        if (enabled && offered == null && audioCall != null && !stoppingAudio) {
            stopAudio(restoreHandset = true)
        }
        audioRetry?.callId?.takeIf { it != offered }?.let { stopAudio() }
        if (audioCall != null && audioCall != offered && !stoppingAudio) stopAudio()
        else if (offered != null && audioCall == null &&
            (RelayState.current.connected || recoveringCall?.id == offered)) startAudio(offered)
        updateLocalHotspotForCall()
        startVisible(RelayState.current.connected)
        if (!enabled) nativeCalls.reset()
        val dialing = controlled.filter { it.call.isReceiverDialing }.map { it.call.id }
        wifiPreparations.values.map { it.call }.distinct().filter {
            it !in ringing && it !in dialing && it != offered && it != pendingDial?.id
        }.forEach(::clearCallWifiPreparation)
        ringing.singleOrNull()?.let { prepareCallWifi(it, recipient) }
    }

    private fun handleCall(intent: Intent) {
        NearbyFiles.interrupted()
        val sim = carrierCallSubscription(intent) ?: return
        if (usingNativeCalls || nativeCalls.enabled()) {
            refreshNativeCalls()
            if (usingNativeCalls) return
        }
        if (!Feature.CALLS.active(this)) {
            stopOutgoingAnswerMonitor()
            call?.let { restoreHandsetAudio(it.id); releaseCall(it.id) }
            call = null
            return
        }
        val number = if (Feature.CALLER.active(this))
            intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty().take(80) else ""
        if (call?.sim?.let { it != sim } == true) return
        when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (call?.state == "active") {
                    ambiguousLegacyCall = call?.id
                    return
                }
                pendingDial?.let {
                    releaseCallSetupWakeLock()
                    releaseCall(it.id)
                }
                pendingDial = null
                if (number.isNotBlank() || !Feature.CALLER.active(this)) {
                    cancelAnonymousRing()
                    sendCall("ringing", number, sim = sim)
                } else if (call?.state != "ringing" && anonymousRing == null) {
                    val delayed = Runnable {
                        anonymousRing = null
                        if (Feature.CALLS.active(this) && !stopped) sendCall("ringing", "", sim = sim)
                    }
                    anonymousRing = delayed
                    handler.postDelayed(delayed, 250)
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (call == null && pendingDial == null &&
                    (phoneCommand?.startsWith("ussd_") == true || phoneSession != null)) return
                if (call?.state != "active") Log.i("EzcallRelay", "Cellular OFFHOOK")
                cancelAnonymousRing()
                val dial = pendingDial?.takeIf { call == null && SystemClock.elapsedRealtime() < it.deadline }
                if (dial == null) pendingDial?.let { releaseCall(it.id) }
                pendingDial = null
                if (answeringCall != null) {
                    answeringCall = null
                    Log.i("EzcallRelay", "Telecom confirmed the cellular answer")
                }
                if (dial != null) {
                    relayedCall = dial.id
                    val monitorAnswer = owner.claim?.receiver?.let { transport?.supportsCallProgress(it) } == true && CallAudio.Setup.enabled(this)
                    sendCall("active", dial.address, dial.id, awaitingAnswer = monitorAnswer, sim = dial.sim ?: sim)
                    if (monitorAnswer) monitorOutgoingAnswer(dial.id)
                } else {
                    sendCall("active", number, sim = sim)
                }
                call?.takeIf { it.id == relayedCall }?.let { startAudio(it.id) }
                if (dial != null && audioCall != dial.id) releaseCallSetupWakeLock()
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                val current = call
                if (current != null && current.contradictsLegacyIdle(sim) { subscriptionCallState(sim) }) {
                    Log.i("EzcallRelay", "Conflicting cellular IDLE while the call's SIM is off-hook")
                    // Allow the subscription state to catch up without closing the existing relay.
                    handler.postDelayed({
                        if (!stopped && !usingNativeCalls && Feature.CALLS.active(this) && call?.id == current.id &&
                            subscriptionCallState(sim) == TelephonyManager.CALL_STATE_IDLE) finishLegacyCall(number)
                    }, LEGACY_IDLE_RECHECK_MS)
                } else {
                    finishLegacyCall(number)
                }
            }
        }
    }

    private fun finishLegacyCall(number: String) {
        ambiguousLegacyCall = null
        val current = call
        val requestReceiver = endingLegacyCall?.takeIf { it.callId == current?.id }?.receiver
        endingLegacyCall = null
        if (current != null) {
            Log.i("EzcallRelay", "Cellular call returned to idle")
            val receiver = requestReceiver ?: owner.claim?.takeIf { it.call == current.id }?.receiver
            if (receiver != null) {
                confirmCellularEnd(current.id, receiver)
            }
        }
        stopOutgoingAnswerMonitor()
        cancelAnonymousRing()
        answeringCall = null
        silentRecoveryCall = null
        stopAudio(restoreHandset = true)
        if (recoveringCall?.id == relayedCall) recoveringCall = null
        relayedCall = null
        handsetAudioCall = null
        routePlan = null
        call?.let {
            sendCall("ended", number)
            releaseCall(it.id)
        }
        call = null
        updateLocalHotspotForCall()
        stopRecordingIfCallInactive()
        RelayState.setRecordingAvailable(null)
    }

    private fun cancelAnonymousRing() {
        anonymousRing?.let(handler::removeCallbacks)
        anonymousRing = null
    }

    private fun monitorOutgoingAnswer(id: String) {
        stopOutgoingAnswerMonitor()
        val offhookAt = SystemClock.elapsedRealtime()
        outgoingAnswerMonitor = kotlin.concurrent.thread(name = "ezcall-cellular-answer", isDaemon = true) {
            val answered = CallAudio.Setup.awaitCellularAnswer(this)
            if (Thread.currentThread().isInterrupted) return@thread
            handler.post {
                if (stopped || call?.id != id || call?.awaitingAnswer != true) return@post
                outgoingAnswerMonitor = null
                if (answered) {
                    Log.i("EzcallRelay", "Cellular answer confirmed ${SystemClock.elapsedRealtime() - offhookAt}ms after OFFHOOK")
                } else Log.w("EzcallRelay", "Precise cellular answer state unavailable")
                sendCall("active", "", awaitingAnswer = false)
            }
        }
    }

    private fun stopOutgoingAnswerMonitor() {
        outgoingAnswerMonitor?.interrupt()
        outgoingAnswerMonitor = null
    }

    private fun sendCall(state: String, address: String, id: String? = null, awaitingAnswer: Boolean? = null, sim: Int? = null) {
        val previous = call
        val number = address.ifBlank { previous?.address.orEmpty() }
        val update = Call(previous?.id ?: id ?: UUID.randomUUID().toString(), number,
            previous?.date ?: System.currentTimeMillis(), state, previous?.fromReceiver ?: (id != null),
            awaitingAnswer ?: (previous?.awaitingAnswer == true && state == "active"), sim ?: previous?.sim,
            previous?.direction ?: when (state) {
                "ringing" -> "in"
                "active" -> "out"
                else -> null
            })
            .withCallerSharing(Feature.CALLER.active(this))
        if (update == previous) return
        call = update
        stopRecordingIfCallInactive()
        if (state == "ringing" && previous?.state != "ringing") requestCallWake(update.id)
        if (update.id != handsetAudioCall || state == "ended") publishCall(update)
        if (state == "ringing") prepareCallWifi(update.id)
        else if (state == "ended" || owner.claim?.call != update.id) clearCallWifiPreparation(update.id)
        updateLocalHotspotForCall()
        startVisible(RelayState.current.connected)
    }

    private fun publishCall(update: Call, recipient: String? = null): Boolean {
        val channel = transport ?: return false
        val claim = owner.claim?.takeIf { it.call == update.id }
        return channel.links().filter { recipient == null || it.id == recipient }.map { link ->
            val canManage = if (claim == null) update.state == "ringing" else claim.receiver == link.id
            val showCall = claim == null || canManage || channel.supportsCallOwnership(link.id)
            val visible = if (showCall) update else update.copy(state = "ended", awaitingAnswer = false)
            channel.sendTo(link.id, visible.packet(channel.supportsCallProgress(link.id))
                .put("call_control", canManage))
        }.any { it }
    }

    private fun preparedWifi(id: String, peer: ReceiverLink?) =
        wifiPreparations[peer]?.takeIf { it.call == id }?.path?.takeIf { it.ready() }

    private fun clearCallWifiPreparation(id: String) {
        val removed = wifiPreparations.values.removeAll {
            if (it.call != id) false else {
                it.path?.close()
                true
            }
        }
        if (removed) releaseLocalHotspot("precall:$id")
    }

    private fun releasePrecallHoldIfDone(id: String) {
        if (wifiPreparations.values.none { it.call == id }) releaseLocalHotspot("precall:$id")
    }

    private fun listenCallWifi(key: ByteArray, refresh: Boolean) = LanAudio.listen(this, key,
        onAudio = { path, packet ->
            val receivedAt = SystemClock.elapsedRealtime()
            handler.post {
                if (lanAudio === path && audioCommitted && callAudio?.receive(packet, receivedAt) == true) {
                    noteAudioPath(AudioPathEvidence.WIFI_UPLINK)
                }
            }
        }, onFallback = { _, _, _ -> }, onFirstAudioSent = { path ->
            handler.post { if (lanAudio === path) noteAudioPath(AudioPathEvidence.WIFI_DOWNLINK) }
        }, onOfferChanged = if (refresh) { path ->
            handler.post { if (lanAudio === path) publishLanOffer.run() }
        } else null)

    private fun prepareCallWifi(id: String, recipient: String? = null, outgoing: Boolean = false) {
        if (outgoing) {
            if (recipient == null || !owner.owns(id, recipient)) return
        } else if (owner.claim != null) return
        if (audioCall != null ||
            calibration.phase == CallAudioCalibration.Phase.WAITING || !Feature.CALLS.active(this) ||
            !controlAllowed(permission.ANSWER_PHONE_CALLS) || !supportsPstnCallAudio() ||
            !CallAudio.Setup.enabled(this)) return
        val channel = transport ?: return
        for (link in channel.links()) {
            if ((recipient != null && recipient != link.id) || !channel.supportsLanAudioPrepare(link.id, outgoing) ||
                UplinkHealth.mediaPreference(this, link.id) != CallMediaPreference.HYBRID || wifiPreparations[link]?.call == id) continue
            val preparation = CallWifiPreparation(id)
            wifiPreparations.put(link, preparation)?.path?.close()
            holdLocalHotspot("precall:$id", LanAudio.PREPARE_TIMEOUT_MS + 5_000L)
            handler.postDelayed({
                if (wifiPreparations[link] === preparation) {
                    wifiPreparations.remove(link)?.path?.close()
                    releasePrecallHoldIfDone(id)
                }
            }, LanAudio.PREPARE_TIMEOUT_MS)
            networkWorker.execute {
                val key = PairKey.random()
                try {
                    // shortcut: the prepared offer is fixed; a network change falls back to Bluetooth.
                    val path = listenCallWifi(key, refresh = false) ?: return@execute
                    val offer = path.offer.write(PhoneData.packet(LanAudio.PREPARE_MESSAGE, id)
                        .put("key", Base64.encodeToString(key, Base64.NO_WRAP)))
                    ContextCompat.getMainExecutor(this).execute {
                        fun stillNeeded(): Boolean {
                            if (stopped || transport !== channel || wifiPreparations[link] !== preparation) return false
                            if (outgoing) return owner.owns(id, link.id) && canceledNativeDial?.dial?.id != id &&
                                (pendingDial?.id == id || call?.let { it.id == id && it.canRecoverCallLink } == true)
                            val ringing = if (usingNativeCalls) id in nativeRings else
                                call?.let { it.id == id && it.state == "ringing" } == true
                            return ringing && owner.claim == null
                        }
                        if (stillNeeded() && channel.isCurrent(link) &&
                            channel.enqueue(link.id, listOf(offer), stillNeeded = ::stillNeeded)) preparation.path = path
                        else path.close()
                    }
                } finally {
                    key.fill(0)
                }
            }
        }
    }

    private fun requestCallWake(id: String) {
        if (!Feature.CALLS.active(this) || !controlAllowed(permission.ANSWER_PHONE_CALLS)) return
        // An idle iOS WebRTC session can be suspended while the sender still sees it as open.
        val channel = transport
        val connected = channel?.links()?.filterNot(channel::needsRemoteWake)?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        // The relay already holds the active, unpaused credentials. Only pass disposable copies to Push.
        val wakeKeys = credentials.filterNot { it.id in connected }.map { it.key.copyOf() }
        VoipPush.ring(id, wakeKeys)
        prepareCallConnection()
    }

    private fun prepareCallConnection(receiver: String? = null) {
        if (!supportsPstnCallAudio() || !CallAudio.Setup.enabled(this)) return
        transport?.preparePreferredCallMedia(receiver)
        callAudio?.connect(launch = true)
    }

    private fun receiveAudio(packet: ByteArray, receivedAt: Long = SystemClock.elapsedRealtime()) {
        if (callAudio?.receive(packet, receivedAt) == true) {
            noteAudioPath(if (pinnedMedia?.second == CallMedia.COC) AudioPathEvidence.COC_UPLINK
                else AudioPathEvidence.BLE_UPLINK)
        }
    }

    private fun onRecordingState(status: CallRecorder.Status) {
        when (status) {
            is CallRecorder.Status.Recording -> {
                callAudio?.setRecordingTap(status.meta.callId, callRecorder)
                RelayState.setRecordingState(status.meta.callId, status.meta.startedAt)
            }
            is CallRecorder.Status.Finished -> {
                if (RelayState.recordingCallId == status.callId &&
                    callRecorder.activeCallId != status.callId) {
                    callAudio?.setRecordingTap(null, null)
                    RelayState.setRecordingState(null)
                }
                RelayState.notifyRecordingsChanged()
            }
            is CallRecorder.Status.Failed -> {
                if (RelayState.recordingCallId == status.callId &&
                    callRecorder.activeCallId != status.callId) {
                    callAudio?.setRecordingTap(null, null)
                    RelayState.setRecordingState(null, message = status.message)
                }
                RelayState.notifyRecordingsChanged()
            }
        }
    }

    private fun toggleRecording(callId: String?, address: String, name: String?) {
        val id = callId ?: audioCall ?: call?.id ?: return
        val activeId = callRecorder.activeCallId
        if (activeId == id) {
            callRecorder.stop(id)
            callAudio?.setRecordingTap(null, null)
            RelayState.setRecordingState(null)
            RelayState.notifyRecordingsChanged()
            return
        }
        // A session that is still draining/finalizing has no activeCallId yet keeps busy=true.
        if (activeId != null || callRecorder.busy) {
            RelayState.setRecordingState(null, message = getString(R.string.s_recording_busy))
            return
        }
        val current = call?.takeIf { it.id == id }
        if (audioCall != id || !audioCommitted || current == null || current.state != "active") {
            RelayState.setRecordingState(null, message = getString(R.string.s_recording_unavailable))
            return
        }
        when (val started = callRecorder.start(
            id,
            address.ifBlank { current.address },
            name,
            current.direction,
            current.sim,
        )) {
            is CallRecorder.StartResult.Started -> {
                callAudio?.setRecordingTap(id, callRecorder)
                RelayState.setRecordingState(id, started.meta.startedAt)
                RelayState.notifyRecordingsChanged()
            }
            CallRecorder.StartResult.Busy -> {
                RelayState.setRecordingState(null, message = getString(R.string.s_recording_busy))
            }
            CallRecorder.StartResult.Failed -> {
                callAudio?.setRecordingTap(null, null)
                RelayState.setRecordingState(null, message = getString(R.string.s_recording_failed))
            }
        }
    }

    private fun listRecordings(link: ReceiverLink, id: String) {
        val generation = activeGeneration
        recordingWorker.execute {
            val items = runCatching { RecordingStore.get(this).list() }.getOrDefault(emptyList())
            handler.post {
                if (stopped || generation != activeGeneration || link !in liveLinks || !pairings.sharesRecordings(link.id)) return@post
                val array = org.json.JSONArray()
                val response = PhoneData.packet("recordings_batch", id).put("items", array)
                var remaining = Wire.MAX_FRAME - 25 - response.toString().toByteArray().size
                for (entry in items.take(100)) {
                    val item = entry.toWire()
                    remaining -= item.toString().toByteArray().size + 1
                    if (remaining < 0) break
                    array.put(item)
                }
                transport?.sendTo(link.id, response)
            }
        }
    }

    private fun fetchRecording(link: ReceiverLink, requestId: String, message: JSONObject) {
        val recordingId = (message.opt("recording") as? String)?.takeIf {
            it.matches(Regex("[0-9a-fA-F-]{36}"))
        }
        val generation = activeGeneration
        if (recordingId == null) {
            transport?.sendTo(link.id, PhoneData.packet("recording_error", requestId)
                .put("message", getString(R.string.s_recording_missing)))
            return
        }
        closeRecordingServers(link.id)
        recordingWorker.execute {
            val reader = runCatching { RecordingStore.get(this).open(recordingId) }.getOrNull()
            if (reader == null) {
                handler.post {
                    if (!stopped && generation == activeGeneration && link in liveLinks) {
                        transport?.sendTo(link.id, PhoneData.packet("recording_error", requestId)
                            .put("message", getString(R.string.s_recording_missing)))
                    }
                }
                return@execute
            }
            // Only a direct on-link Wi-Fi route is used for bulk transfer; Bluetooth handles queries.
            val server = runCatching { RecordingLanServer.listen(reader, LanAudio.wifiAddresses(this)) }.getOrNull()
            if (server == null || server.bytes <= 0) {
                runCatching { reader.close() }
                runCatching { server?.close() }
                handler.post {
                    if (!stopped && generation == activeGeneration && link in liveLinks) {
                        transport?.sendTo(link.id, PhoneData.packet("recording_error", requestId)
                            .put("message", getString(R.string.s_recording_need_wifi)))
                    }
                }
                return@execute
            }
            val offerPacket = PhoneData.packet("recording_lan", requestId)
            val offer = server.offer(recordingId)
            try {
                offer.write(offerPacket)
            } finally {
                // The JSON/base64 strings are immutable JVM copies; wipe the owned key copy we made.
                offer.key.fill(0)
            }
            val serverId = java.util.UUID.randomUUID().toString()
            synchronized(recordingServers) { recordingServers[serverId] = link.id to server }
            handler.post {
                if (stopped || generation != activeGeneration || link !in liveLinks || !pairings.sharesRecordings(link.id)) {
                    closeRecordingServer(serverId)
                    return@post
                }
                val queued = transport?.sendTo(link.id, offerPacket) == true
                if (!queued) {
                    closeRecordingServer(serverId)
                    return@post
                }
                server.start { ok ->
                    closeRecordingServer(serverId)
                    Log.i("EzcallRelay", "Recording LAN transfer completed=$ok")
                }
            }
        }
    }

    private fun closeRecordingServer(requestId: String) {
        val server = synchronized(recordingServers) { recordingServers.remove(requestId)?.second }
        server?.close()
    }

    private fun closeRecordingServers(receiver: String? = null) {
        val closing = synchronized(recordingServers) {
            val keys = if (receiver == null) recordingServers.keys.toList()
            else recordingServers.filterValues { it.first == receiver }.keys.toList()
            keys.mapNotNull { recordingServers.remove(it)?.second }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun stopRecordingIfCallInactive() {
        val id = RelayState.recordingCallId ?: callRecorder.activeCallId
        val current = call
        val active = current?.takeIf { it.state == "active" }
        if (id != null && (active?.id != id)) {
            callRecorder.stop(id)
            callAudio?.setRecordingTap(null, null)
            RelayState.setRecordingState(null)
            RelayState.notifyRecordingsChanged()
        }
        if (RelayState.recordingCallId == null && active?.id != RelayState.recordingAvailableCallId) {
            RelayState.setRecordingAvailable(null)
        }
        if (RelayState.recordingMessage != null && active?.id != RelayState.recordingAvailableCallId) {
            RelayState.setRecordingState(null)
        }
    }

    private fun pauseReceiver(id: String, paused: Boolean) {
        runCatching {
            pairings.pause(id, paused)
            if (paused) replaceCredential(id) else unlockReceiver(id)
        }.onFailure {
            stopWith("Couldn’t update the receiving device. Try again.")
            return
        }
        if (paused) {
            if (vpnPeer?.id == id) stopVpnSharing()
            releaseReceiverAudio(id)
            transport?.links()?.firstOrNull { it.id == id }?.let(liveLinks::remove)
            transport?.disconnectReceiver(id)
            closeRecordingServers(id)
        }
        publishLinks()
        updateLocalHotspot()
    }

    private fun forgetPhone(receiver: String) {
        if (runCatching { pairings.forget(receiver); replaceCredential(receiver) }.isFailure) {
            stopWith("Couldn’t remove the saved pairing. Try again.")
            return
        }
        closeRecordingServers(receiver)
        smsResults.remove(receiver)
        SharedAlerts.revoke(receiver)
        runCatching { smsOutbox.forgetReceiver(receiver) }
        val channel = transport
        val link = channel?.links()?.find { it.id == receiver }
        val id = UUID.randomUUID().toString()
        if (link != null) {
            if (link === vpnPeer) stopVpnSharing()
            liveLinks.remove(link)
            snapshots.remove(link)?.lan?.close()
            watchingLinks.remove(link)
            scheduleWatching.remove(link)
            closePhoneSession(link)
            if (watchingLinks.isEmpty()) stopWatchingData()
            pendingForget[link] = id
            if (channel.sendForget(receiver, PhoneData.packet("unpair", id))) {
                handler.postDelayed({
                    if (pendingForget[link] == id) channel.disconnectReceiver(receiver)
                }, 20_000)
            } else channel.disconnectReceiver(receiver)
        } else channel?.disconnectReceiver(receiver)
        releaseReceiverAudio(receiver)
        nativeCalls.forgetReceiver(receiver)
        endReceipts.removeAll { it.receiver == receiver }
        if (usingNativeCalls) refreshNativeCalls()
        if (liveLinks.isEmpty()) resetLink()
        publishLinks()
        updateLocalHotspot()
        startVisible(RelayState.current.connected)
    }

    private fun stopWith(message: String?) {
        if (stopped) return
        stopped = true
        failure = message
        handler.removeCallbacks(retryTransport)
        localHotspot?.setDesired(false)
        closeTransport()
        stopSelf()
    }

    override fun onDestroy() {
        if (calibration.phase == CallAudioCalibration.Phase.WAITING) calibration.cancel()
        else calibration.callId?.let(calibration::fail)
        mailbox.stop()
        SharedAlerts.revoke()
        if (instance === this) instance = null
        NearbyFiles.interrupted()
        stopped = true
        callAudioBubble.hide()
        networkRecovery.stop()
        handler.removeCallbacks(expireOutageRetention)
        outageRetentionUntil = 0L
        localHotspot?.close()
        localHotspot = null
        localHotspotHolds.clear()
        manualHotspotPending = null
        runCatching { contentResolver.unregisterContentObserver(wirelessObserver) }
        handler.removeCallbacks(recoverWireless)
        rikka.shizuku.Shizuku.removeBinderReceivedListener(resumeShizuku)
        handler.removeCallbacks(recoverShizuku)
        SenderInCallService.listeners.remove(nativeCallListener)
        stopOutgoingAnswerMonitor()
        RelayState.handsetAudioCallId = null
        RelayState.useHandsetAudio = null
        RelayState.cancelPairing = null
        RelayState.addReceiver = null
        RelayState.pauseReceiver = null
        RelayState.forget = null
        RelayState.refreshAudio = null
        RelayState.refreshSharing = null
        RelayState.setAudio(null)
        closeLanAudio()
        callRecorder.close()
        callAudio?.setRecordingTap(null, null)
        RelayState.clearRecordingState()
        callAudio?.close()
        callAudio = null
        releaseCallSetupWakeLock()
        closeTransport()
        credentials.forEach { it.key.fill(0) }
        enrollment?.key?.fill(0)
        enrollment = null
        unlisten()
        doctor = null
        RelayState.reportPezhvak(null, emptyList())
        RelayState.vpnStatus = R.string.ez_health_inactive
        handler.removeCallbacksAndMessages(null)
        closeRecordingServers()
        worker.shutdownNow()
        liveWorker.shutdownNow()
        networkWorker.shutdownNow()
        recordingWorker.shutdownNow()
        phoneToolsWorker.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        RelayState.set(RelayState(detail = failure))
        if (started) ConnectionJournal.relayStopped(this, failure)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "app.ezcall.android.START_RELAY"
        const val ACTION_ADD_RECEIVER = "app.ezcall.android.ADD_RECEIVER"
        const val NOTIFICATION_CHANNEL = "relay"
        @Volatile private var instance: RelayService? = null

        fun setMailbox(context: Context, enabled: Boolean) {
            context.getSharedPreferences("mailbox", Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply()
            if (!enabled) {
                instance?.mailbox?.stop()
                Mailbox.greeting(context).delete()
            }
        }

        fun toolsConnected(peer: String, notices: Boolean = false) = instance?.let { service ->
            !service.stopped && service.liveLinks.any {
                it.id == peer && it.supportsTools && it !in service.pendingForget && (!notices || it.acceptsNotices)
            }
        } == true

        fun sendTool(peer: String, packet: JSONObject): Boolean {
            val service = instance ?: return false
            if (service.toolsBusy() || !toolsConnected(peer, notices = packet.optString("type") == "app_notice")) return false
            return service.transport?.sendTo(peer, packet) == true
        }

        fun linkHealth(receiver: String) = if (instance?.transport?.internetConnected(receiver) == true)
            R.string.ez_health_internet else R.string.ez_health_bluetooth

        fun audioHealth(receiver: String?): Int {
            val service = instance ?: return R.string.ez_health_unknown
            if (receiver != null) {
                if (service.recoveringCall?.let { service.owner.owns(it.id, receiver) } == true)
                    return R.string.ez_health_recovering
                if (service.audioCommitted && service.audioCall?.let { service.owner.owns(it, receiver) } == true)
                    return R.string.ez_health_live
                if (service.transport?.audioReady(receiver, UplinkHealth.mediaPreference(service, receiver)) == false)
                    return R.string.ez_health_path
            }
            return when (receiver?.let(service::advertisedAudioMode) ?: RelayState.audio) {
                CallAudio.Status.TWO_WAY -> R.string.ez_health_two_way
                CallAudio.Status.LISTEN -> R.string.ez_health_listening
                else -> R.string.ez_health_setup
            }
        }

        fun vpnPermissionChanged() {
            val service = instance ?: return
            if (service.vpnPeer != null) service.stopVpnSharing()
            else {
                service.lastSenderStatus = null
                service.publishSenderStatus()
            }
        }

        fun checkPezhvak(receiver: String) {
            val service = instance ?: return RelayState.reportPezhvak(receiver, listOf(Pezhvak.OFFLINE))
            service.beginDoctor(receiver, java.util.UUID.randomUUID().toString(), null)
        }

        fun calibrationReceivers() = instance?.transport?.links().orEmpty()
            .filter { it.supportsCalibration || it.supportsPezhvak }.map { it.id }

        fun armAudioCalibration(receiver: String?, micTrial: Boolean = false, compare: Boolean = false,
                                acoustic: Boolean = false, digital: Boolean = false, endAfterTest: Boolean = false,
                                minimumVolume: Boolean = false, liveConversation: Boolean = false) {
            val service = instance
            if (receiver == null || receiver !in calibrationReceivers() || service == null) {
                RelayState.calibration.requireReceiverUpdate()
                RelayState.set(RelayState.current)
                return
            }
            val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
            val liveSupported = Samsung13Recorder.selected(service) || (firmware.supportsLiveTest &&
                (supportsHandsetAudioIsolation() || firmware.supportsAndroid13Tx(Build.VERSION.SDK_INT)))
            if (liveConversation && (!liveSupported ||
                    (micTrial && !firmware.supportsLiveMicTrial) ||
                    (minimumVolume && !firmware.supportsLiveMinimumVolume))) return
            if (micTrial && (!supportsHandsetAudioIsolation() || compare ||
                    (!liveConversation && firmware != SenderFirmware.GALAXY_S22_ULTRA_SILENT_UPLINK))) return
            if ((digital || acoustic || minimumVolume) && (!supportsHandsetAudioIsolation() || micTrial)) return
            RelayState.calibration.arm(receiver, micTrial, compare, acoustic, digital, endAfterTest,
                guidedNumber = !liveConversation && !compare && !acoustic && !digital, minimumVolume = minimumVolume,
                liveConversation = liveConversation,
                requireMic = service.transport?.links()?.any { it.id == receiver && it.supportsPezhvak } == true)
            service.refreshTestOffer()
            service.transport?.prepareCoC()
            service.handler.removeCallbacks(service.expireCalibration)
            service.handler.postDelayed(service.expireCalibration, PAIRING_DURATION_MS)
            RelayState.set(RelayState.current)
        }

        fun saveCurrentAudioMethod(probe: GuidedNumber) = instance?.applyManualMethod(probe) == true

        fun selectLiveMethod(step: CallAudioCalibration.LiveStep, next: Boolean) =
            instance?.applyManualMethod(live = step, next = next) == true

        fun cancelAudioCalibration() {
            instance?.let { it.handler.removeCallbacks(it.expireCalibration) }
            val id = RelayState.calibration.callId
            val service = instance?.takeIf { id != null && it.audioCall == id }
            service?.endCalibrationReport("cancelled")
            RelayState.calibration.cancel()
            instance?.refreshTestOffer()
            if (service != null && id != null) {
                service.audioRetryBudget.stop(id)
                service.stopAudio(reason = HANDSET_AUDIO_MESSAGE)
            }
            RelayState.set(RelayState.current)
        }

        fun callMediaPreferenceChanged(receiverId: String? = null) {
            instance?.let { service ->
                service.handler.post { if (instance === service) service.changeCallMedia(receiverId) }
            }
        }

        fun recordingsPermissionChanged(id: String) {
            instance?.run {
                closeRecordingServers(id)
                sendCapabilities(id)
            }
        }

        fun setCallRecording(callId: String, enabled: Boolean, address: String = "", name: String? = null) {
            instance?.let { service ->
                service.handler.post {
                    if (instance !== service || service.stopped) return@post
                    val active = service.callRecorder.activeCallId
                    if (enabled && (active != null || RelayState.recordingAvailableCallId != callId)) return@post
                    if (!enabled && active != callId) return@post
                    service.toggleRecording(callId, address, name)
                }
            }
        }

        fun collectDiagnosticReports(done: (List<JSONObject>) -> Unit) {
            val service = instance ?: return done(emptyList())
            service.collectReceiverReports(done)
        }

        fun connectionTestPing(id: String, receiverId: String): Boolean {
            val service = instance ?: return false
            val transport = service.transport ?: return false
            val retry = ConnectionCheck.pendingRequestId == id
            val receiver = if (retry) service.connectionTestLink?.takeIf { it.id == receiverId && transport.isCurrent(it) }
                else connectionTestTarget(transport.links(), receiverId)
            if (receiver == null) return false
            val sent = transport.sendTo(receiver.id, PhoneData.packet("ping", id).put("diagnostic", "1"))
            if (sent) service.connectionTestLink = receiver
            else if (!retry) ConnectionCheck.signal(LinkStage.ROUND_TRIP, LinkIssue.SEND_FAILED)
            return sent
        }

        fun localHotspotStatus(): LocalHotspotSnapshot = instance?.localHotspot?.snapshot() ?: LocalHotspotSnapshot()

        fun restartLocalHotspot() {
            instance?.localHotspot?.restart()
            instance?.updateLocalHotspot()
        }

        fun retryLocalHotspot() {
            instance?.localHotspot?.retry()
            instance?.updateLocalHotspot()
        }

        fun changeLocalHotspotSetting() {
            instance?.sendCapabilities()
            refreshLocalHotspotPermission()
        }

        fun refreshLocalHotspotPermission() {
            instance?.localHotspot?.refreshPermission()
            instance?.updateLocalHotspot()
        }

        fun localHotspotEnabled(): Boolean = instance?.localHotspotWanted() == true

        fun localWifiAudioActive(): Boolean = instance?.let {
            it.lanAudio?.ready() == true && it.pinnedMedia?.second == CallMedia.WIFI
        } == true

        fun internetAudioActive(): Boolean = instance?.transport?.internetAudio() == true

        fun internetPath() = instance?.transport?.internetPath()
        fun internetState(): RouteState {
            val service = instance ?: return RouteState.INACTIVE
            if (service.audioCall != null && service.pinnedMedia == (service.audioCall to CallMedia.WIFI) &&
                service.lanAudio != null) return RouteState.WIFI
            return service.transport?.internetState() ?: RouteState.INACTIVE
        }

        fun tryInternet(): RouteState {
            val service = instance ?: return RouteState.INACTIVE
            val state = internetState()
            if (state !in setOf(RouteState.IDLE, RouteState.WAITING, RouteState.UNREACHABLE, RouteState.ICE_FAILED)) return state
            if (service.call != null || service.audioCall != null || service.relayedCall != null) return RouteState.BUSY
            if (!InternetRoutes.allowAttempt()) return RouteState.BUSY
            service.transport?.internetRestored()
            return internetState()
        }

        fun connectionTestLinks() = instance?.transport?.links().orEmpty()

        fun smsAccessChanged() {
            val service = instance ?: return
            service.handler.post {
                if (instance === service && !service.stopped) service.sendCapabilities()
            }
        }

        fun retryConnectionTest() {
            if (!RelayState.current.connected) instance?.let {
                it.listen()
                if (it.transport?.bluetoothRunning != true) it.openTransport()
            }
        }

        fun notifySmsSchedules() {
            instance?.let { service ->
                if (RelayState.current.connected && Feature.SEND_SMS.active(service)) {
                    service.scheduleWatching.forEach { link ->
                        service.transport?.sendTo(link.id, JSONObject().put("type", "sms_schedule_changed"))
                    }
                }
            }
        }

        private const val ACTION_SMS_DELIVERED = "app.ezcall.android.SMS_DELIVERED"
        private const val ACTION_SMS_SENT = "app.ezcall.android.SMS_SENT"
        private val SMS_RECHECK_INTERVAL_MS = TimeUnit.MINUTES.toMillis(30)
        internal const val ACTION_SUBSCRIPTION_PHONE_STATE = "android.intent.action.SUBSCRIPTION_PHONE_STATE"
        private const val HANDSET_AUDIO_MESSAGE = "Call audio is unavailable on the receiver."
        private const val PAIRING_DURATION_MS = 120_000L
        private const val SIM_UNAVAILABLE = "Choose an available SIM on the sending phone."
        private const val INITIAL_RETRY_MS = 1_000L
        private const val DIAL_TIMEOUT_MS = 15_000L
        private const val LEGACY_END_RECEIPT_MS = 30_000L
        private const val LEGACY_IDLE_RECHECK_MS = 300L
        private const val OUTAGE_GRACE_MS = 20_000L
        private const val AUDIO_SETUP_TIMEOUT_MS = 30_000L
        private const val AUDIO_RECEIVER_TIMEOUT_MS = 15_000L
        // An unreachable Wi-Fi path falls back to Bluetooth after this, once per call.
        private const val WIFI_SWITCH_TIMEOUT_MS = 5_000L
        private const val WIFI_RECOVERY_MS = 5_000L
        private const val WIFI_VERIFY_TIMEOUT_MS = 3_000L
        private const val AUDIO_ROUTE_TIMEOUT_MS = 8_000L
        private const val AUDIO_RETRY_MS = 3_000L
        private const val COC_RECOVERY_TIMEOUT_MS = 8_000L
        private const val GATT_ACK_MS = 1_500L
        private const val AUDIO_ALTERNATE_ROUTE_RETRY_MS = 250L
        private const val AUDIO_ROUTE_STABLE_MS = 2_000L
        // Wait beyond the stream watchdog and two receiver report windows before replenishing retries.
        private const val AUDIO_RETRY_RESET_MS = 10_000L
        private val DIALABLE = Regex("[+]?[0-9*#][0-9*#,;]{0,63}")
        private val SMS_ADDRESS = Regex("[+]?[0-9]{7,15}")

        internal fun smsAddress(address: String) = dialable(address)?.takeIf(SMS_ADDRESS::matches)

        // Telecom also reports aggregate call state for internet calls, without a SIM subscription.
        internal fun carrierCallSubscription(intent: Intent) = SimRoutes.subscriptionID(
            intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, intent.getIntExtra("subscription", -1))
        )

        internal fun sentSmsProviderRow(value: String?): Long? {
            val uri = value?.let(Uri::parse) ?: return null
            if (uri.scheme != "content" || uri.authority != "sms") return null
            val parts = uri.pathSegments
            if (parts.size != 1 && !(parts.size == 2 && parts[0] == "sent")) return null
            return uri.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 }
        }

        internal fun dialable(address: String): String? {
            val number = StringBuilder()
            for (char in address.trim()) {
                val digit = Character.digit(char, 10)
                when {
                    digit >= 0 -> number.append('0' + digit)
                    char in "+*#,;" -> number.append(char)
                    char == '-' || char == '(' || char == ')' || char == '.' || Character.isSpaceChar(char) -> Unit
                    else -> return null
                }
            }
            return number.toString().takeIf(DIALABLE::matches)
        }

        fun hasBluetoothPermissions(context: Context) =
            SharingPermissions.nearby(Build.VERSION.SDK_INT).all(context::hasPermission)

        internal fun nextRetryDelay(current: Long) = (current * 2).coerceAtMost(30_000L)

        internal fun requestId(id: String) =
            id.length == 36 && runCatching { UUID.fromString(id).toString().equals(id, ignoreCase = true) }.getOrDefault(false)

        internal fun statusPollDelay(interactive: Boolean) = if (interactive) 15_000L else 60_000L
    }
}

internal fun RelayService.Call.canShowHandsetAudio(routedCall: String?, legacyRinging: Boolean) =
    state == "active" && id == routedCall || state == "ringing" && legacyRinging

private fun Context.postResumeNotice(message: Int = R.string.s_relay_resume_notice) =
    resumeNotice(MainActivity::class.java, "relay_resume", R.string.s_relay_resume_channel,
        R.drawable.ic_ezcall_notification, R.string.ez_brand, message)

internal class RelayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED) ||
            !PairedReceivers.exists(context)) return
        if (!RelayService.hasBluetoothPermissions(context)) {
            context.postResumeNotice(R.string.s_relay_failed)
            return
        }
        try {
            context.startForegroundService(Intent(context, RelayService::class.java))
        } catch (error: RuntimeException) {
            android.util.Log.w("EzcallRelay", "Could not resume after ${intent.action}", error)
            context.postResumeNotice()
        }
    }
}
