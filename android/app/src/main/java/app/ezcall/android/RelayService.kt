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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal data class RelayState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val qr: String? = null,
    val detail: String? = null,
    val tested: Boolean = false,
    val pairingExpiresAt: Long? = null,
    val receivers: List<ReceiverDevice> = emptyList()
) {
    val waitingForBluetooth get() = detail == "Waiting for Bluetooth to turn on."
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
        var simulateCall: ((Boolean) -> Boolean)? = null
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
        var testCall: TestCallReport? = null
            private set
        var testLog: AudioTestLog? = null
            private set
        val realAudioTest = RealCallAudioTest()
        val calibration = CallAudioCalibration()
        @Volatile var lastAudioDelivery: String? = null
        @Volatile var lastUplinkReception: String? = null
        @Volatile var lastAudioSetup: String? = null

        fun set(state: RelayState) {
            val linkChanged = current.connected != state.connected
            current = state
            if (linkChanged) SenderInCallService.current?.refreshNotices()
            listener?.invoke(state)
        }

        fun setAudio(status: CallAudio.Status?) {
            audio = status
            listener?.invoke(current)
        }

        fun reportTest(report: TestCallReport) {
            if (testCall == report) return
            testCall = report
            testLog?.add(report.toString())
            listener?.invoke(current)
        }

        fun startTest(id: String, context: Context) {
            testCall = null
            testLog = AudioTestLog("Sender", id, SystemClock::elapsedRealtime).apply { describeDevice(context) }
            reportTest(TestCallReport())
        }

        fun testStage(stage: TestCallReport.Stage) {
            testCall?.let { reportTest(it.copy(stage = stage)) }
        }
    }
}

@SuppressLint("MissingPermission")
internal class RelayService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val callAudioBubble by lazy { CallAudioBubble(this, handler) { useHandsetAudio(it, answerRinging = true) } }
    private val worker = Executors.newSingleThreadExecutor()
    private val networkWorker = Executors.newSingleThreadExecutor()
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
    private var transport: Peripheral? = null
    private val pairings by lazy { PairedReceivers(this) }
    private var nativeRings = emptySet<String>()
    private var credentials = emptyList<ReceiverCredential>()
    private var enrollment: ReceiverCredential? = null
    private var started = false
    private var advertised = false
    private val owner = ReceiverCallOwner()
    private val liveLinks = java.util.concurrent.ConcurrentHashMap.newKeySet<ReceiverLink>()
    private var pairingExpiresAt = 0L
    @Volatile private var activeGeneration = 0
    private var networkStatus: JSONObject? = null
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
    private var simulatedCall: Call? = null
    @Volatile private var simulatedAudio: Wire.AudioSeal? = null
    private var simulationCueUntil = 0L
    private var simulationEchoStarted = false
    private var simulationPaired = false
    private var simulationPendingEcho: ByteArray? = null
    private var simulationUplink = BleAudioReception()
    private var simulationPairWait = BleAudioQueueDelay()
    private var simulationMicFrames: ArrayBlockingQueue<ByteArray>? = null
    private val pendingForget = mutableMapOf<ReceiverLink, String>()
    private var stopped = false
    private var retryDelay = INITIAL_RETRY_MS
    private val retryTransport = Runnable { openTransport() }
    private var callAudio: CallAudio? = null
    // The call that the receiving phone answered or placed. Only that call's audio moves to the receiving phone.
    private var relayedCall: String? = null
    private var handsetAudioCall: String? = null
    private var silentRecoveryCall: String? = null
    private var wifiFallbackCall: String? = null
    private var audioCall: String? = null
    private var audioPublished = false
    private var audioAttempt = 0
    private var audioRouteV2 = false
    private var audioReadiness = 0
    private var lastAudioReadiness = 0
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
    private val audioPathEvidence = java.util.EnumSet.noneOf(AudioPathEvidence::class.java)
    private var activeAudioRoute: String? = null
    private data class AudioOffer(val call: String, val receiver: String, val session: Int?)
    private var lastAudioOffer: AudioOffer? = null
    @Volatile private var lanAudio: LanAudio? = null
    private var lanPcmNegotiated = false
    private var advertisedLanRevision = 0
    private val publishLanOffer = Runnable(::publishAudioLanOffer)
    private var audioTimeout: Runnable? = null
    private val calibration get() = RelayState.calibration
    private val expireCalibration = Runnable {
        if (calibration.phase == CallAudioCalibration.Phase.WAITING) {
            calibration.cancel()
            RelayState.set(RelayState.current)
        }
    }
    private var routePlan: CallAudioRoute? = null
    private var rememberRouteAt = Long.MAX_VALUE
    private var automaticUplinkConfirmed = false
    private var automaticBothHeard = false
    private var failedAudioTrial: Int? = null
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
    private var lastLegacyEnd: LegacyEnd? = null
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

        fun packet(simulated: Boolean = false, callProgress: Boolean = false) = PhoneData.packet("call", id).put("address", address)
            .put("date", date).put("state", if (callProgress && awaitingAnswer && state == "active") "dialing" else state)
            .put("simulated", simulated).put("sim", sim).put("direction", direction)
            .apply {
                if (simulated) {
                    put("test_audio_confirmation", true)
                    put("test_audio_diagnostics", true)
                }
            }
    }

    internal data class Dial(val id: String, val address: String, val deadline: Long, val sim: Int? = null) {
        fun canCancel(request: String, active: Call?, now: Long) = id == request && active == null && now < deadline
    }

    internal class CanceledDial(val dial: Dial, val receiver: String) {
        var disconnectRequested = false

        fun hides(id: String, now: Long) = disconnectRequested && dial.id == id && now < dial.deadline
    }

    private val audioEvents = object : CallAudio.Events {
        override fun onAudioStatus(status: CallAudio.Status) {
            handler.post {
                if (stopped) return@post
                if (status != RelayState.audio) ConnectionJournal.record(this@RelayService,
                    ConnectionJournal.Code.AUDIO_COMPONENT, status.wire)
                RelayState.setAudio(status)
                sendCapabilities()
                if (usingNativeCalls) refreshNativeCalls(force = true)
                refreshNetwork()
            }
        }

        override fun onAudioStarted(attempt: Int, key: ByteArray, uplink: Boolean, pairedDownlink: Boolean, lanPcm: Boolean,
                                    directOpus: Boolean) {
            handler.post {
                try {
                    val callId = audioCall ?: return@post
                    if (stopped || attempt != audioAttempt || relayedCall != callId ||
                        handsetAudioCall == callId || recoveringCall != null || stoppingAudio) return@post
                    releaseCallSetupWakeLock()
                    Log.i("EzcallRelay", "Cellular audio streams opened; offering ${if (pairedDownlink) 40 else 20}ms downlink" +
                        " codec=${if (directOpus) "libopus" else "system"}")
                    closeLanAudio()
                    val media = pinnedMedia?.takeIf { it.first == callId }?.second ?: return@post
                    if (!audioMediaStillAvailable(callId)) return@post
                    if (media == CallMedia.WIFI) {
                        val refreshLan = transport?.supportsLanAudioRefresh() == true
                        lanAudio = LanAudio.listen(this@RelayService, key, onAudio = { path, packet ->
                            val receivedAt = SystemClock.elapsedRealtime()
                            handler.post {
                                if (lanAudio === path && audioCommitted &&
                                    callAudio?.receive(packet, receivedAt) == true) { // Pinned Wi-Fi uplink is Opus.
                                    noteAudioPath(AudioPathEvidence.WIFI_UPLINK)
                                }
                            }
                        }, onFallback = { _, _, _ -> }, onFirstAudioSent = { path ->
                            handler.post {
                                if (lanAudio === path) noteAudioPath(AudioPathEvidence.WIFI_DOWNLINK)
                            }
                        }, onOfferChanged = if (refreshLan) { path ->
                            handler.post { if (lanAudio === path) publishLanOffer.run() }
                        } else null)
                        if (lanAudio == null) {
                            if (!retryCalibratedWifiOnBluetooth(callId)) {
                                stopAudio(restart = canRetryAudio(callId), reason = getString(R.string.s_audio_wifi_unavailable))
                            }
                            return@post
                        }
                    }
                    lanPcmNegotiated = lanPcm && lanAudio != null
                    val lanOffer = lanAudio?.offer
                    audioPublished = transport?.sendToAudio(PhoneData.packet("audio_start", callId)
                        .put("key", Base64.encodeToString(key, Base64.NO_WRAP)).put("uplink", uplink).put("dtmf", uplink)
                        .put(CallMedia.FIELD, media.wire)
                        .apply { if (directOpus) put(NativeCallOpus.CAPABILITY, true) }
                        .apply { if (pairedDownlink) put("audio_pairs", true) }
                        .apply { if (lanPcmNegotiated) put(LanPcm.CAPABILITY, true) }
                        .apply { if (calibration.running && calibration.callId == callId) put("audio_calibration", true) }
                        .apply { calibrationDiagnosticId?.let { put("diagnostic_id", it) } }
                        .apply { lanOffer?.write(this) }
                        .apply { if (audioRouteV2) put("audio_session", attempt) }) == true
                    if (audioPublished) {
                        advertisedLanRevision = lanOffer?.revision ?: 0
                        owner.claim?.takeIf { it.call == callId }?.let {
                            lastAudioOffer = AudioOffer(callId, it.receiver, attempt.takeIf { audioRouteV2 })
                        }
                        reportAudioSetup("Call audio offer queued; waiting for the receiver")
                        val downlink = if (lanPcmNegotiated) "pcm10" else if (pairedDownlink) "opus40" else "opus20"
                        ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_OFFERED,
                            "route=${if (routePlan?.normal == false) "redirect" else "normal"}, attempt=$attempt, " +
                                "media=${media.wire}, downlink=$downlink, uplink=${if (uplink) "opus20" else "off"}")
                        awaitAudioRoute(AUDIO_RECEIVER_TIMEOUT_MS)
                    } else stopAudio(restart = true)
                } finally {
                    key.fill(0)
                }
            }
        }

        override fun onRouteActive(attempt: Int, readiness: Int, mode: Int) {
            handler.post {
                val id = audioCall ?: return@post
                if (attempt != audioAttempt || readiness != audioReadiness || readiness <= 0 ||
                    !audioPublished || recoveringCall != null || relayedCall != id || handsetAudioCall == id) return@post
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
                if (supportsHandsetAudioIsolation() && RelayState.realAudioTest.trial?.callId != id) silentRecoveryCall = id
                audioPathEvidence.clear()
                if (cocRecovery?.call == id) cocRecovery = null
                val stableAt = SystemClock.elapsedRealtime() + AUDIO_ROUTE_STABLE_MS
                audioRetryBudget.routeActive(id, stableAt)
                activeAudioRoute = route
                recordCalibration("active")
                val plan = routePlan
                rememberRouteAt = if (plan?.canRemember == true && plan.normal == (mode == AudioBridge.MODE_IN_CALL))
                    stableAt else Long.MAX_VALUE
                automaticUplinkConfirmed = UplinkHealth.confirmed(this@RelayService, redirect = mode == AudioBridge.MODE_REDIRECT)
                val hearingMode = if (mode == AudioBridge.MODE_REDIRECT) RealCallAudioTest.Mode.REDIRECT else RealCallAudioTest.Mode.NORMAL
                automaticBothHeard = UplinkHealth.heard(this@RelayService, hearingMode) == RealCallAudioTest.Result.BOTH
                clearAudioDeadline()
                reportAudioSetup("Call audio active in $route mode")
                ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ACTIVE, "mode=$route, attempt=$attempt")
                if (calibration.running && calibration.callId == id) {
                    calibration.active(id, SystemClock.elapsedRealtime())
                    RelayState.set(RelayState.current)
                    handler.postDelayed({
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
                            calibration.running && calibration.callId == id) stopAudio(reason = "Audio calibration timed out.")
                    }, CallAudioCalibration.ATTEMPT_MS)
                }
            }
        }

        override fun onAudioStopped(attempt: Int, reason: String?, routeFailed: Boolean, uplinkReception: String?) {
            handler.post {
                val callId = audioCall?.takeIf { attempt == audioAttempt } ?: return@post
                uplinkReception?.let { RelayState.lastUplinkReception = it }
                val restart = restartAudioAfterStop
                val failed = reason != null && !stoppingAudio
                endCalibrationReport()
                val route = activeAudioRoute ?: if (routePlan?.normal == false) "redirect" else "normal"
                if (reason != null) ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_FAILED,
                    "$reason, attempt=$attempt, routeFailed=$routeFailed, route=$route")
                else ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ENDED, "route=$route, attempt=$attempt")
                stoppingAudio = false
                restartAudioAfterStop = null
                releaseCallSetupWakeLock()
                clearAudioDeadline()
                audioCall = null
                audioReadiness = 0
                audioCommitted = false
                audioPublished = false
                closeLanAudio()
                transport?.setAudioActive(false)
                if (calibration.running && calibration.callId == callId) {
                    val audioUnavailable = reason == AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE
                    if (calibrationCallActive(callId) && reason != AudioBridge.HANDSET_ISOLATION_FAILED &&
                        recoveringCall == null && !audioUnavailable) {
                        calibration.advance()
                        if (calibration.running) {
                            pinnedMedia = null
                            routePlan = null
                            sendAudioState(callId, retrying = true)
                            startAudio(callId)
                        } else stopReceiverAudio(callId)
                    } else {
                        calibration.fail(callId, audioUnavailable)
                        if (recoveringCall == null) stopReceiverAudio(callId, reason ?: HANDSET_AUDIO_MESSAGE)
                    }
                    RelayState.set(RelayState.current)
                    return@post
                }
                if (reason == AudioBridge.HANDSET_ISOLATION_FAILED ||
                    (failed && reason == AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE)) {
                    cocRecovery = null
                    manualMediaRetry = null
                    pinnedMedia = null
                    clearAudioRetry()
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
                    val alternate = plan?.alternate()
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
                        Log.i("EzcallRelay", "Trying the other SIM audio route after an Android route failure")
                        ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.AUDIO_ROUTE_SWITCH,
                            "to=${if (alternate.normal) "normal" else "redirect"}")
                    }
                    sendAudioState(callId, retrying = true)
                    scheduleAudioRetry(callId, if (alternate != null) AUDIO_ALTERNATE_ROUTE_RETRY_MS else restart ?: AUDIO_RETRY_MS)
                    return@post
                }
                if (reason != null) {
                    RelayState.realAudioTest.trial?.takeIf { it.callId == callId }?.let {
                        failedAudioTrial = it.id
                    }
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
            handler.post {
                val id = audioCall ?: return@post
                if (audioCommitted && audioPublished && attempt == audioAttempt && readiness == audioReadiness &&
                    id != handsetAudioCall) {
                    val queued = if (pinnedMedia?.second == CallMedia.WIFI) {
                        if (lanPcmNegotiated && !lanPcm) false else lanAudio?.send(packet, expires) == true
                    } else sendBluetoothAudio(packet, expires)
                    if (!queued) return@post
                    val downlinkSubmitted = audioPathEvidence.any { it.direction == "downlink_sent" }
                    if (downlinkSubmitted) audioRetryBudget.downlink(id, readyAt)
                    if (readyAt >= rememberRouteAt && UplinkHealth.canLearnRoute(downlinkSubmitted,
                            audioPathEvidence.any { it.direction == "uplink_received" },
                            automaticUplinkConfirmed, automaticBothHeard)) {
                        rememberRouteAt = Long.MAX_VALUE
                        routePlan?.let { plan ->
                            owner.claim?.takeIf { it.call == id }?.let {
                                UplinkHealth.rememberAutomaticRoute(this@RelayService, it.receiver, plan.normal)
                            }
                            Log.i("EzcallRelay", "Remembered ${if (plan.normal) "Normal" else "Redirect"} for the next SIM call")
                        }
                    }
                }
            }
        }

        override fun onUplinkCheck(attempt: Int, result: Int, mode: Int) {
            handler.post {
                if (stopped || attempt != audioAttempt || !audioCommitted) return@post
                val saved = UplinkHealth.save(this@RelayService, result, mode)
                if (calibration.running && saved == UplinkHealth.Result.REACHED) {
                    val id = audioCall ?: return@post
                    if (calibration.route?.normal == (mode == AudioBridge.MODE_IN_CALL)) {
                        val reachedBefore = calibration.uplinkReached
                        if (calibration.reached(id, SystemClock.elapsedRealtime())) confirmCalibration(id)
                        else if (!reachedBefore && calibration.uplinkReached) recordCalibration("active")
                    }
                }
                if (saved == UplinkHealth.Result.REACHED &&
                    activeAudioRoute == if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal") {
                    automaticUplinkConfirmed = true
                }
                Log.i("EzcallRelay", "Uplink check: $saved")
                ConnectionJournal.record(this@RelayService, ConnectionJournal.Code.UPLINK_CHECK,
                    "result=$saved, mode=${if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal"}, attempt=$attempt")
                RelayState.setAudio(RelayState.audio)
            }
        }

        override fun onTrialMode(attempt: Int, id: Int, mode: Int) {
            handler.post {
                if (!stopped && attempt == audioAttempt && RelayState.realAudioTest.observe(id, mode)) RelayState.set(RelayState.current)
            }
        }
    }

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> publishSenderStatus()
                Intent.ACTION_SCREEN_OFF -> callAudioBubble.hide()
                Intent.ACTION_USER_PRESENT -> updateCallAudioBubble(RelayState.current.connected)
                BluetoothAdapter.ACTION_STATE_CHANGED -> openTransport()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        ?: return
                    val linkType = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                    transport?.onAclDisconnected(device, linkType)
                }
                TelephonyManager.ACTION_PHONE_STATE_CHANGED, ACTION_SUBSCRIPTION_PHONE_STATE -> handleCall(intent)
                Telephony.Sms.Intents.SMS_RECEIVED_ACTION -> handleSms(intent)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stopped) return START_NOT_STICKY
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
            reloadCredentials()
            started = true
            ConnectionJournal.relayStarted(this)
            listen()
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
            }
            RelayState.refreshSharing = ::refreshSharing
            RelayState.useHandsetAudio = { useHandsetAudio(it) }
            snapshotSharing = readableData()
            snapshotLiveSms = liveSmsAllowed()
            snapshotCallHistory = readableCallHistory()
            RelayState.simulateCall = ::startAudioTest
            if (records.isEmpty() || intent?.action == ACTION_ADD_RECEIVER) beginPairing()
            openTransport()
            restoreLegacyRing()
        } catch (_: Exception) {
            stopWith("Could not start relay. Check Bluetooth and Nearby devices permissions.")
        }
        return if (stopped) START_NOT_STICKY else START_STICKY
    }

    private fun openTransport() {
        if (!started || stopped) return
        if (!hasBluetoothPermissions(this)) {
            stopWith("Nearby devices permission is needed to resume the relay.")
            return
        }
        handler.removeCallbacks(retryTransport)
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null) {
            stopWith("Bluetooth LE advertising is unavailable.")
            return
        }
        if (!adapter.isEnabled) {
            if (transport != null) ConnectionJournal.record(this, ConnectionJournal.Code.BLUETOOTH_OFF)
            closeTransport()
            retryDelay = INITIAL_RETRY_MS
            startVisible()
            publishLinks("Waiting for Bluetooth to turn on.")
            return
        }
        if (transport != null) return
        if (adapter.bluetoothLeAdvertiser == null) {
            stopWith("Bluetooth LE advertising is unavailable.")
            return
        }
        publishLinks("Starting Bluetooth")
        try {
            val peripheral = Peripheral(this, handler, ::selectCredential,
                onReady = ::authenticated,
                onAudioAvailabilityChanged = {
                    sendCapabilities(it.id)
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
                onUnsupported = { stopWith("Bluetooth LE advertising is unavailable.") },
                onAudioSent = { media ->
                    noteAudioPath(if (media == CallMedia.COC) AudioPathEvidence.COC_DOWNLINK
                        else AudioPathEvidence.BLE_DOWNLINK)
                },
                onAudioDelivery = {
                    if (simulatedCall != null) RelayState.testLog?.add(it)
                    else RelayState.lastAudioDelivery = it
                },
                testLog = { RelayState.testLog.takeIf { simulatedCall != null } }
            )
            transport = peripheral
            peripheral.selectAudioReceiver(owner.claim?.receiver)
            peripheral.start(this)
        } catch (_: RuntimeException) {
            recoverTransport("Retrying Bluetooth discovery.")
        }
    }

    private fun recoverTransport(message: String) {
        ConnectionJournal.record(this, ConnectionJournal.Code.BLE_SERVER_RESTART, message)
        closeTransport()
        if (stopped) return
        startVisible()
        publishLinks(message)
        handler.removeCallbacks(retryTransport)
        handler.postDelayed(retryTransport, retryDelay)
        retryDelay = nextRetryDelay(retryDelay)
    }

    private fun closeTransport() {
        val old = transport ?: return
        transport = null
        advertised = false
        old.stop()
        liveLinks.toList().forEach(::disconnected)
        pendingForget.clear()
        resetLink()
    }

    private fun listen() {
        val actions = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(events, actions, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(events, actions)
        registered = true
        Log.i("EzcallSms", "sender listening sdk=${Build.VERSION.SDK_INT} sharing=${Feature.SMS.optedIn(this)} " +
            "receivePermission=${hasPermission(permission.RECEIVE_SMS)} readPermission=${hasPermission(permission.READ_SMS)} " +
            "defaultSmsApp=${Telephony.Sms.getDefaultSmsPackage(this) == packageName}")
        val callActions = IntentFilter(ACTION_SUBSCRIPTION_PHONE_STATE).apply {
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, events, callActions, permission.MODIFY_PHONE_STATE, null,
            ContextCompat.RECEIVER_EXPORTED)
        val status = IntentFilter(ACTION_SMS_SENT).apply {
            addDataScheme("xcall-sms")
        }
        ContextCompat.registerReceiver(this, smsSent, status, ContextCompat.RECEIVER_NOT_EXPORTED)
        smsReceiverRegistered = true
        runCatching { smsOutbox.arm() }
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
        stopAudio(reason = HANDSET_AUDIO_MESSAGE)
        publishCall(current.copy(state = "ended"))
        startVisible(RelayState.current.connected)
        return true
    }

    private fun restoreHandsetAudio(id: String) {
        if (silentRecoveryCall == id) silentRecoveryCall = null
        if (recoveringCall?.id == id) recoveringCall = null
        callAudio?.end(restoreHandset = true)
    }

    private fun reloadCredentials() {
        val replacements = pairings.credentials().map { (record, key) -> ReceiverCredential(record.id, key, record.legacy) }
        credentials.forEach { it.key.fill(0) }
        credentials = replacements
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
                reloadCredentials()
            }.isSuccess
            if (!saved) return false
        }
        liveLinks.add(link)
        if (joining) finishPairing(stopWhenEmpty = false)
        handler.post {
            if (transport?.isCurrent(link) != true) return@post
            publishLinks()
            startVisible(connected = true)
            sendLegacyEndReceipt(link.id)
            sendCapabilities(link.id)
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
                call?.takeUnless { it.id == handsetAudioCall }
                    ?.let { publishCall(it.withCallerSharing(Feature.CALLER.active(this)), link.id) }
            }
            simulatedCall?.let { publishCall(it, link.id, simulated = true) }
        }
        return true
    }

    private fun publishLinks(detail: String? = null) {
        val connected = transport?.links().orEmpty().map { it.id }.toSet()
        val receivers = runCatching { pairings.records() }.getOrDefault(emptyList()).map {
            it.device(connected = it.id in connected)
        }
        RelayState.set(RelayState(running = !stopped, connected = connected.isNotEmpty(),
            qr = enrollment?.takeIf { advertised }?.key?.let { PairKey.qr(it) }, detail = detail,
            tested = connected.isNotEmpty() && RelayState.current.tested,
            pairingExpiresAt = pairingExpiresAt.takeIf { enrollment != null }, receivers = receivers))
    }

    private fun disconnected(link: ReceiverLink) {
        liveLinks.remove(link)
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
        snapshots.values.forEach { it.lan?.close() }
        snapshots.clear()
        watchingLinks.clear()
    }

    private fun callLinkDisconnected(link: ReceiverLink) {
        val claim = owner.claim?.takeIf { it.receiver == link.id }
        val changed = usingNativeCalls && !link.persistentCall &&
            nativeCalls.clearReceiver(link.id, except = claim?.call)
        if (claim != null) resetCallLink(link.persistentCall)
        if (usingNativeCalls && (changed || claim != null)) refreshNativeCalls()
    }

    private fun resetCallLink(persistent: Boolean) {
        cocRecovery = null
        closeLanAudio()
        val simulation = simulatedCall?.takeIf { it.state == "active" }
        val tracked = call?.takeIf { it.id == relayedCall && (it.canRecoverCallLink || it.id == answeringCall) }
        val dialing = pendingDial?.takeIf { it.id == owner.claim?.call && SystemClock.elapsedRealtime() < it.deadline }
        val callId = simulation?.id ?: tracked?.id ?: dialing?.id
        if (!stopped && callId != null) {
            if (recoveringCall?.id == callId) return
            pauseAudioRoute(tracked?.id)
            if (simulation != null) RelayState.testStage(TestCallReport.Stage.RECONNECTING)
            val recovery = CallRecovery(callId, SystemClock.elapsedRealtime(),
                persistent = persistent && simulation == null && (tracked?.canRecoverCallLink == true || dialing != null))
            recoveringCall = recovery
            if (!recovery.persistent) handler.postDelayed({
                if (recoveringCall !== recovery) return@postDelayed
                abandonRecovery()
                if (usingNativeCalls) refreshNativeCalls()
            }, CallRecovery.WINDOW_MS)
            return
        }
        if (persistent && !stopped && usingNativeCalls) {
            stopAudio()
            return
        }
        abandonRecovery()
    }

    private fun abandonRecovery() {
        recoveringCall = null
        stopSimulation(TestCallReport.Stage.LINK_LOST)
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
        if (recoveringCall?.id == id) recoveringCall = null
        if (wifiFallbackCall == id) wifiFallbackCall = null
        if (calibration.running && calibration.callId == id) {
            endCalibrationReport()
            calibration.fail(id)
            RelayState.set(RelayState.current)
        }
        if (audioRetry?.callId == id) clearAudioRetry()
        if (pinnedMedia?.first == id) pinnedMedia = null
        if (cocRecovery?.call == id) cocRecovery = null
        if (manualMediaRetry == id) manualMediaRetry = null
        owner.release(id)
        transport?.selectAudioReceiver(owner.claim?.receiver)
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
            .put("end_call", (usingNativeCalls || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) &&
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
            .put("active_call_id", (simulatedCall ?: call?.takeUnless { it.id == handsetAudioCall || it.state == "ended" })?.id.orEmpty())
            .put("audio", advertisedAudioMode().wire)
            .put("texts", texts || liveSmsAllowed())
            .put("incremental_sync", true)
            .put("sms_status", true)
            .put("sms_message_id", true)
            .put("sms_workflow", 1)
            .put("sms_read_write", runCatching { SenderSmsInbox(this).canWrite() }.getOrDefault(false))
            .put("sms_delete", runCatching { SenderSmsInbox(this).canDelete() }.getOrDefault(false))
            .put("call_decline_sms", usingNativeCalls &&
                calls && hasPermission(permission.ANSWER_PHONE_CALLS) && Feature.CALLER.active(this) &&
                Feature.SEND_SMS.active(this))
            .put("sms_schedule", Feature.SEND_SMS.active(this))
            .put("contacts", contacts)
            .put("call_history", readableCallHistory())
            .put("contact_write", SenderContacts.allowed(this))
            .put("send_sms", Feature.SEND_SMS.active(this))
        if (liveLinks.any { it.id == receiver && it.supportsSmsLan }) packet.put(LanSmsSync.CAPABILITY, true)
        transport?.sendTo(receiver, packet)
    }

    private fun readableCallHistory() = Feature.CALLS.active(this) && Feature.CALL_HISTORY.active(this)

    private fun readableData() =
        (Feature.SMS.active(this) && hasPermission(permission.READ_SMS)) to Feature.CONTACTS.active(this)

    private fun liveSmsAllowed() = Feature.SMS.optedIn(this) && hasPermission(permission.RECEIVE_SMS)

    private fun publishSenderStatus(receiver: String? = null) {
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
        if (Feature.SEND_SMS.active(this) || Feature.CONTROL.active(this)) {
            val routes = SenderSim(this).routes
            if (routes.lines.isNotEmpty() || routes.configured != null) packet.put("sim_routes", routes.packet())
        }
        if (allowed) {
            packet.put("network_ready", networkStatus?.opt("network_ready"))
            packet.put("wifi_tools", networkStatus?.opt("wifi_tools")).put("wifi", networkStatus?.opt("wifi"))
            for (setting in SenderNetwork.entries) packet.put(setting.field, networkStatus?.opt(setting.field))
        }
        val serialized = packet.toString()
        if (receiver != null) transport?.sendTo(receiver, packet)
        else if (serialized != lastSenderStatus && transport?.send(packet) == true) lastSenderStatus = serialized
    }

    private fun scheduleStatusPoll() {
        handler.removeCallbacks(statusPoll)
        if (!stopped && RelayState.current.connected) handler.postDelayed(statusPoll, 15_000L)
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
    private class DataWatch(val started: Long, val alerted: MutableSet<String> = mutableSetOf())
    private val watchingLinks = mutableMapOf<ReceiverLink, DataWatch>()
    private val notifyDataChanged = Runnable {
        dataChangePending = false
        if (!stopped && (readableData() != (false to false) || readableCallHistory())) {
            val packet = JSONObject().put("type", "sync_changed")
            val queued = watchingLinks.keys.count { transport?.sendTo(it.id, packet) == true }
            Log.d("EzcallSms", "sender sync_changed queued=$queued watchers=${watchingLinks.size}")
        }
    }
    private val relayRecentSms = Runnable {
        val channel = transport ?: return@Runnable
        if (stopped || watchingLinks.isEmpty() || !readableData().first) return@Runnable
        val since = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(3)
        worker.execute {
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
    private val smsSent = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sending = outgoingSms ?: return
            val (token, index) = intent.data?.pathSegments?.takeIf { it.size == 2 } ?: return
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
                }
                handler.postDelayed({ finishConfirmation(null) }, 2_000)
                worker.execute {
                    val messageID = runCatching { SenderSmsInbox(this@RelayService).sentMessageID(row, sending.number, sending.body) }.getOrNull()
                    handler.post { finishConfirmation(messageID) }
                }
            } else {
                outgoingSms = null
                completeSms(sending.receiver, sending.id, error)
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

    private fun handleRequest(link: ReceiverLink, message: JSONObject) {
        val type = message.opt("type") as? String ?: error("Invalid request")
        val id = message.opt("id") as? String ?: error("Missing request ID")
        require(id.length == 36 && UUID.fromString(id).toString().equals(id, ignoreCase = true))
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
            "network_set" -> {
                val setting = SenderNetwork.fromField(message.opt("setting") as? String)
                val enabled = message.opt("enabled") as? Boolean
                if (radioCommand != null || setting == null || enabled == null || !setting.supports(enabled) ||
                    networkStatus?.opt(setting.field) !is Boolean) {
                    sendNetworkResult(link, id, false)
                } else {
                    refreshNetwork(id, setting.command(enabled), link)
                }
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
                    wantsLan = link.supportsSmsLan && message.opt(LanSmsSync.CAPABILITY) == true)
            }
            "contact_save" -> saveContact(link, id, message)
            "call_control" -> controlNativeCall(callId, receiver, message.opt("action") as? String)
            "call_answer" -> answer(callId, receiver)
            "ring_presented" -> if (usingNativeCalls && Feature.CALLS.active(this) &&
                controlAllowed(permission.ANSWER_PHONE_CALLS)) SenderInCallService.current?.receiverPresentedRing(callId)
            "call_end" -> hangUp(callId, receiver)
            "audio_retry_support" -> link.supportsAudioRetry = true
            "audio_calibration_played" -> {
                if (owner.owns(callId, receiver) && audioCall == callId && audioCommitted &&
                    message.optInt("audio_session") == audioAttempt && message.optInt("ready_id") == audioReadiness) {
                    val playedBefore = calibration.downlinkPlayed
                    if (calibration.played(callId, SystemClock.elapsedRealtime())) confirmCalibration(callId)
                    else if (!playedBefore && calibration.downlinkPlayed) recordCalibration("active")
                }
            }
            "call_resume" -> {
                val held = link.persistentCall && usingNativeCalls && nativeCalls.receiverOwns(callId, receiver) &&
                    nativeCalls.stateOf(callId) == "held"
                if (held) {
                    if (transport?.sendTo(receiver, PhoneData.packet("call_resumed", callId).put("audio", false)) == true &&
                        recoveringCall?.id == callId) recoveringCall = null
                } else if (owner.owns(callId, receiver)) resumeCall(callId, receiver, message.optString("audio") == "1")
                else sendCallError(callId, "This call is unavailable on this device.", receiver)
            }
            "test_audio_heard" -> {
                if (owner.owns(callId, receiver) && simulatedCall?.id == id && simulatedCall?.state == "active") {
                    RelayState.testCall?.let {
                        RelayState.reportTest(it.copy(playbackConfirmed = true, playbackConfirmedManually = true))
                    }
                }
            }
            "test_audio_status" -> {
                if (!owner.owns(callId, receiver) || simulatedCall?.id != id || simulatedCall?.state != "active") return
                val name = message.optString("step")
                val step = ReceiverTestStep.entries.firstOrNull { it.name == name } ?: return
                val report = RelayState.testCall ?: return
                if ((step == ReceiverTestStep.ECHO_HEARD || step == ReceiverTestStep.ECHO_PLAYED) && !report.echoQueued) return
                val elapsed = message.optLong("elapsed_ms", -1L).takeIf { it in 0..120_000 }
                val prefix = if (elapsed == null) "Receiver: " else "Receiver +$elapsed ms · "
                RelayState.testLog?.record(step, prefix)
                when (step) {
                    ReceiverTestStep.CUE_PLAYED -> RelayState.reportTest(report.copy(playbackConfirmed = true))
                    ReceiverTestStep.MIC_SIGNAL -> RelayState.reportTest(report.copy(microphoneSignal = true))
                    ReceiverTestStep.ECHO_PLAYED, ReceiverTestStep.ECHO_HEARD -> RelayState.reportTest(report.copy(echoConfirmed = true))
                    else -> Unit
                }
                if (step in setOf(ReceiverTestStep.CUE_PLAYED, ReceiverTestStep.MIC_SIGNAL, ReceiverTestStep.ECHO_PLAYED) &&
                    RelayState.testCall?.verified == true) stopSimulation()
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
                    } else if (!ready && revision > 0 && revision == audioReadiness) {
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
            "call_dtmf" -> {
                val digit = (message.opt("digit") as? String)?.singleOrNull()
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
            else -> error("Unsupported request")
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
        if (handsetAudioCall == id) {
            sendCallError(id, "This call is unavailable on this device.", receiver)
            return
        }
        simulatedCall?.takeIf { it.id == id && it.state == "ringing" }?.let {
            if (acquireCall(id, receiver)) answerSimulation(it)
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

    private fun hangUp(id: String, receiver: String) {
        if (handsetAudioCall == id) return
        val testCall = simulatedCall?.takeIf { it.id == id }
        if (usingNativeCalls && testCall == null) {
            if (canceledNativeDial?.let { it.dial.id == id && it.receiver == receiver } == true) return
            val dial = pendingDial
            if (owner.owns(id, receiver) && dial?.canCancel(id, call, SystemClock.elapsedRealtime()) == true) {
                canceledNativeDial = CanceledDial(dial, receiver)
                pendingDial = null
                releaseCallSetupWakeLock()
            } else if (controlAllowed(permission.ANSWER_PHONE_CALLS)) {
                if (!nativeCalls.end(id, receiver)) {
                    sendCallError(id, "This call is unavailable on this device.", receiver)
                }
            }
            return
        }
        if (testCall == null) {
            endLegacyCall(id, receiver)
            return
        }
        if (!owner.owns(id, receiver)) {
            if (testCall.state != "ringing") {
                sendCallError(id, "This call is unavailable on this device.", receiver)
                return
            }
            if (!acquireCall(id, receiver)) return
        }
        RelayState.testLog?.add("Sender handling call_end: state=${testCall.state}")
        if (testCall.state == "ringing") stopSimulation(TestCallReport.Stage.NO_ANSWER)
        else stopSimulation()
    }

    @Suppress("DEPRECATION")
    private fun endLegacyCall(id: String, receiver: String) {
        if (endingLegacyCall?.callId == id || sendLegacyEndReceipt(receiver, id)) return
        val current = call
        val canManage = owner.owns(id, receiver) || (current?.state == "ringing" && owner.claim == null)
        // shortcut: the platform only exposes the foreground call without the Phone role. Use InCallService for multiple calls.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && controlAllowed(permission.ANSWER_PHONE_CALLS) &&
            canManage && ambiguousLegacyCall != id && current != null &&
            current.matchesLegacyForeground(id, legacyCallStates()) && !SenderInCallService.emergency(this, current.address) &&
            runCatching { getSystemService(TelecomManager::class.java).endCall() }.getOrDefault(false)) {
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

    private fun sendLegacyEndReceipt(receiver: String, callId: String? = null): Boolean {
        val receipt = lastLegacyEnd?.takeIf { it.matches(receiver, callId, SystemClock.elapsedRealtime()) } ?: return false
        val channel = transport ?: return false
        if (channel.links().none { it.id == receiver && it.supportsEndReceipt }) return false
        return channel.sendTo(receiver, PhoneData.packet("call_end_confirmed", receipt.callId)).also {
            if (it) Log.i("EzcallRelay", "Cellular call end confirmation queued")
        }
    }

    private fun resumeCall(id: String, receiver: String, wantsAudio: Boolean) {
        val recovery = recoveringCall
        val simulation = simulatedCall?.let { it.id == id && it.state == "active" } == true
        val tracked = call?.takeIf { it.id == id && it.id == relayedCall && it.canRecoverCallLink }
        val relayed = tracked != null &&
            Feature.CALLS.active(this) && Feature.CONTROL.active(this)
        if (recovery == null && (simulation || relayed)) return
        if (recovery?.accepts(id, SystemClock.elapsedRealtime()) != true || (!simulation && !relayed)) {
            sendCallError(id, "The call is no longer available on the receiving phone.")
            return
        }
        val channel = transport ?: return
        val media = pinnedMedia?.takeIf { it.first == id }?.second
        val restartSimulationOnWifi = wantsAudio && simulation && media == CallMedia.WIFI
        val audio = wantsAudio && !restartSimulationOnWifi && mediaPayloadLimit(channel, media) > 0 &&
            (if (simulation) simulatedAudio != null else tracked?.state == "active" && audioCall == id && audioPublished &&
                !audioRouteV2 && !channel.supportsAudioRouteV2())
        if (!channel.sendTo(receiver, PhoneData.packet("call_resumed", id).put("audio", audio))) return
        recoveringCall = null
        Log.i("EzcallRelay", "Bluetooth call recovered; retained audio=$audio")
        if (audio && simulation && media != null) {
            channel.selectMedia(media)
            channel.setAudioActive(true)
        }
        else if (audio) awaitAudioRoute(AUDIO_RECEIVER_TIMEOUT_MS)
        else if (restartSimulationOnWifi) {
            simulatedCall?.let { answerSimulation(it, CallMedia.WIFI) }
            return
        }
        else if (simulation) {
            stopSimulation(TestCallReport.Stage.NO_AUDIO)
            return
        }
        else if (tracked?.state == "active") {
            audioRetryBudget.reset()
            if (audioCall == null) startAudio(id)
            else stopAudio(restart = true, retryDelayMs = 0)
        }
        if (simulation) RelayState.testStage(if (audio) TestCallReport.Stage.AUDIO else TestCallReport.Stage.NO_AUDIO)
    }

    private fun dial(id: String, receiver: String, address: String, requestedSim: Any?) {
        val number = dialable(address)
        val waiting = pendingDial?.takeIf { SystemClock.elapsedRealtime() < it.deadline }
        when {
            number == null || SenderInCallService.emergency(this, number) -> sendCallError(id, "That number can't be dialed.", receiver)
            UssdMenu.resemblesCode(number) -> sendCallError(id, "Use Carrier code (USSD) in Phone Tools to send this code.", receiver)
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
                stopSimulation(TestCallReport.Stage.PHONE_BUSY)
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

    private fun advertisedAudioMode() =
        callAudio?.status?.takeIf { CallAudio.Setup.enabled(this) } ?: CallAudio.Status.NONE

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
                outgoingSms = sending
                val sent = runCatching {
                    for (part in parts.indices) {
                        val intent = Intent(ACTION_SMS_SENT).setPackage(packageName)
                            .setData(Uri.parse("xcall-sms://sent/${sending.token}/$part"))
                        // Allow the platform to return the exact SMS provider URI in its result.
                        val flags = PendingIntent.FLAG_ONE_SHOT or
                            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                        callbacks += PendingIntent.getBroadcast(this, 0, intent, flags)
                    }
                    manager.sendMultipartTextMessage(number, null, parts, callbacks, null)
                }.isSuccess
                if (!sent) {
                    outgoingSms = null
                    callbacks.forEach(PendingIntent::cancel)
                    completeSms(receiver, id, "Android could not send the SMS. Check the SIM and permissions.")
                    return
                }
                handler.postDelayed({
                    if (outgoingSms !== sending || sending.confirming) return@postDelayed
                    outgoingSms = null
                    callbacks.forEach(PendingIntent::cancel)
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
        if (owner.claim?.call != id || audioRetry?.callId == id) return
        clearAudioRetry()
        if (!supportsPstnCallAudio() || !CallAudio.Setup.enabled(this) || handsetAudioCall == id) {
            transport?.sendToAudio(PhoneData.packet("audio_stop", id).put("message", HANDSET_AUDIO_MESSAGE))
            return
        }
        if (RelayState.realAudioTest.trial?.let { it.callId == id && it.id == failedAudioTrial } == true) return
        if (recoveringCall != null) {
            if (recoveringCall?.id == id && silentRecoveryCall != id) pauseAudioRoute(id)
            return
        }
        val channel = transport ?: return
        if (audioCall == id || usingNativeCalls && audioCall != null) return
        if (!audioRetryBudget.start(id)) return
        val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
        val pinned = pinnedMedia?.takeIf { it.first == id }?.second
        val peer = channel.audioLink()?.takeIf { owner.owns(id, it.id) }
        val preference = peer?.let { UplinkHealth.mediaPreference(this, it.id) } ?: CallAudio.Setup.mediaPreference(this)
        if (preference.usesCoC || calibration.phase == CallAudioCalibration.Phase.WAITING) channel.offerCoC()
        if (peer != null && calibration.accepts(peer.id, call?.let { !it.fromReceiver && it.direction != "out" } == true) &&
            calibrationCallActive(id) && simulatedCall == null) {
            val paths = listOfNotNull(
                CallMedia.COC.takeIf { channel.coCReady() },
                CallMedia.GATT.takeIf { mediaPayloadLimit(channel, it) > 0 },
                CallMedia.WIFI.takeIf { wifiMediaSupported(channel) }
            )
            val preferred = preference.select(CallMedia.COC in paths, CallMedia.GATT in paths, CallMedia.WIFI in paths)
            val candidates = if (channel.supportsAudioRouteV2()) CallAudioCalibration.candidates(
                listOfNotNull(preferred) + paths,
                normalFirst = CallAudio.Setup.normalCallMode(this) ||
                    UplinkHealth.preferredAutomaticRouteIsNormal(this, peer.id) != false,
                redirect = supportsHandsetAudioIsolation() && !firmware.automaticNormalOnly,
                compareModesPerTransport = firmware.compareCalibrationModesPerTransport
            ) else emptyList()
            calibration.bind(id, candidates, tryOtherModeOnMissingUplink = firmware.tryOtherCalibrationModeOnMissingUplink)
            RelayState.set(RelayState.current)
        }
        val testing = calibration.callId == id
        if (testing) {
            while (calibration.route?.let { mediaPayloadLimit(channel, it.media) == 0 } == true) calibration.advance()
            if (!calibration.running) {
                stopReceiverAudio(id)
                RelayState.set(RelayState.current)
                return
            }
        }
        val fixed = if (testing) calibration.route else peer?.let { UplinkHealth.calibration(this, it.id) }
        val allowHybridRecovery = peer != null && channel.supportsAudioRouteV2() && canRetryAudio(id)
        fun selectMedia() = fixed?.media?.takeIf { testing } ?: CoCGattRecovery.selectForAttempt(preference, pinned, channel.coCReady(),
            mediaPayloadLimit(channel, CallMedia.GATT), wifiMediaSupported(channel), allowHybridRecovery,
            preferred = fixed?.media?.takeUnless { it == CallMedia.WIFI && wifiFallbackCall == id })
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
        if (pinned == CallMedia.COC && media == CallMedia.GATT && peer != null) recordGattRecovery(id, peer)
        pinnedMedia = id to media
        channel.selectMedia(media)
        val trial = if (testing) null else RelayState.realAudioTest.bind(id)
        val isolationSupported = supportsHandsetAudioIsolation()
        val normalRequested = CallAudio.Setup.normalCallMode(this)
        val manualMode = if (testing) null else peer?.let { UplinkHealth.overrides(this, it.id).mode }
        val normalOnly = !isolationSupported || (normalRequested && manualMode == null)
        val learnedNormal = UplinkHealth.preferredAutomaticRouteIsNormal(this, peer?.id)
        if (trial != null) RelayState.set(RelayState.current)
        callSetupWakeLock.acquire(AUDIO_SETUP_TIMEOUT_MS)
        audioCall = id
        audioAttempt++
        audioRouteV2 = channel.supportsAudioRouteV2()
        audioReadiness = 0
        lastAudioReadiness = 0
        audioCommitted = false
        audioPublished = false
        val plan = routePlan?.takeIf { it.callId == id } ?:
            (fixed?.takeIf { testing }?.let { CallAudioRoute(id, it.normal, canSwitch = false, canRemember = false) } ?:
                CallAudioRoute.initial(id, normalOnly, trial?.mode,
                    Build.MODEL, Build.VERSION.INCREMENTAL, learnedNormal,
                    calibratedNormal = fixed?.normal,
                    manualNormal = manualMode?.let { it == RealCallAudioTest.Mode.NORMAL })).also {
                routePlan = it
                RelayState.lastAudioDelivery = null
                RelayState.lastUplinkReception = null
                RelayState.lastAudioSetup = null
            }
        Log.i("EzcallRelay", "Opening ${if (plan.normal) "Normal" else "Redirect"} SIM audio over ${media.wire}")
        audioPathEvidence.clear()
        activeAudioRoute = null
        val selection = when {
            testing -> "calibration"
            trial != null -> "guided"
            !isolationSupported -> "platform_normal"
            manualMode == RealCallAudioTest.Mode.REDIRECT -> "manual_redirect"
            normalRequested || manualMode == RealCallAudioTest.Mode.NORMAL -> "manual_normal"
            firmware.automaticNormalOnly -> "firmware_normal"
            !plan.canSwitch && plan.canRemember -> "fallback"
            fixed != null -> "saved_calibration"
            learnedNormal != null -> "learned"
            else -> "automatic"
        }
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_ATTEMPT,
            "route=${if (plan.normal) "normal" else "redirect"}, guided=${trial != null || testing}, attempt=$audioAttempt" +
                ", selection=$selection" +
                (trial?.let { ", trial=${it.id}" } ?: ""))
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
        val directOpus = NativeCallOpus.preferred(media, channel.supportsLibOpusDownlink(), guided = trial != null || testing)
        val pairedDownlink = !directOpus && channel.supportsAudioPairs() && firmware.allowsPairedDownlink(media)
        audio.begin(id, audioAttempt, payloadLimit, media, supportsPairs = pairedDownlink,
            normal = plan.normal, trial = trial, lanPcm = media == CallMedia.WIFI && channel.supportsLanPcm(),
            calibration = testing,
            isolateHandset = isolationSupported && trial == null,
            directOpus = directOpus)
        startVisible(RelayState.current.connected)
    }

    private fun wifiMediaSupported(channel: Peripheral) =
        channel.supportsPinnedMedia() && channel.supportsAudioRouteV2() && channel.supportsLanAudio()

    private fun chooseMedia(channel: Peripheral, preference: CallMediaPreference) =
        preference.select(channel.coCReady(), channel.audioReady(), wifiMediaSupported(channel))

    private fun mediaPayloadLimit(channel: Peripheral?, media: CallMedia?) = when {
        channel == null -> 0
        media == CallMedia.COC && channel.coCReady() -> BleAudioChannel.PAYLOAD_LIMIT
        media == CallMedia.WIFI && wifiMediaSupported(channel) -> BleAudioChannel.PAYLOAD_LIMIT
        media == CallMedia.GATT && channel.audioReady() -> channel.audioPayloadLimit()
        else -> 0
    }

    internal class CoCGattRecovery(val call: String, val peer: ReceiverLink, private val sourceAttempt: Int,
                                   val deadline: Long) {
        enum class AfterStop { TRY_GATT, HANDSET, CALL_LINK }

        fun canStart(peer: ReceiverLink?, stoppedAttempt: Int, now: Long) =
            peer === this.peer && stoppedAttempt == sourceAttempt && now < deadline

        fun afterStop(peer: ReceiverLink?, ownerMatches: Boolean, stoppedAttempt: Int, now: Long, eligible: Boolean) = when {
            peer !== this.peer || !ownerMatches -> AfterStop.CALL_LINK
            eligible && canStart(peer, stoppedAttempt, now) -> AfterStop.TRY_GATT
            else -> AfterStop.HANDSET
        }

        companion object {
            fun allowed(preference: CallMediaPreference, gattPayloadLimit: Int, sessionAware: Boolean) =
                preference == CallMediaPreference.HYBRID && gattPayloadLimit > 0 && sessionAware

            fun selectForAttempt(preference: CallMediaPreference, pinned: CallMedia?, coc: Boolean,
                                 gattPayloadLimit: Int, wifi: Boolean, allowHybridRecovery: Boolean,
                                 preferred: CallMedia? = null): CallMedia? {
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
        val simulation = simulatedCall
        if (simulation != null && pinnedMedia == (simulation.id to CallMedia.COC)) {
            stopSimulation(TestCallReport.Stage.NO_AUDIO)
            return
        }
        val id = audioCall ?: return
        if (stoppingAudio || !owner.owns(id, peer.id) || pinnedMedia != (id to CallMedia.COC)) return
        val reason = getString(R.string.s_audio_coc_unavailable)
        if (calibration.running && calibration.callId == id) {
            stopAudio(reason = reason)
            return
        }
        pauseAudioRoute(id)
        val preference = UplinkHealth.mediaPreference(this, peer.id)
        if (canRetryAudio(id) && CoCGattRecovery.allowed(preference,
                mediaPayloadLimit(channel, CallMedia.GATT), sessionAware = audioRouteV2)) {
            recordGattRecovery(id, peer)
            pinnedMedia = id to CallMedia.GATT
            stopAudio()
        } else if (preference == CallMediaPreference.COC && canRetryAudio(id)) {
            stopAudio(restart = true, reason = reason)
        } else {
            audioRetryBudget.stop(id)
            stopAudio(reason = reason)
        }
    }

    private fun recordGattRecovery(id: String, peer: ReceiverLink) {
        cocRecovery = CoCGattRecovery(id, peer, audioAttempt, SystemClock.elapsedRealtime() + COC_RECOVERY_TIMEOUT_MS)
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_TRANSPORT,
            "path=bluetooth, media=gatt, fallback=true, stage=fallback_started, attempt=$audioAttempt")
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

    private fun readyAudioRoute(revision: Int) {
        val id = audioCall ?: return
        if (!audioMediaStillAvailable(id)) return
        reportAudioSetup("Receiver ready; activating cellular audio")
        audioReadiness = revision
        lastAudioReadiness = revision
        audioCommitted = false
        transport?.setAudioActive(true)
        awaitAudioRoute()
        val attempt = audioAttempt
        fun activate() {
            if (attempt != audioAttempt || audioReadiness != revision || !audioPublished || stoppingAudio) return
            if (pinnedMedia?.second == CallMedia.WIFI && lanAudio?.ready() != true) {
                handler.postDelayed(::activate, 200)
                return
            }
            callAudio?.setReceiverReady(revision)
            if (pinnedMedia?.second == CallMedia.WIFI) {
                handler.removeCallbacks(watchWifiMedia)
                handler.post(watchWifiMedia)
            }
        }
        activate()
    }

    private fun pauseAudioRoute(recoveringId: String? = audioCall) {
        val silenceHandset = recoveringId != null && call?.let { it.id == recoveringId && it.state == "active" } == true &&
            supportsHandsetAudioIsolation() && CallAudio.Setup.enabled(this)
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

    private fun noteAudioPath(evidence: AudioPathEvidence) {
        val route = activeAudioRoute?.takeIf { audioCommitted } ?: return
        if (pinnedMedia?.second != evidence.media) return
        if (!audioPathEvidence.add(evidence)) return
        val path = if (evidence.media == CallMedia.WIFI) "wifi" else "bluetooth"
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_TRANSPORT,
            "route=$route, path=$path, media=${evidence.media.wire}, direction=${evidence.direction}, " +
                "attempt=$audioAttempt, stage=${evidence.stage}")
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
        if (channel.sendTo(published.receiver, packet, log = null)) advertisedLanRevision = offer.revision
        else handler.postDelayed(publishLanOffer, 1_000L)
    }

    private fun closeLanAudio() {
        handler.removeCallbacks(watchWifiMedia)
        wifiMissingAt = null
        handler.removeCallbacks(publishLanOffer)
        advertisedLanRevision = 0
        lanPcmNegotiated = false
        lanAudio?.close()
        lanAudio = null
    }

    private fun checkWifiMedia() {
        val id = audioCall ?: return
        if (stoppingAudio || recoveringCall != null || lanAudio == null) return
        val now = SystemClock.elapsedRealtime()
        if (lanAudio?.ready() == true || !audioCommitted) wifiMissingAt = null
        else {
            val since = wifiMissingAt ?: now.also { wifiMissingAt = it }
            if (now - since >= 2_000) {
                if (!retryCalibratedWifiOnBluetooth(id)) {
                    stopAudio(restart = canRetryAudio(id), reason = getString(R.string.s_audio_wifi_unavailable))
                }
                return
            }
        }
        handler.postDelayed(watchWifiMedia, 500)
    }

    private fun retryCalibratedWifiOnBluetooth(id: String): Boolean {
        val receiver = owner.claim?.takeIf { it.call == id }?.receiver ?: return false
        if (pinnedMedia != (id to CallMedia.WIFI) || !canRetryAudio(id) ||
            UplinkHealth.mediaPreference(this, receiver) != CallMediaPreference.HYBRID ||
            UplinkHealth.calibration(this, receiver)?.media != CallMedia.WIFI) return false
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
            if (retryCalibratedWifiOnBluetooth(id)) return@Runnable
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
        RelayState.realAudioTest.trial?.callId != id && !(calibration.running && calibration.callId == id)

    private fun calibrationCallActive(id: String) =
        owner.claim?.call == id && call?.canRetryAudio(id, relayedCall, handsetAudioCall) == true

    private fun confirmCalibration(id: String) {
        val receiver = owner.claim?.takeIf { it.call == id }?.receiver ?: return
        if (calibration.directionsVerified) recordCalibration("passed")
        val route = calibration.confirm() ?: return
        calibrationDiagnosticId = null
        UplinkHealth.saveCalibration(this, receiver, route)
        transport?.sendToAudio(PhoneData.packet("audio_calibration_done", id)
            .put("audio_session", audioAttempt).put("ready_id", audioReadiness))
        RelayState.set(RelayState.current)
    }

    private fun recordCalibration(state: String) {
        val id = calibrationDiagnosticId ?: return
        val route = calibration.route ?: return
        ConnectionJournal.record(this, ConnectionJournal.Code.AUDIO_CALIBRATION,
            "diagnostic_id=$id, attempt=$audioAttempt, mode=${if (route.normal) "normal" else "redirect"}, " +
                "media=${route.media.wire}, state=$state, active_mode=${activeAudioRoute.orEmpty()}, " +
                "downlink_played=${calibration.downlinkPlayed}, uplink_reached=${calibration.uplinkReached}")
    }

    private fun endCalibrationReport() {
        recordCalibration("ended")
        calibrationDiagnosticId = null
    }

    private fun stopReceiverAudio(id: String, message: String = HANDSET_AUDIO_MESSAGE) {
        audioRetryBudget.stop(id)
        callAudio?.end()
        reportAudioSetup(message)
        sendAudioState(id, message)
        startVisible(RelayState.current.connected)
    }

    internal class AudioRetryBudget(private val maxRetries: Int) {
        private var callId: String? = null
        private var retries = 0
        private var fellBack = false
        private var stableAt = Long.MAX_VALUE

        fun start(id: String): Boolean {
            if (callId != id) {
                callId = id
                retries = 0
                fellBack = false
                stableAt = Long.MAX_VALUE
            }
            return !fellBack
        }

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

        fun routeActive(id: String, stableAt: Long) {
            if (callId == id && !fellBack && retries > 0) this.stableAt = stableAt
        }

        fun downlink(id: String, now: Long) {
            if (callId == id && !fellBack && now >= stableAt) {
                retries = 0
                stableAt = Long.MAX_VALUE
            }
        }

        fun stop(id: String) {
            start(id)
            fellBack = true
        }

        fun reset() { callId = null }
    }

    internal class ScheduledAudioRetry(val callId: String, val action: Runnable, private val mediaReady: (() -> Boolean)?) {
        fun whenMediaReady(ownsCall: Boolean): Runnable? = action.takeIf { ownsCall && mediaReady?.invoke() == true }
    }

    private fun scheduleAudioRetry(id: String, delayMs: Long = AUDIO_RETRY_MS, mediaReady: (() -> Boolean)? = null) {
        clearAudioRetry()
        val retry = Runnable {
            audioRetry = null
            if (!canRetryAudio(id)) return@Runnable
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

    private fun stopAudio(restart: Boolean = false, reason: String? = null, retryDelayMs: Long = AUDIO_RETRY_MS) {
        releaseCallSetupWakeLock()
        clearAudioDeadline()
        clearAudioRetry()
        closeLanAudio()
        if (audioCall == null) {
            if (!restart) {
                lastAudioOffer?.let { sendAudioState(it.call, reason) }
                callAudio?.end()
            }
            return
        }
        restartAudioAfterStop = retryDelayMs.takeIf { restart }
        stoppingAudio = true
        audioPublished = false
        audioReadiness = 0
        audioCommitted = false
        transport?.setAudioActive(false)
        callAudio?.end(reason)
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
                     wantCallHistory: Boolean, callHistoryVersion: String?, callHistoryLimit: Int, wantsLan: Boolean) {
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
        worker.execute {
            val result = runCatching {
                PhoneData(this).snapshot(id, since, contactsVersion, smsWorkflow, sharing, callHistory, callHistoryVersion,
                    callHistoryLimit, smsTombstones = link.supportsSmsTombstones)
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
        if (!channel.sendTo(link.id, offer, log = null)) {
            lan.close()
            return false
        }
        snapshot.lan = lan
        fun finish(sent: Boolean) {
            lan.close()
            if (channel !== transport || snapshots[link] !== snapshot || !channel.isCurrent(link) || stopped) return
            snapshots.remove(link)
            if (!sent || !sharingValid() || channel.callAudioActive() || !channel.sendTo(link.id, frames.last(), log = null)) {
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
            next = enqueueSnapshotFrames(frames, next) { batch ->
                sharing == readableData() && (!callHistory || readableCallHistory()) && channel.enqueue(link.id, batch)
            }
            val now = SystemClock.elapsedRealtime()
            if (next != before || channel.snapshotPaused(link.id)) lastEnqueued = now
            val sharingChanged = sharing != readableData() || callHistory && !readableCallHistory()
            if (next != frames.size && !sharingChanged && now - lastEnqueued < 60_000) {
                handler.postDelayed(::enqueueMore, 500)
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
        worker.execute {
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
    private fun canTakeNativeCall(receiver: String) = usingNativeCalls && controlAllowed(permission.ANSWER_PHONE_CALLS) &&
        transport?.supportsCallControls(receiver) == true &&
        transport?.audioReady(receiver, UplinkHealth.mediaPreference(this, receiver)) == true &&
        advertisedAudioMode() == CallAudio.Status.TWO_WAY && supportsPstnCallAudio()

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
            stopAudio()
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
        if (RelayState.realAudioTest.endMissing(rows.map { it.call.id })) RelayState.set(RelayState.current)
        if (simulatedCall != null && nativeCalls.busy()) stopSimulation(TestCallReport.Stage.PHONE_BUSY)
        recoveringCall?.takeIf { recovery ->
            val receiver = owner.claim?.takeIf { it.call == recovery.id }?.receiver
            recovery.id != simulatedCall?.id && recovery.id != pendingDial?.id && rows.none {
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
        val primary = controlled.firstOrNull { it.call.id == previous?.id && it.call.state != "held" }
            ?: rows.firstOrNull { it.call.state == "ringing" }
        silentRecoveryCall?.takeIf { id -> rows.none { it.call.id == id } }?.let {
            silentRecoveryCall = null
            if (enabled && active == null) callAudio?.end(restoreHandset = true)
        }
        call = active?.call ?: primary?.call ?: controlled.firstOrNull()?.call
            ?: rows.firstOrNull { it.call.id == silentRecoveryCall && it.call.state == "active" }?.call
        nativeAudioDesired = active?.call?.id
        relayedCall = active?.call?.id ?: controlled.firstOrNull()?.call?.id
        if (audioCall == null && recoveringCall == null && simulatedCall == null) {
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
        audioRetry?.callId?.takeIf { it != offered }?.let { stopAudio() }
        if (audioCall != null && audioCall != offered && !stoppingAudio) stopAudio()
        else if (offered != null && audioCall == null &&
            (RelayState.current.connected || recoveringCall?.id == offered)) startAudio(offered)
        startVisible(RelayState.current.connected)
        if (!enabled) nativeCalls.reset()
    }

    private fun handleCall(intent: Intent) {
        val sim = carrierCallSubscription(intent) ?: return
        if (usingNativeCalls || nativeCalls.enabled()) {
            refreshNativeCalls()
            if (usingNativeCalls) return
        }
        if (!Feature.CALLS.active(this)) {
            stopOutgoingAnswerMonitor()
            call?.let { releaseCall(it.id) }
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
                stopSimulation(TestCallReport.Stage.PHONE_BUSY)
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
                stopSimulation(TestCallReport.Stage.PHONE_BUSY)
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
                lastLegacyEnd = LegacyEnd(current.id, receiver, SystemClock.elapsedRealtime() + LEGACY_END_RECEIPT_MS)
                sendLegacyEndReceipt(receiver, current.id)
            }
        }
        stopOutgoingAnswerMonitor()
        cancelAnonymousRing()
        answeringCall = null
        silentRecoveryCall = null
        stopAudio()
        if (recoveringCall?.id == relayedCall) recoveringCall = null
        relayedCall = null
        handsetAudioCall = null
        routePlan = null
        val testEnded = call?.let { RelayState.realAudioTest.end(it.id) } == true
        call?.let {
            sendCall("ended", number)
            releaseCall(it.id)
        }
        call = null
        if (testEnded) RelayState.set(RelayState.current)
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
        if (state == "ringing" && previous?.state != "ringing") requestCallWake(update.id)
        if (update.id != handsetAudioCall || state == "ended") publishCall(update)
        startVisible(RelayState.current.connected)
    }

    private fun publishCall(update: Call, recipient: String? = null, simulated: Boolean = false): Boolean {
        val channel = transport ?: return false
        val claim = owner.claim?.takeIf { it.call == update.id }
        return channel.links().filter { recipient == null || it.id == recipient }.map { link ->
            val canManage = if (claim == null) update.state == "ringing" else claim.receiver == link.id
            val showCall = claim == null || canManage || channel.supportsCallOwnership(link.id)
            val visible = if (showCall) update else update.copy(state = "ended", awaitingAnswer = false)
            channel.sendTo(link.id, visible.packet(simulated, channel.supportsCallProgress(link.id))
                .put("call_control", canManage))
        }.any { it }
    }

    private fun requestCallWake(id: String) {
        if (!Feature.CALLS.active(this) || !controlAllowed(permission.ANSWER_PHONE_CALLS)) return
        val connected = transport?.links()?.mapTo(mutableSetOf()) { it.id }.orEmpty()
        VoipPush.ring(id, pairings.credentials(), connected)
        prepareCallConnection()
    }

    private fun prepareCallConnection(receiver: String? = null) {
        if (!supportsPstnCallAudio() || !CallAudio.Setup.enabled(this)) return
        transport?.preparePreferredCallMedia(receiver)
        callAudio?.connect(launch = true)
    }

    private fun startAudioTest(paired: Boolean): Boolean {
        if (stopped || simulatedCall != null || call != null || pendingDial != null ||
            usingNativeCalls && nativeCalls.busy() || !RelayState.current.connected) return false
        val id = UUID.randomUUID().toString()
        RelayState.startTest(id, this)
        simulationPaired = paired
        simulationUplink = BleAudioReception()
        simulationPairWait = BleAudioQueueDelay()
        simulationPendingEcho = null
        val log = RelayState.testLog
        if (log != null) transport?.describeTestLink(log)
        val test = Call(id, "ezcall test call", System.currentTimeMillis(), "ringing")
        if (!publishCall(test, simulated = true)) {
            RelayState.testStage(TestCallReport.Stage.SIGNAL_FAILED)
            return true
        }
        simulatedCall = test
        RelayState.testStage(TestCallReport.Stage.RINGING)
        handler.postDelayed({
            if (simulatedCall === test) stopSimulation(TestCallReport.Stage.NO_ANSWER)
        }, 25_000)
        return true
    }

    private fun answerSimulation(test: Call, mediaOverride: CallMedia? = null) {
        val log = RelayState.testLog
        log?.add("Sender handling call_answer: state=${test.state}")
        val channel = transport ?: run {
            stopSimulation(TestCallReport.Stage.LINK_LOST)
            return
        }
        val preference = channel.audioLink()?.let { UplinkHealth.mediaPreference(this, it.id) }
            ?: CallAudio.Setup.mediaPreference(this)
        val media = mediaOverride ?: chooseMedia(channel, preference)
        val payloadLimit = mediaPayloadLimit(channel, media)
        if (log != null) channel.describeTestLink(log)
        log?.add("Bluetooth audio payload limit: $payloadLimit bytes; ready=${channel.audioReady()}")
        if (media == null || payloadLimit <= 0) {
            sendCallError(test.id, unavailableMedia(media, preference))
            stopSimulation(TestCallReport.Stage.NO_AUDIO)
            return
        }
        if (simulationPaired && (payloadLimit < 96 || !channel.supportsAudioPairs())) {
            log?.add("40 ms downlink unavailable at the negotiated Bluetooth payload limit")
            sendCallError(test.id, "40 ms audio requires a compatible receiver and Bluetooth link.")
            stopSimulation(TestCallReport.Stage.NO_AUDIO)
            return
        }
        log?.add("BLE comparison: downlink=${if (simulationPaired) 40 else 20}ms uplink=20ms")
        Log.i("EzcallTestCall", "BLE comparison: downlink=${if (simulationPaired) 40 else 20}ms uplink=20ms")
        val active = test.copy(state = "active")
        simulatedCall = active
        val key = PairKey.random()
        val cipher = Wire.AudioSeal(key, Wire.AudioSeal.ANDROID_TO_IPHONE, Wire.AudioSeal.IPHONE_TO_ANDROID)
        simulatedAudio = cipher
        simulationEchoStarted = false
        simulationPendingEcho = null
        simulationMicFrames?.clear()
        pinnedMedia = test.id to media
        channel.selectMedia(media)
        if (media == CallMedia.WIFI) {
            lanAudio = LanAudio.listen(this, key, onAudio = { path, packet ->
                handler.post { if (lanAudio === path && simulatedAudio === cipher) receiveAudio(packet) }
            }, onFallback = { _, _, _ -> }, onFirstAudioSent = {})
            if (lanAudio?.offer == null) {
                key.fill(0)
                sendCallError(test.id, getString(R.string.s_audio_wifi_unavailable))
                stopSimulation(TestCallReport.Stage.NO_AUDIO)
                return
            }
        }
        val start = PhoneData.packet("audio_start", test.id)
            .put("key", Base64.encodeToString(key, Base64.NO_WRAP)).put("uplink", true)
            .put(CallMedia.FIELD, media.wire)
            .apply { lanAudio?.offer?.write(this) }
            .put("test_echo_sequence", TEST_ECHO_SEQUENCE)
            .apply { if (simulationPaired) put("audio_pairs", true) }
        key.fill(0)
        channel.setAudioActive(true)
        if (!publishCall(active, simulated = true) || !channel.sendToAudio(start)) {
            stopSimulation(TestCallReport.Stage.SIGNAL_FAILED)
            return
        }
        RelayState.testCall?.let {
            RelayState.reportTest(it.copy(stage = TestCallReport.Stage.AUDIO, audioStarted = true))
        }
        if (log != null) watchTestMicrophone(cipher, log.remoteWaveform)
        if (media == CallMedia.WIFI) {
            simulationCueUntil = Long.MAX_VALUE
            val deadline = SystemClock.elapsedRealtime() + 8_000
            fun awaitWifi() {
                if (simulatedAudio !== cipher) return
                if (lanAudio?.ready() == true) {
                    playSimulationCue(cipher, payloadLimit, simulationPaired, simulationPairWait)
                } else if (SystemClock.elapsedRealtime() >= deadline) {
                    sendCallError(test.id, getString(R.string.s_audio_wifi_unavailable))
                    stopSimulation(TestCallReport.Stage.NO_AUDIO)
                } else handler.postDelayed(::awaitWifi, 200)
            }
            awaitWifi()
        } else playSimulationCue(cipher, payloadLimit, simulationPaired, simulationPairWait)
        handler.postDelayed({
            if (simulatedCall === active) {
                log?.add("Sender active test timer expired (45000ms)")
                stopSimulation()
            }
        }, 45_000)
    }

    private fun playSimulationCue(cipher: Wire.AudioSeal, payloadLimit: Int, paired: Boolean, pairWait: BleAudioQueueDelay) {
        val log = RelayState.testLog
        val firstFrameAt = SystemClock.elapsedRealtime() + 500
        simulationCueUntil = firstFrameAt + SimulationTone.INTRO_FRAMES * 20L
        log?.add("Test cue scheduled: first frame in 500ms, microphone echo opens after ${500 + SimulationTone.INTRO_FRAMES * 20}ms")
        thread(name = "ezcall-test-audio", isDaemon = true) {
            runCatching {
                // Both comparison arms use the same encoder limit, so only the packet grouping changes.
                val encoder = Opus.Encoder(if (payloadLimit >= 96) minOf(96, (payloadLimit - 2) / 2) else payloadLimit)
                var pending: Pair<ByteArray, Long>? = null
                try {
                    repeat(SimulationTone.INTRO_FRAMES) { index ->
                        val target = firstFrameAt + index * 20L
                        SystemClock.sleep((target - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        if (simulatedAudio !== cipher) return@thread
                        val expires = target + AudioBridge.LIVE_QUEUE_MS
                        val pcm = SimulationTone.frame(index)
                        log?.localWaveform?.add(PcmLevel.read(pcm))
                        val frames = encoder.encode(pcm)
                        val readyAt = SystemClock.elapsedRealtime()
                        val packets = if (!paired) frames else frames.mapNotNull { frame ->
                            val first = pending
                            pending = if (first == null) frame to readyAt else null
                            first?.let { (bytes, at) ->
                                pairWait.record(readyAt - at)
                                Wire.AudioSeal.pair(bytes, frame)
                            }
                        }
                        if (packets.isNotEmpty()) handler.post {
                            if (simulatedAudio !== cipher || simulationEchoStarted) return@post
                            log?.count(AudioTestMetric.CUE_ENCODED, packets.size)
                            if (SystemClock.elapsedRealtime() >= expires) {
                                log?.count(AudioTestMetric.CUE_STALE, packets.size)
                                return@post
                            }
                            for (packet in packets) {
                                val sealed = cipher.seal(packet)
                                if (sendSimulationAudio(sealed, expires, readyAt)) {
                                    log?.count(AudioTestMetric.CUE_QUEUED)
                                    log?.track(AudioTestMetric.CUE_QUEUED, Wire.AudioSeal.sequence(sealed))
                                    val report = RelayState.testCall
                                    if (report?.cue == TestCallReport.Cue.WAITING) {
                                        log?.add("Sender first test cue packet queued")
                                        RelayState.reportTest(report.copy(cue = TestCallReport.Cue.QUEUED))
                                    }
                                } else if (log?.count(AudioTestMetric.CUE_QUEUE_REJECTED) == 1) {
                                    log.add("Sender could not queue a test cue packet")
                                }
                            }
                        }
                    }
                } finally {
                    encoder.release()
                }
            }.onFailure { error ->
                Log.w("EzcallRelay", "Could not encode test audio", error)
                handler.post {
                    if (simulatedAudio === cipher) {
                        simulationCueUntil = 0
                        log?.add("Sender cue encoding exception: ${error.javaClass.simpleName}")
                        RelayState.testCall?.let { RelayState.reportTest(it.copy(cue = TestCallReport.Cue.FAILED)) }
                    }
                }
            }
        }
    }

    private fun watchTestMicrophone(cipher: Wire.AudioSeal, waveform: AudioWaveform) {
        val frames = ArrayBlockingQueue<ByteArray>(5)
        simulationMicFrames = frames
        thread(name = "ezcall-test-mic-waveform", isDaemon = true) {
            runCatching {
                val decoder = Opus.Decoder()
                try {
                    while (simulatedAudio === cipher) {
                        val frame = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        decoder.decode(frame)?.let { waveform.add(PcmLevel.read(it)) }
                    }
                } finally {
                    decoder.release()
                }
            }.onFailure { Log.w("EzcallTestCall", "Could not decode the microphone waveform", it) }
        }
    }

    private fun receiveAudio(packet: ByteArray, receivedAt: Long = SystemClock.elapsedRealtime()) {
        val loopback = simulatedAudio
        if (loopback == null) {
            if (callAudio?.receive(packet, receivedAt) == true) {
                noteAudioPath(if (pinnedMedia?.second == CallMedia.COC) AudioPathEvidence.COC_UPLINK
                    else AudioPathEvidence.BLE_UPLINK)
            }
        } else {
            handler.post {
                if (simulatedAudio !== loopback) return@post
                val log = RelayState.testLog
                val now = SystemClock.elapsedRealtime()
                if (log?.count(AudioTestMetric.UPLINK_RECEIVED) == 1) {
                    log.add("Sender first microphone packet reached ${pinnedMedia?.second?.wire}: bytes=${packet.size} handler=${now - receivedAt}ms")
                }
                if (now - receivedAt >= AudioBridge.LIVE_QUEUE_MS) return@post
                val frame = loopback.open(packet) ?: run {
                    log?.count(AudioTestMetric.UPLINK_REJECTED)
                    log?.record(ReceiverTestStep.UPLINK_REJECTED)
                    return@post
                }
                if (log?.count(AudioTestMetric.UPLINK_AUTHENTICATED) == 1) log.add("Sender first microphone packet authenticated")
                val sequence = Wire.AudioSeal.sequence(packet)
                simulationUplink.record(sequence)
                log?.track(AudioTestMetric.UPLINK_AUTHENTICATED, sequence)
                simulationMicFrames?.let { frames ->
                    if (!frames.offer(frame)) {
                        frames.poll()
                        frames.offer(frame)
                    }
                }
                if (now < simulationCueUntil) {
                    if (log?.count(AudioTestMetric.UPLINK_BEFORE_ECHO_WINDOW) == 1) log.add("Sender is playing the test cue; microphone echo is held until the cue finishes")
                    return@post
                }
                if (!simulationEchoStarted) {
                    // The authenticated sequence distinguishes test tones from returned microphone audio.
                    loopback.advanceOutgoingSequence(TEST_ECHO_SEQUENCE)
                    simulationEchoStarted = true
                }
                val payload = if (simulationPaired) {
                    val first = simulationPendingEcho
                    simulationPendingEcho = if (first == null) frame else null
                    if (first == null) return@post
                    Wire.AudioSeal.pair(first, frame)
                } else frame
                val echo = loopback.seal(payload)
                val queued = sendSimulationAudio(echo, now + AudioBridge.LIVE_QUEUE_MS, now)
                if (queued) log?.track(AudioTestMetric.ECHO_QUEUED, Wire.AudioSeal.sequence(echo))
                val metric = if (queued) AudioTestMetric.ECHO_QUEUED else AudioTestMetric.ECHO_QUEUE_REJECTED
                if (log?.count(metric) == 1) log.add(if (queued) "Sender first microphone echo queued" else "Sender could not queue a microphone echo")
                RelayState.testCall?.let { RelayState.reportTest(it.receivedMicrophone(queued)) }
            }
        }
    }

    private fun sendSimulationAudio(packet: ByteArray, expires: Long, readyAt: Long) =
        if (pinnedMedia?.second == CallMedia.WIFI) lanAudio?.send(packet, expires) == true
        else transport?.sendAudio(packet, expires, readyAt) == true

    private fun stopSimulation(stage: TestCallReport.Stage = TestCallReport.Stage.FINISHED) {
        val test = simulatedCall ?: return
        val log = RelayState.testLog
        log?.add("Sender stopping simulated call: stage=$stage previousState=${test.state}")
        if (recoveringCall?.id == test.id) recoveringCall = null
        if (simulatedAudio != null) {
            transport?.setAudioActive(false)
            val summary = "BLE comparison ${if (simulationPaired) 40 else 20}ms: uplink RX " +
                "${simulationUplink.report(20)}; downlink pair assembly ${simulationPairWait.report()}"
            log?.add(summary)
            Log.i("EzcallTestCall", summary)
        }
        simulatedAudio = null
        closeLanAudio()
        simulationMicFrames = null
        simulationPendingEcho = null
        simulatedCall = null
        publishCall(test.copy(state = "ended"), simulated = true)
        releaseCall(test.id)
        if (stage != TestCallReport.Stage.FINISHED || RelayState.testCall?.stage != TestCallReport.Stage.NO_AUDIO) {
            RelayState.testStage(stage)
        }
    }

    private fun pauseReceiver(id: String, paused: Boolean) {
        runCatching {
            pairings.pause(id, paused)
            reloadCredentials()
        }.onFailure {
            stopWith("Couldn’t update the receiving device. Try again.")
            return
        }
        if (paused) {
            releaseReceiverAudio(id)
            transport?.disconnectReceiver(id)
        }
        publishLinks()
    }

    private fun forgetPhone(receiver: String) {
        if (runCatching { pairings.forget(receiver); reloadCredentials() }.isFailure) {
            stopWith("Couldn’t remove the saved pairing. Try again.")
            return
        }
        smsResults.remove(receiver)
        runCatching { smsOutbox.forgetReceiver(receiver) }
        val channel = transport
        val link = channel?.links()?.find { it.id == receiver }
        val id = UUID.randomUUID().toString()
        if (link != null) {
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
        if (usingNativeCalls) refreshNativeCalls()
        if (liveLinks.isEmpty()) resetLink()
        publishLinks()
        startVisible(RelayState.current.connected)
    }

    private fun stopWith(message: String?) {
        if (stopped) return
        stopped = true
        failure = message
        handler.removeCallbacks(retryTransport)
        closeTransport()
        stopSelf()
    }

    override fun onDestroy() {
        if (calibration.phase == CallAudioCalibration.Phase.WAITING) calibration.cancel()
        else calibration.callId?.let(calibration::fail)
        if (instance === this) instance = null
        stopped = true
        callAudioBubble.hide()
        SenderInCallService.listeners.remove(nativeCallListener)
        stopOutgoingAnswerMonitor()
        RelayState.handsetAudioCallId = null
        RelayState.useHandsetAudio = null
        RelayState.cancelPairing = null
        RelayState.addReceiver = null
        RelayState.pauseReceiver = null
        RelayState.forget = null
        RelayState.simulateCall = null
        RelayState.refreshAudio = null
        RelayState.refreshSharing = null
        if (RelayState.realAudioTest.trial?.ended == false) RelayState.realAudioTest.cancel()
        RelayState.setAudio(null)
        callAudio?.close()
        callAudio = null
        releaseCallSetupWakeLock()
        closeTransport()
        credentials.forEach { it.key.fill(0) }
        enrollment?.key?.fill(0)
        enrollment = null
        if (registered) unregisterReceiver(events)
        if (smsReceiverRegistered) unregisterReceiver(smsSent)
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        networkWorker.shutdownNow()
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

        fun calibrationReceivers() = instance?.transport?.links().orEmpty().filter { it.supportsCalibration }.map { it.id }

        fun armAudioCalibration(receiver: String?) {
            val service = instance
            if (receiver == null || receiver !in calibrationReceivers() || service == null) {
                RelayState.calibration.requireReceiverUpdate()
                RelayState.set(RelayState.current)
                return
            }
            RelayState.calibration.arm(receiver)
            service.transport?.prepareCoC()
            service.handler.removeCallbacks(service.expireCalibration)
            service.handler.postDelayed(service.expireCalibration, PAIRING_DURATION_MS)
            RelayState.set(RelayState.current)
        }

        fun cancelAudioCalibration() {
            instance?.let { it.handler.removeCallbacks(it.expireCalibration) }
            val id = RelayState.calibration.callId
            val service = instance?.takeIf { id != null && it.audioCall == id }
            service?.endCalibrationReport()
            RelayState.calibration.cancel()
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

        fun connectionTestLinks() = instance?.transport?.links().orEmpty()

        fun smsDeletionAccessChanged() {
            val service = instance ?: return
            service.handler.post {
                if (instance === service && !service.stopped) service.sendCapabilities()
            }
        }

        fun confirmTestEchoManually() {
            val report = RelayState.testCall?.takeIf { it.canConfirmEchoManually } ?: return
            RelayState.reportTest(report.copy(echoConfirmedManually = true))
            instance?.stopSimulation()
        }

        fun retryConnectionTest() {
            if (!RelayState.current.connected) instance?.listen()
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
        private const val AUDIO_SETUP_TIMEOUT_MS = 30_000L
        private const val AUDIO_RECEIVER_TIMEOUT_MS = 15_000L
        private const val AUDIO_ROUTE_TIMEOUT_MS = 8_000L
        private const val AUDIO_RETRY_MS = 3_000L
        private const val COC_RECOVERY_TIMEOUT_MS = 8_000L
        private const val AUDIO_ALTERNATE_ROUTE_RETRY_MS = 250L
        private const val AUDIO_ROUTE_STABLE_MS = 2_000L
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
    }
}

internal fun RelayService.Call.canShowHandsetAudio(routedCall: String?, legacyRinging: Boolean) =
    state == "active" && id == routedCall || state == "ringing" && legacyRinging

internal class RelayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED) ||
            !RelayService.hasBluetoothPermissions(context) || !PairedReceivers.exists(context)) return
        try {
            context.startForegroundService(Intent(context, RelayService::class.java))
        } catch (error: RuntimeException) {
            android.util.Log.w("EzcallRelay", "Could not resume after ${intent.action}", error)
        }
    }
}
