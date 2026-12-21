package app.ezcall.receiver

import app.ezcall.android.RouteState
import app.ezcall.android.resumeNotice
import app.ezcall.android.RESUME_NOTICE_ID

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
import androidx.core.app.Person
import app.ezcall.android.AudioTestLog
import app.ezcall.android.AudioTestMetric
import app.ezcall.android.CallMedia
import app.ezcall.android.BleAudioChannel
import app.ezcall.android.LanAudio
import app.ezcall.android.LanPcm
import app.ezcall.android.NativeCallOpus
import app.ezcall.android.PairKey
import app.ezcall.android.RecordingLanClient
import app.ezcall.android.RecordingLanOffer
import app.ezcall.android.RecordingMeta
import app.ezcall.android.RecordingStore
import app.ezcall.android.PcmCaptureClock
import app.ezcall.android.SenderNetwork
import app.ezcall.android.CALL_HISTORY_LIMIT
import app.ezcall.android.SimRoutes
import app.ezcall.android.SmsCursor
import app.ezcall.android.Wire
import app.ezcall.android.ConnectionCheck
import app.ezcall.android.LinkIssue
import app.ezcall.android.LinkStage
import org.json.JSONArray
import org.json.JSONObject
import app.ezcall.android.DiagnosticReportWire
import java.util.UUID
import java.util.concurrent.Executors
import app.ezcall.shared.R as SharedR

private const val RECORDINGS_TIMEOUT_MS = 20_000L
private const val DOWNLOAD_TIMEOUT_MS = 50_000L

private const val RELAY_STOPPED_BACKGROUND =
    "Relay stopped because Android blocked it from starting in the background. Open Receiver to start it again."
private const val RELAY_STOPPED_PERMISSION = "Relay stopped because Nearby devices permission is required."
private const val RELAY_STOPPED_LOCATION =
    "Relay stopped because location access is needed to scan for the sending phone."
private const val RELAY_STOPPED_FOREGROUND =
    "Relay stopped because its notification could not be shown. Check notification settings."
private const val RELAY_STOPPED_VAULT = "Relay stopped because saved data could not be opened on this phone."

internal enum class ReceiverCallTransport(val icon: Int, val label: Int) {
    INTERNET(R.drawable.receiver_internet, R.string.r_internet),
    WIFI(R.drawable.receiver_wifi, R.string.r_call_audio_wifi),
    BLUETOOTH(SharedR.drawable.ic_bluetooth, R.string.r_call_audio_bluetooth);

    fun canReplaceWifi(elapsedMillis: Long?) = this == WIFI || elapsedMillis == null || elapsedMillis >= 350L
}

internal class ReceiverDownlinkReception {
    private var transport: ReceiverCallTransport? = null
    private var packetMs = 0
    private var reception = BleAudioReception()

    fun record(sequence: Long, transport: ReceiverCallTransport, raw: Boolean, paired: Boolean): String? {
        val duration = if (raw) 10 else if (paired) 40 else 20
        // A gap across formats or routes has no reliable packet duration.
        val previous = if (this.transport != transport || packetMs != duration) finish() else null
        this.transport = transport
        packetMs = duration
        reception.record(sequence)
        return previous
    }

    fun finish(): String? {
        val route = when (transport) {
            ReceiverCallTransport.WIFI -> if (packetMs == 10) "Wi-Fi PCM" else "Wi-Fi Opus"
            ReceiverCallTransport.BLUETOOTH -> "BLE"
            ReceiverCallTransport.INTERNET -> "WebRTC Opus"
            null -> return null
        }
        val report = "$route downlink RX: ${reception.report(packetMs)}"
        transport = null
        reception = BleAudioReception()
        return report
    }
}

internal data class ReceiverWifiNetwork(val ssid: String, val security: String, val networkId: Int?, val connected: Boolean) {
    val needsPassword get() = networkId == null && security != "open"

    companion object {
        fun read(packet: JSONObject): ReceiverWifiNetwork? {
            val name = (packet.opt("ssid") as? String)?.takeIf {
                it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 32 && it.none(Char::isISOControl)
            } ?: return null
            val security = packet.optString("security")
            val networkId = (packet.opt("network_id") as? Int)?.takeIf { it >= 0 }
            if (if (networkId != null) security != "saved" else security !in setOf("open", "wpa2", "wpa3")) return null
            return ReceiverWifiNetwork(name, security, networkId, packet.optBoolean("connected"))
        }
    }
}

internal object ReceiverState {
    val listeners = mutableSetOf<() -> Unit>()
    var data = ReceiverData()
    var paired = false
    var connected = false
    var detail = ""
    var dataLoading = false
    var vaultUnreadable = false
    var canControl = false
    var canDial = false
    var canEndRealCalls = true
    var callError: Pair<String, String>? = null
    var canSendSms = false
    var canDeleteSms = false
    var deletingSms = false
    var canDeclineWithSms = false
    var canScheduleSms = false
    var schedules: List<ScheduledMessage>? = null
    var scheduleBusy = false
    var scheduleCreated: Boolean? = null
    var canWriteContacts = false
    var contactPhotos = false
    var contactPending = false
    var senderBattery: Int? = null
    var senderNetworkAllowed: Boolean? = null
    var senderInternet: Boolean? = null
    var senderInternetToggle: Boolean? = null
    var wifiTools = false
    var senderWifi: Boolean? = null
    var wifiNetworks: List<ReceiverWifiNetwork>? = null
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
    var callTransport: ReceiverCallTransport? = null
    var managedCalls: Map<String, ReceivedCall> = emptyMap()
    var callControls = false
    var perSimAccounts = false
    val awaitingCallSimStatus get() = perSimAccounts && !senderStatusSeen
    fun call(id: String?) = managedCalls[id] ?: inCall?.takeIf { it.id == id }
    var presentedCall: String? = null
    val canControlCurrentCall get() = connected && inCall?.controlOffered != false && canControl
    fun canPresentIncoming(id: String?) =
        id != null && paired && canControlCurrentCall && inCall?.id == id && inCall?.state == "ringing"
    var pendingCall = false
    var pendingSms = false
    var attempts = emptyList<SmsAttempt>()
    fun visibleMessages() = visibleMessages(data.messages, attempts)
    var syncing = false
    /** The last sync ended with an error the user can retry. */
    var syncFailed = false
    /** Wall-clock time of the last complete sync, if known. */
    var lastSyncedAt: Long? = null
    var smsReadIssue = 0
    var microphoneOffered = false
    var microphoneAvailable = false
    var microphoneLive = false
    var lastCallAudio: AudioTestLog? = null
    var recordingSupported = false
    var recordings: List<RecordingMeta>? = null
    var recordingsLoading = false
    var recordingsError: String? = null
    var recordingDownloadId: String? = null
    var recordingDownloadError: String? = null
    fun changed() { listeners.toList().forEach { it() } }
}

private const val CALL_AUDIO_REPORT_TITLE = "ezcall Receiver real-call audio report"
private fun Context.callAudioReportPreferences() = getSharedPreferences("receiver_call_audio_report", Context.MODE_PRIVATE)
internal fun Context.lastCallAudioReport() = ReceiverState.lastCallAudio?.text(CALL_AUDIO_REPORT_TITLE)
    ?: callAudioReportPreferences().getString("last", null)

internal class CallAction(val id: String, val command: String, val startedAt: Long, val quickEnd: Boolean = false) {
    fun hides(callID: String, state: String) = quickEnd && id == callID && state == "dialing"

    fun accepts(callID: String, state: String) = id == callID &&
        (state == "ended" || (command != "call_end" && state == "active") ||
            (command == "call_dial" && state == "dialing"))
}

internal class ReceiverCallRecovery(val id: String, private val deadline: Long, val persistent: Boolean = false) {
    var confirmedActive = false
    var requested = false
    var ending = false
        private set
    private var endDeadline = deadline

    fun canQueueEnd(callID: String, now: Long) = id == callID && (persistent || now < deadline) && !ending

    fun permitsRetainedWifi(callID: String?) = persistent && !ending && id == callID

    fun queueEnd(callID: String, now: Long): Boolean {
        if (!canQueueEnd(callID, now)) return false
        ending = true
        if (persistent) endDeadline = now + WINDOW_MS
        requested = false
        return true
    }

    fun nextCommand(now: Long): String? = when {
        requested || !persistent && now >= deadline || ending && now >= endDeadline -> null
        ending -> "call_end"
        else -> "call_resume"
    }

    companion object {
        const val WINDOW_MS = 18_000L
    }
}

/** Foreground service type sets to try in order: requested, then without microphone, then link only. */
internal fun foregroundTypeFallbacks(requested: Int, link: Int): List<Int> =
    listOf(requested, link, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE).distinct()

internal enum class ForegroundErrorKind { NOT_ALLOWED, RETRY_NARROWER, FATAL }

internal fun classifyForegroundError(sdk: Int, notAllowed: Boolean, security: Boolean,
                                     illegalState: Boolean, illegalArgument: Boolean): ForegroundErrorKind = when {
    sdk >= 31 && notAllowed -> ForegroundErrorKind.NOT_ALLOWED
    security || illegalState || illegalArgument -> ForegroundErrorKind.RETRY_NARROWER
    else -> ForegroundErrorKind.FATAL
}

private sealed interface ForegroundOutcome {
    data class Started(val type: Int) : ForegroundOutcome
    object NotAllowed : ForegroundOutcome
    object Failed : ForegroundOutcome
}

@android.annotation.SuppressLint("InlinedApi") // The SDK argument is Build.VERSION.SDK_INT, injected for tests.
internal fun microphoneForegroundAllowed(sdk: Int, grantedTypes: Int?) =
    grantedTypes != null && (sdk < 30 || grantedTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)

internal fun awaitingActivation(revision: Int, committed: Boolean, recovering: Boolean,
                                connected: Boolean, playback: Boolean, microphone: Boolean) =
    revision > 0 && !committed && !recovering && connected && playback && microphone

/** True for a completed sync, false for a failure the user can retry, null for progress notices. */
internal fun syncOutcome(detail: String): Boolean? = when (detail) {
    "Messages and contacts are up to date." -> true
    "Syncing messages and contacts…", "Syncing the latest changes…" -> null
    else -> false
}

internal class ReceiverService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val syncWriter = Executors.newSingleThreadExecutor()
    private var widgetStatus: Pair<Int, Boolean?>? = null
    private val refreshStatusWidget: () -> Unit = {
        val status = ReceiverStatusWidget.status() to state.senderWifi
        if (widgetStatus != status) {
            widgetStatus = status
            ReceiverStatusWidget.update(this)
        }
    }
    private lateinit var vault: ReceiverVault
    private lateinit var key: PairKey
    private var recordingsRequestId: String? = null
    private var pendingDownloadRequestId: String? = null
    private var pendingDownloadMeta: RecordingMeta? = null
    @Volatile private var pendingDownloadImport: RecordingStore.ActiveImport? = null
    @Volatile private var pendingDownloadClient: RecordingLanClient? = null
    private var link: BleReceiver? = null
    private var secret: ByteArray? = null
    private var enrolling = false
    private var setupStarted = false
    private var setupDone = false
    private var pendingPairing: ByteArray? = null
    @Volatile private var leaving = false
    private var microphone = false
    private var microphoneDeferred = false
    private var microphoneRepairs = DeviceRepairs(limit = 1)
    private var audio: ReceiverAudio? = null
    private var playbackReady = false
    private var seal: Wire.AudioSeal? = null
    private var audioID: String? = null
    private var audioDiagnosticId: String? = null
    private val diagnosticPreferences by lazy { getSharedPreferences("paired_diagnostics", MODE_PRIVATE) }
    private val syncPreferences by lazy { getSharedPreferences("receiver_sync", MODE_PRIVATE) }

    private fun recordAudioProbe(id: String?, field: String? = null) {
        if (id == null || !DiagnosticReportWire.validId(id)) return
        val saved = audioProbes()
        val probes = (0 until saved.length()).mapNotNull { saved.optJSONObject(it) }
        val updated = probes.firstOrNull { it.optString("diagnostic_id") == id }
            ?: JSONObject().put("diagnostic_id", id)
        if (field != null) {
            if (updated.optBoolean(field)) return
            updated.put(field, true)
        }
        val values = (probes.filterNot { it.optString("diagnostic_id") == id } + updated).takeLast(6)
        diagnosticPreferences.edit().putString("audio_probes", JSONArray(values).toString()).apply()
    }

    private fun audioProbes(): JSONArray =
        runCatching { JSONArray(diagnosticPreferences.getString("audio_probes", "[]")) }.getOrElse { JSONArray() }
    // The local call survives gaps with no playback stream, including between sender offers.
    private var audioIntentID: String? = null
    private var audioSession: Int? = null
    private var incomingAudioOffer: Pair<String, JSONObject>? = null
    private var latestAudioSession = 0
    private var audioRetryAcknowledged = false
    private var lastReadyID = 0
    private var pendingReadyID = 0
    private var audioCommitted = false
    private var digitalAudioTest = false
    private var numberTest = false
    fun numberSession(id: String): Pair<Int, Int>? {
        if (!numberTest || audioID != id || !audioCommitted || pendingReadyID <= 0) return null
        return (audioSession ?: return null) to pendingReadyID
    }
    private var calibratingAudio = false
    private var reportHealth = false
    private var healthReceived = false
    private var healthSent = 0
    private var healthPlayed = false
    private val retryAudioReadiness = Runnable { updateAudioReadiness() }
    private val repeatReady = Runnable {
        val id = audioID ?: return@Runnable
        val session = audioSession ?: return@Runnable
        if (!awaitingActivation(pendingReadyID, audioCommitted, recovery != null, state.connected,
                playbackReady, state.microphoneAvailable) || !acceptsAudio(id)) return@Runnable
        val queued = send("audio_ready", id, JSONObject().put("audio_session", session).put("ready_id", pendingReadyID))
        realAudioLog()?.add("Audio activation pending, repeated readiness once: sent=$queued")
    }
    private var lanAudio: LanAudio? = null
    private var keepsWifiAudio = false
    private var preparedLanAudio: Pair<String, LanAudio>? = null
    private var lastWifiAudioAt: Long? = null
    private var reportedAudioID: String? = null
    private var pairedAudio = false
    private var lanPcm = false
    private val downlinkReception = ReceiverDownlinkReception()
    private var audioModeRequested = false
    private var senderSignal: Int? = null
    private class SmsDeletion(val messages: List<ReceivedSms>, val done: (Boolean) -> Unit) {
        var next = 0
        var request: String? = null
        var allDeleted = true
    }

    private var smsDeletion: SmsDeletion? = null
    private var pendingSmsID: String? = null
    private var contactWrite: Pair<String, (String) -> Unit>? = null
    private var pendingSmsRecoverable = false
    private var smsLookupSupported = false
    private var smsMessageIDSupported = false
    private var checkingSms = false
    private val smsTimeout = Runnable {
        if (pendingSmsID != null && state.connected) {
            if (!checkingSms && smsLookupSupported) checkPendingSms() else finishSms(SMS_UNCONFIRMED)
        }
    }
    private var pendingNetworkID: String? = null
    private data class PhoneToolRequest(val id: String, val action: String, val keepOnReconnect: Boolean)
    private var phoneRequest: PhoneToolRequest? = null
    private var pendingCall: CallAction? = null
    private val pendingCallID get() = pendingCall?.id
    val systemCalls = mutableMapOf<String, RelayConnection>()
    private val locallyAnswered = mutableSetOf<String>()
    var awaitingSystemCall: String? = null
        private set
    fun answeredLocally(id: String) = id in locallyAnswered
    fun isDialing(id: String) = pendingCallID == id && pendingCall?.command == "call_dial" &&
        state.inCall == null && state.connected
    private var lastCallAlert: String? = null
    private var snapshot: Snapshot? = null
    private var syncAgain = false
    private var smsImportStarted: Long? = null
    private var smsWorkflow = false
    private var smsReadRequest: SmsReadRequest? = null
    private var smsReadPaused = false
    private var smsScheduleRequest: Pair<String, String>? = null
    private var watchSmsSchedules = false
    private var refreshSmsSchedules = false
    private var sharing: Pair<Boolean?, Boolean?>? = null
    private var sharesCallHistory = false
    private var incrementalSync = false
    private var supportsSmsLan = false
    private var smsLanRetryAfter = 0L
    private val syncTimeout = Runnable {
        Log.w("EzcallSms", "receiver sync_timeout")
        if (snapshot?.wantsLan == true) retrySyncOverBle()
        else finishSync("Sync timed out. Try again.")
    }
    private var recovery: ReceiverCallRecovery? = null
    private var resumeSupported = false
    private var persistentCallSupported = false
    private var ringPresentationSupported = false
    private var presentedRing: String? = null
    private var supportsAudioRoute = false
    private var supportsAudioRouteV2 = false
    private var dtmfOffered = false
    private var closing = false
    private val state get() = ReceiverState
    private val alerts get() = getSystemService(NotificationManager::class.java)

    private class Snapshot(val id: String, val cursor: SmsCursor?, var wantsLan: Boolean) {
        var begun = false
        var lan: SmsLanSync? = null
        var country = ""
        val unreadRows = mutableSetOf<Long>()
        val deletedSms = mutableSetOf<String>()
        val deletionReceipts = mutableSetOf<SmsDeletionReceipt>()
        var deletedSmsCount = 0
        var callsRevoked = false
        val calls = linkedMapOf<String, ReceivedCall>()
        val messages = linkedMapOf<String, ReceivedSms>()
        val contacts = linkedMapOf<String, ReceivedContact>()
        var live = emptyList<ReceivedSms>()
        var saving = false
    }
    private val retryCallRecovery = Runnable { requestCallRecovery() }
    private val watchRetainedWifi = object : Runnable {
        override fun run() {
            if (recovery == null || !keepsWifiAudio) return
            if (link?.radioOn() == true && hasRetainedWifiAudio()) handler.postDelayed(this, 200)
            else stopPlayback(notifySender = false)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        updateChannels()
    }

    private class LoadedState(
        val key: PairKey,
        val vault: ReceiverVault,
        val paired: Boolean,
        val data: ReceiverData,
        val pendingSmsId: String?,
        val lastSyncedAt: Long?,
        val writable: Boolean,
    )

    private fun loadSavedState(done: (Boolean) -> Unit) {
        state.dataLoading = true
        state.vaultUnreadable = false
        state.changed()
        val task = Runnable {
            val loaded = runCatching {
                val key = PairKey(this@ReceiverService)
                val vault = ReceiverVault(this@ReceiverService)
                val paired = key.exists()
                val data = if (paired) vault.load()
                else ReceiverData(deviceContacts = DeviceContactsStore(this@ReceiverService).loadOrEmpty())
                val pendingSmsId = if (paired) vault.pendingSms() else null
                val lastSyncedAt = if (paired) syncPreferences.getLong("last_synced", 0L).takeIf { it > 0 } else null
                LoadedState(key, vault, paired, data, pendingSmsId, lastSyncedAt, vault.writable)
            }
            handler.post {
                if (closing) {
                    done(false)
                    return@post
                }
                loaded.onSuccess { saved ->
                    key = saved.key
                    vault = saved.vault
                    state.paired = saved.paired
                    state.data = saved.data
                    state.dataLoading = false
                    state.vaultUnreadable = !saved.writable
                    pendingSmsID = saved.pendingSmsId
                    pendingSmsRecoverable = pendingSmsID != null
                    state.pendingSms = pendingSmsRecoverable
                    state.lastSyncedAt = saved.lastSyncedAt
                    if (state.paired) RelayConnectionService.register(this@ReceiverService)
                    current = this@ReceiverService
                    state.listeners.add(refreshStatusWidget)
                    refreshStatusWidget()
                    state.changed()
                    done(true)
                }.onFailure { error ->
                    Log.w("EzcallReceiver", "Could not load saved receiver state", error)
                    state.dataLoading = false
                    state.vaultUnreadable = true
                    state.detail = RELAY_STOPPED_VAULT
                    state.changed()
                    done(false)
                }
            }
        }
        try {
            syncWriter.execute(task)
        } catch (error: Exception) {
            Log.w("EzcallReceiver", "Could not schedule receiver state load", error)
            state.dataLoading = false
            state.vaultUnreadable = true
            state.detail = RELAY_STOPPED_VAULT
            state.changed()
            done(false)
        }
    }

    private fun updateChannels() {
        val locale = ezcallContext()
        alerts.createNotificationChannels(listOf(
            NotificationChannel("sender_health", locale.getString(SharedR.string.health_channel), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel("link", locale.getString(R.string.r_channel_link), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(callNotificationChannelId(alerts), locale.getString(R.string.r_channel_calls),
                NotificationManager.IMPORTANCE_HIGH).apply {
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
        // A service started with startForegroundService must enter the foreground before any
        // validation or early stop, or Android raises a fatal startup exception.
        val foreground = runCatching { updateForegroundOutcome() }.getOrElse { error ->
            Log.w("EzcallReceiver", "Could not enter the foreground", error)
            ForegroundOutcome.Failed
        }
        if (foreground !is ForegroundOutcome.Started) {
            if (foreground is ForegroundOutcome.NotAllowed) {
                relayStopped(RELAY_STOPPED_BACKGROUND)
                runCatching { if (PairKey(this).exists()) receiverResumeNotice() }
            } else {
                relayStopped(RELAY_STOPPED_FOREGROUND)
                runCatching { if (PairKey(this).exists()) receiverResumeNotice() }
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (leaving) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ReceiverBluetooth.canScan(this)) {
            relayStopped(if (!ReceiverBluetooth.hasPermission(this)) RELAY_STOPPED_PERMISSION else RELAY_STOPPED_LOCATION)
            stopSelf()
            return START_NOT_STICKY
        }
        alerts.cancel(RESUME_NOTICE_ID)
        val pairing = if (link == null) intent?.getByteArrayExtra(PAIR)?.also { intent.removeExtra(PAIR) } else null
        if (!setupStarted) {
            setupStarted = true
            pendingPairing = pairing
            loadSavedState { loaded ->
                setupDone = true
                val pending = pendingPairing
                pendingPairing = null
                if (!loaded) {
                    pending?.fill(0)
                    stopSelf()
                    return@loadSavedState
                }
                startLink(pending)
            }
        } else if (!setupDone) {
            if (pairing != null) {
                pendingPairing?.fill(0)
                pendingPairing = pairing
            }
        } else if (link == null) {
            startLink(pairing)
        } else if (pairing != null) {
            pairing.fill(0)
        }
        return if (ReceiverBluetooth.needsLocation()) START_NOT_STICKY else START_STICKY
    }

    private fun relayStopped(detail: String) {
        state.dataLoading = false
        state.detail = detail
        state.changed()
    }

    private fun startLink(pairing: ByteArray?) {
        if (closing || leaving || link != null) {
            pairing?.fill(0)
            return
        }
        val task = Runnable {
            val loaded = runCatching {
                val saved = key.load()
                val next = if (saved != null) runCatching { key.load("next") }.getOrNull() else null
                saved to next
            }
            handler.post {
                if (closing || leaving || link != null) {
                    pairing?.fill(0)
                    loaded.getOrNull()?.let { (saved, next) -> saved?.fill(0); next?.fill(0) }
                    return@post
                }
                val pair = loaded.getOrElse {
                    pairing?.fill(0)
                    show("The saved pairing cannot be opened. Forget it and scan a fresh code.")
                    stopSelf()
                    return@post
                }
                val saved = pair.first
                val credential = saved ?: pairing
                if (credential == null || credential.size != 32) {
                    pairing?.fill(0)
                    saved?.fill(0)
                    pair.second?.fill(0)
                    stopSelf()
                    return@post
                }
                if (saved != null) pairing?.fill(0)
                enrolling = saved == null
                secret = credential
                link = BleReceiver(this, handler, credential, pair.second, ::rekey, ::show, ::receive,
                    { playPacket(it, if (link?.internetConnected == true) ReceiverCallTransport.INTERNET else ReceiverCallTransport.BLUETOOTH) }, ::disconnected,
                    realCallLog = ::realAudioLog,
                    urgentScan = { recovery != null || state.inCall != null || appVisible() })
                    .also { it.start(!enrolling) }
                if (enrolling) handler.postDelayed({
                    if (enrolling) {
                        show("Pairing timed out. Show a new QR code on the sending phone and scan again.")
                        stopSelf()
                    }
                }, 120_000)
            }
        }
        if (runCatching { syncWriter.execute(task) }.isFailure) ReceiverDiskIo.execute { task.run() }
    }

    override fun onDestroy() {
        clearPreparedLanAudio()
        resetRecordingRequests()
        closing = true
        updateCallPriority()
        syncWriter.shutdown()
        handler.removeCallbacksAndMessages(null)
        link?.stop()
        stopAudio()
        secret?.fill(0)
        pendingPairing?.fill(0)
        pendingPairing = null
        if (state.dataLoading) {
            state.dataLoading = false
            state.changed()
        }
        if (current === this) current = null
        disconnected()
        state.listeners.remove(refreshStatusWidget)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun clearStoredData(onDone: (Result<Unit>) -> Unit) {
        val task = Runnable {
            val result = runCatching { clearStoredReceiverData(vault, key) }
            handler.post { onDone(result) }
        }
        if (runCatching { syncWriter.execute(task) }.isFailure) ReceiverDiskIo.execute { task.run() }
    }

    fun forget() {
        if (leaving) return
        // Block queued writes before clearing so relayed data cannot reappear after the reset.
        leaving = true
        dropPendingPersist()
        clearStoredData { result ->
            if (result.isFailure) {
                leaving = false
                // Writes dropped above are restored from the live state.
                if (state.paired) persist(state.data, full = true)
                show("Could not remove the saved link. Try again.")
                return@clearStoredData
            }
            RelayConnectionService.unregister(this)
            enrolling = false
            state.paired = false
            ConnectionCheck.reset(this)
            diagnosticPreferences.edit().clear().apply()
            syncPreferences.edit().clear().apply()
            callAudioReportPreferences().edit().clear().apply()
            RecentOtpIndex.clear()
            state.lastSyncedAt = null
            state.syncFailed = false
            state.vaultUnreadable = false
            state.dataLoading = false
            audioDiagnosticId = null
            runCatching { clearDownloadedRecordings() }
            state.data = ReceiverData()
            state.attempts = emptyList()
            clearSmsAlerts()
            alerts.cancel(CALL_ALERT)
            show("Pairing removed.")
            stopAudio()
            stopSelf()
        }
    }

    fun sync() {
        if (!state.connected || sharing == null || leaving || closing) return
        if (snapshot != null || smsReadRequest != null) {
            syncAgain = true
            return
        }
        startSync(useLan = supportsSmsLan && sharing?.first == true && audioID == null &&
            SystemClock.elapsedRealtime() >= smsLanRetryAfter && SmsLanSync.hasWifi(this))
    }

    private fun startSync(useLan: Boolean): Boolean {
        val cursor = if (!incrementalSync) null else if (smsWorkflow && !state.data.smsWorkflow) SmsCursor.START
            else state.data.smsCursor ?: SmsCursor.START
        if (sharing?.first == true && cursor != null && smsImportStarted == null &&
            (!state.data.smsImportComplete || smsWorkflow && !state.data.smsWorkflow)) {
            smsImportStarted = System.currentTimeMillis()
        }
        val request = Snapshot(id(), cursor, useLan)
        val body = JSONObject().put("watch", true).put("contact_photo", true).put("smsCursor", cursor?.encode())
        if (sharesCallHistory) body.put("callHistory", true).put("callHistoryLimit", CALL_HISTORY_LIMIT)
            .put("callHistoryVersion", state.data.callHistoryVersion)
        if (smsWorkflow && cursor != null) body.put("smsWorkflow", 1)
        if (cursor != null) body.put("contactsVersion", state.data.contactsVersion)
        if (useLan) body.put(SmsLanSync.CAPABILITY, true)
        if (!send("sync", request.id, body)) return false
        snapshot = request
        state.syncing = true
        state.syncFailed = false
        show("Syncing messages and contacts…")
        armSyncTimeout()
        return true
    }

    private fun armSyncTimeout() {
        handler.removeCallbacks(syncTimeout)
        val stage = snapshot ?: return
        if (audioID != null) {
            if (stage.wantsLan) retrySyncOverBle()
            return
        }
        val timeout = if (!stage.wantsLan) 60_000L else if (stage.lan == null) 25_000L else 5_000L
        handler.postDelayed(syncTimeout, timeout)
    }

    fun connectionTestPing(id: String): Boolean {
        if (!state.connected) return false
        val sent = send("ping", id, JSONObject().put("diagnostic", "1"))
        if (!sent) ConnectionCheck.signal(LinkStage.ROUND_TRIP, LinkIssue.SEND_FAILED)
        return sent
    }

    fun internetPath() = link?.internetPath()
    fun internetState() = if (state.callTransport == ReceiverCallTransport.WIFI && state.inCall != null)
        RouteState.WIFI else link?.internetState() ?: RouteState.INACTIVE
    fun tryInternet(): RouteState {
        if (leaving || closing || state.inCall != null || audioIntentID != null) return RouteState.BUSY
        return link?.tryNow() ?: RouteState.INACTIVE
    }

    fun retryConnectionTest() {
        if (!state.connected && state.inCall == null && audioIntentID == null) link?.retryConnectionTest()
    }

    /** Restarts the search for the Sender at once, for an explicit Reconnect request. */
    fun reconnectNow() {
        if (!state.connected && !leaving && !closing) link?.reconnectNow()
    }

    private fun appVisible(): Boolean {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        return info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    fun setSenderInternet(enabled: Boolean) {
        val internet = state.senderInternet ?: return
        val toggle = state.senderInternetToggle
        if (!state.connected || state.networkPending || (enabled && internet) ||
            (!enabled && toggle != true)) return
        val setting = if (toggle == null) SenderNetwork.INTERNET else SenderNetwork.INTERNET_TOGGLE
        val request = id()
        if (send("network_set", request,
                JSONObject().put("setting", setting.field).put("enabled", enabled))) {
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
        val supported = if (action.startsWith("wifi_")) state.wifiTools else state.phoneTools != null
        if (!state.connected || !supported || phoneRequest != null || state.networkPending) return
        val request = id()
        if (action == "ussd_send") {
            state.carrierSession = null
            state.carrierText = null
        }
        state.phoneToolOutcome = null
        if (send("phone_tools_set", request, body.put("action", action))) {
            phoneRequest = PhoneToolRequest(request, action, action == "airplane" && body.opt("enabled") == true)
            state.phoneToolsPending = true
            handler.postDelayed({
                if (phoneRequest?.id == request) finishPhoneTool(JSONObject().put("outcome", "unknown"))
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
        if (action == "wifi_scan" && outcome == "ok" && state.senderWifi == true) {
            val rows = result.optJSONArray("wifi_networks")
            state.wifiNetworks = (0 until minOf(rows?.length() ?: 0, 25)).mapNotNull { index ->
                rows?.optJSONObject(index)?.let(ReceiverWifiNetwork::read)
            }
        }
        if (action == "wifi_join" && outcome == "ok") {
            usePhoneTool("wifi_scan")
            return
        }
        if (action.startsWith("ussd_")) {
            state.carrierSession = (result.opt("session") as? String)?.takeIf { it.length == 36 }
            state.carrierText = (result.opt("text") as? String)?.take(2_000)
        }
        state.changed()
    }

    fun answer(callID: String, allowMic: Boolean) {
        if (!state.canControlCurrentCall || state.call(callID)?.state != "ringing" || state.pendingCall) return
        if (!canAnswerWithAudio(callID)) {
            show(getString(R.string.r_answer_microphone_needed))
            return
        }
        state.callError = null
        val microphoneReady = prepareMicrophone(allowMic)
        if (send("call_answer", callID)) {
            if (audioID == null) audioIntentID = callID
            locallyAnswered.add(callID)
            waitForCall(callID, "call_answer", "Answering on the sending phone…")
            if (allowMic && !microphoneReady && systemCalls.containsKey(callID)) {
                android.widget.Toast.makeText(ezcallContext(), R.string.r_handset_audio_warning,
                    android.widget.Toast.LENGTH_LONG).show()
            }
        } else {
            releaseMicrophone()
        }
    }

    private fun canAnswerWithAudio(id: String) = !persistentCallSupported ||
        state.audioMode != "two_way" || checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun canEnd(callID: String): Boolean {
        val call = state.call(callID)
        if (!state.canEndRealCalls) return false
        recovery?.takeIf { it.id == callID }?.let { return it.canQueueEnd(callID, SystemClock.elapsedRealtime()) }
        if (!state.connected) return false
        return isDialing(callID) || (call != null && call.controlOffered != false &&
            state.canControl && (call.control?.owned != false || call.state == "ringing"))
    }

    fun end(callID: String): Boolean {
        val call = state.call(callID)
        if (recovery?.let { it.id == callID && it.ending } == true) return true
        if (!canEnd(callID)) return false
        state.callError = null
        recovery?.takeIf { it.id == callID }?.let { interrupted ->
            if (!interrupted.queueEnd(callID, SystemClock.elapsedRealtime())) return false
            if (keepsWifiAudio && audioID == callID) stopAudio(notifySender = false)
            if (interrupted.persistent) handler.postDelayed({
                if (recovery === interrupted) finishUnconfirmedRecoveryEnd(interrupted)
            }, ReceiverCallRecovery.WINDOW_MS)
            show("Ending the call…")
            requestCallRecovery()
            return true
        }
        if (send("call_end", callID)) {
            val quickEnd = isDialing(callID) || call?.let { it.state == "dialing" && it.control?.incoming != true } == true
            if (quickEnd) {
                if (audioID == callID || audioID == null && audioIntentID == callID) stopAudio()
                state.managedCalls = state.managedCalls - callID
                if (state.inCall?.id == callID) state.inCall = state.managedCalls.values.foregroundCall()
            }
            waitForCall(callID, "call_end", "Ending the call…", quickEnd)
            return true
        }
        return false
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
        if (send("call_control", callID, JSONObject().put("action", action))) {
            if (action in setOf("take", "resume", "swap") && audioID == null) audioIntentID = callID
            return true
        }
        if (audioID == null) releaseMicrophone()
        show("The sending phone could not complete the call action.")
        return false
    }

    fun canSendTone(callID: String): Boolean {
        val legacyAudioReady = audioID == callID && dtmfOffered && playbackReady && state.microphoneAvailable &&
            recovery == null && (if (audioSession != null) audioCommitted else !supportsAudioRoute || pendingReadyID > 0)
        return state.connected && state.canControl && !state.pendingCall &&
            state.call(callID)?.allowsTone(state.callControls, legacyAudioReady) == true
    }

    fun tone(callID: String, digit: Char): Boolean {
        if (digit !in "0123456789*#" || !canSendTone(callID)) return false
        if (numberTest && audioID == callID) {
            val (session, ready) = numberSession(callID) ?: return false
            return digit in '0'..'9' && send("audio_number_digit", callID, JSONObject()
                .put("audio_session", session).put("ready_id", ready).put("digit", digit.toString()))
        }
        return send("call_dtmf", callID, JSONObject().put("digit", digit.toString()))
    }

    fun outgoingAudioIssue(allowMic: Boolean): Int? =
        requiredCallAudio(state.audioMode, allowMic && checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)

    fun dial(number: String, allowMic: Boolean, sim: Int? = null): String? {
        if (!state.connected || !state.canDial || state.inCall != null || state.pendingCall) return null
        if (state.awaitingCallSimStatus) {
            show("Waiting for the sending phone")
            return null
        }
        if (sim != null && state.simRoutes?.available(calls = true)?.none { it.id == sim } != false ||
            sim == null && state.simRoutes?.requiresCallSelection == true) {
            show("Choose an available SIM, or set the default calling SIM in Android Settings.")
            return null
        }
        outgoingAudioIssue(allowMic)?.let { issue ->
            show(getString(issue))
            return null
        }
        val address = number.trim()
        if (address.isEmpty() || address.length > 128 || address.none(Char::isDigit)) {
            show("Enter a valid phone number.")
            return null
        }
        val wantsAudio = state.audioMode == "two_way" && allowMic
        if (wantsAudio && !prepareMicrophone(true)) {
            show(getString(R.string.r_handset_audio_warning))
            return null
        }
        val request = id()
        if (send("call_dial", request, JSONObject().put("address", address).put("sim", sim))) {
            audioIntentID = request.takeIf { wantsAudio }
            waitForCall(request, "call_dial", "Dialing from the sending phone…")
            return request
        } else releaseMicrophone()
        return null
    }

    fun canReplyToCall(callID: String): Boolean {
        val call = state.call(callID) ?: return false
        return state.canDeclineWithSms && state.canControlCurrentCall && !state.pendingCall &&
            !state.pendingSms && call.state == "ringing" && smsRecipient(call.address) != null
    }

    fun declineWithSms(callID: String, body: String): Boolean {
        val call = state.call(callID) ?: return false
        return canReplyToCall(callID) && sendSms(call.address, body, decliningCall = callID)
    }

    fun sendSms(number: String, body: String, sim: Int? = null, decliningCall: String? = null): Boolean {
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
        val payload = JSONObject().put("address", address).put("body", body).put("sim", sim).put("call", decliningCall)
        val type = if (decliningCall == null) "sms_send" else "call_decline_sms"
        if (!send(type, request, payload)) {
            // Nothing reached the Sender, so this is a plain failure and the persisted request is cleared.
            finishSms(SMS_NOT_SENT)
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
        if (manual) state.smsReadIssue = 0
        smsReadPaused = false
        if (updateData(data.copy(smsLocal = local.copy(read = local.read + changed, pending = pending)))) {
            if (read) changed.keys.forEach(::clearSmsAlert)
            flushSmsRead()
        }
    }

    private fun flushSmsRead(retry: Boolean = false) {
        val local = state.data.smsLocal
        if (!state.connected || !smsWorkflow || !local.mirrorRead || smsReadPaused || smsReadRequest != null || snapshot != null) return
        val eligible = state.data.messages.filter { it.row != null && it.id in local.pending && it.id in local.read }
        val read = local.read[eligible.firstOrNull()?.id] ?: return
        val batch = eligible.filter { local.read[it.id] == read }.take(50)
        val request = id()
        val items = JSONArray(batch.map { JSONObject().put("id", it.id).put("row", it.row) })
        if (!send("sms_read", request, JSONObject().put("read", read).put("items", items))) return
        smsReadRequest = SmsReadRequest(request, read, batch.mapTo(mutableSetOf()) { it.id })
        handler.postDelayed({
            if (smsReadRequest?.id == request) {
                smsReadRequest = null
                if (!retry) flushSmsRead(retry = true)
                if (smsReadRequest == null) {
                    smsReadPaused = true
                    showSmsReadIssue(R.string.r_sms_read_unconfirmed)
                    if (syncAgain) { syncAgain = false; sync() }
                }
            }
        }, 15_000)
    }

    private fun finishSmsRead(id: String, result: JSONObject) {
        val request = smsReadRequest?.takeIf { it.id == id } ?: return
        val applied = result.optJSONArray("applied") ?: return
        if (applied.length() > 50) return
        smsReadRequest = null
        val accepted = (0 until applied.length()).mapNotNull { applied.opt(it) as? String }.toSet()
        val (updated, partial) = request.applyTo(state.data, accepted)
        if (updateData(updated)) flushSmsRead()
        if (partial) showSmsReadIssue(R.string.r_sms_read_partial)
        if (syncAgain && smsReadRequest == null) { syncAgain = false; sync() }
    }

    private fun showSmsReadIssue(message: Int) {
        state.smsReadIssue = message
        show(ezcallContext().getString(message))
    }

    fun deleteSms(ids: Set<String>, done: (Boolean) -> Unit): Boolean {
        if (!state.canDeleteSms || !state.connected || smsDeletion != null) return false
        val messages = state.data.messages.filter { it.id in ids }
        if (messages.isEmpty()) return false
        smsDeletion = SmsDeletion(messages, done)
        state.deletingSms = true
        state.changed()
        sendSmsDeletion()
        return true
    }

    private fun sendSmsDeletion() {
        val deletion = smsDeletion ?: return
        if (deletion.next == deletion.messages.size) {
            finishSmsDeletion(deletion.allDeleted)
            return
        }
        val request = id()
        deletion.request = request
        val batch = deletion.messages.drop(deletion.next).take(50)
        val items = JSONArray(batch.map { JSONObject().put("id", it.id).put("row", it.row) })
        if (!state.canDeleteSms || !send("sms_delete", request, JSONObject().put("items", items))) {
            finishSmsDeletion(false)
            return
        }
        handler.postDelayed({ if (smsDeletion?.request == request) finishSmsDeletion(false) }, 20_000)
    }

    private fun smsDeletionResult(id: String, result: JSONObject) {
        val deletion = smsDeletion?.takeIf { it.request == id } ?: return
        val requested = deletion.messages.drop(deletion.next).take(50)
        val batch = requested.mapTo(mutableSetOf()) { it.id }
        val items = result.optJSONArray("applied")
        val applied = (0 until minOf(items?.length() ?: 0, 50)).mapNotNull { items?.opt(it) as? String }
            .filter { it in batch }.toSet()
        if (applied.isNotEmpty()) {
            val confirmed = requested.filter { it.id in applied }
            val receipts = result.smsDeletionReceipts(confirmed.size)?.filter { receipt -> confirmed.any(receipt::matches) }
                ?: return finishSmsDeletion(false)
            val data = state.data
            val knownRows = confirmed.filterNot { sms -> receipts.any { it.matches(sms) } }.mapNotNull { sms ->
                if (sms.row != null && (sms.id in data.smsLocal.deletedRows ||
                        data.messages.any { it.id == sms.id && it.row != null && it.row != sms.row })) {
                    SmsDeletionReceipt(sms.id, sms.row, sms.id)
                } else null
            }
            val matched = receipts + knownRows
            val ids = confirmed.filterNot { sms -> matched.any { it.matches(sms) } }.map { it.id } + matched.map { it.id }
            if (!updateData(data.deletingSms(ids.toSet(), matched))) return finishSmsDeletion(false)
        }
        deletion.allDeleted = deletion.allDeleted && applied == batch
        deletion.next += batch.size
        sendSmsDeletion()
    }

    private fun finishSmsDeletion(ok: Boolean) {
        val deletion = smsDeletion ?: return
        smsDeletion = null
        state.deletingSms = false
        state.changed()
        deletion.done(ok)
    }

    fun editSmsLocal(transform: (SmsLocal) -> SmsLocal): Boolean {
        val data = state.data
        val updated = transform(data.smsLocal)
        val deleted = updated.deleted - data.smsLocal.deleted
        if (!updateData(data.copy(smsLocal = updated, messages = data.messages.filterNot { it.id in deleted }))) return false
        val suppressed = (updated.muted - data.smsLocal.muted) + (updated.blocked - data.smsLocal.blocked)
        data.messages.filter { sms ->
            conversationKey(sms.address, data.country) in suppressed || updated.isGuardSpam(sms)
        }.forEach { clearSmsAlert(it.id) }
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

    val contactWriteDenied get() = state.connected && sharing != null && !state.canWriteContacts

    fun saveContact(contact: ReceivedContact?, name: String, numbers: List<String>, photo: String? = null, result: (String) -> Unit) {
        if (!state.connected || !state.canWriteContacts) { result("denied"); return }
        if (contactWrite != null) { result("busy"); return }
        if (contact != null && contact.revision == null) { result("stale"); return }
        val id = UUID.randomUUID().toString()
        val body = JSONObject().put("name", name).put("numbers", org.json.JSONArray(numbers))
        if (photo != null && !state.contactPhotos) { result("denied"); return }
        body.put("photo", photo)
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
        if (contact !in data.directory || (contact !in data.deviceContacts && sharing?.second == false)) return false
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
            applyMicrophoneMute(!muted)
            realAudioLog()?.add("Microphone muted=$muted")
            state.changed()
        }
    }

    fun enableMicrophone(id: String, allowed: Boolean) {
        if (!state.connected || audioID != id || !acceptsAudio(id) || !state.microphoneOffered || microphone) return
        prepareMicrophone(allowed)
        if (microphone) startMicrophone()
    }

    fun retryDeferredMicrophone() {
        if (microphoneDeferred) audioID?.let { enableMicrophone(it, allowed = true) }
    }

    private fun realAudioLog() = state.lastCallAudio?.takeIf { audioID != null && audioID == reportedAudioID }

    fun setSystemMuted(id: String, value: Boolean) {
        if (systemCalls[id] == null) return
        if (value != muted) realAudioLog()?.add("System microphone muted=$value")
        applyMicrophoneMute(value)
        state.changed()
    }

    private fun applyMicrophoneMute(value: Boolean) {
        muted = value
        audio?.microphoneMute?.setMuted(value)
        if (value) clearMicrophonePackets()
        state.microphoneLive = state.microphoneAvailable && !value
    }

    private var muted = false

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
                handler.removeCallbacks(linkWarning)
                alerts.cancel(LOST_ALERT)
                updateCallPriority()
                updateForeground()
                show(if (recovery?.ending == true) "Ending the call…" else if (link?.internetConnected == true) getString(R.string.r_internet) else "Connected over Bluetooth.")
            }
            "capabilities" -> {
                val firstCapabilities = sharing == null
                state.perSimAccounts = message.optBoolean("sim_phone_accounts")
                state.canControl = message.optBoolean("control")
                state.canDial = message.optBoolean("dial")
                state.canEndRealCalls = message.opt("end_call") != false
                state.callControls = message.optBoolean("call_controls")
                if (!state.callControls && state.managedCalls.isEmpty()) {
                    (message.opt("active_call_id") as? String)?.let { active ->
                        if (active.isEmpty() || runCatching { UUID.fromString(active).toString() == active }.getOrDefault(false)) {
                            if (recovery?.id?.let { it != active } == true) finishRecovery()
                            saveLiveCalls(state.data.closeCallHistory(active))
                        }
                    }
                }
                state.canSendSms = message.optBoolean("send_sms")
                state.audioMode = message.optString("audio", "none")
                supportsAudioRoute = message.optBoolean("audio_route")
                supportsAudioRouteV2 = message.optBoolean("audio_route_v2")
                resumeSupported = message.optBoolean("resume_call")
                persistentCallSupported = message.optBoolean("persistent_call")
                ringPresentationSupported = message.optBoolean("ring_presented")
                if (!audioRetryAcknowledged && message.optBoolean("audio_retry")) {
                    audioRetryAcknowledged = send("audio_retry_support", Companion.id())
                }
                requestCallRecovery()
                val grants = (message.opt("texts") as? Boolean) to (message.opt("contacts") as? Boolean)
                state.contactPhotos = grants.second == true && message.opt("contact_photo") == true
                state.canWriteContacts = grants.second == true && message.opt("contact_write") == true
                if (!state.canWriteContacts) contactWrite?.let { finishContactWrite(it.first, "unconfirmed") }
                val supportsPages = message.optBoolean("incremental_sync")
                supportsSmsLan = message.opt(SmsLanSync.CAPABILITY) == true
                state.recordingSupported = message.opt("recordings") == true
                if (!state.recordingSupported) {
                    state.recordingsLoading = false
                    state.recordings = null
                    state.recordingDownloadId = null
                    state.recordingDownloadError = null
                    recordingsRequestId = null
                }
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
                val callHistory = message.opt("call_history") as? Boolean
                val callHistoryChanged = sharesCallHistory != (callHistory == true)
                sharesCallHistory = callHistory == true
                if (callHistory == false) snapshot?.callsRevoked = true
                val restartSync = sharing != grants || supportsPages != incrementalSync || workflowChanged || callHistoryChanged
                if (restartSync) {
                    // Sender can discard already queued frames when sharing changes.
                    handler.removeCallbacks(syncTimeout)
                    snapshot?.lan?.close()
                    snapshot = null
                    state.syncing = false
                    syncAgain = false
                }
                sharing = grants
                incrementalSync = supportsPages
                if (grants.first == false) {
                    smsImportStarted = null
                    clearSmsAlerts()
                }
                if (restartSync && grants.first == false) state.attempts = emptyList()
                purgeRevokedData(grants.first == false, grants.second == false, callHistory == false)
                state.canDeleteSms = grants.first == true && message.optBoolean("sms_delete")
                state.canDeclineWithSms = message.optBoolean("call_decline_sms")
                val mirror = workflow && grants.first == true && message.optBoolean("sms_read_write")
                val generation = message.opt("sms_read_generation") as? String
                if (!mirror || generation != state.data.smsLocal.readGeneration) {
                    smsReadRequest = null
                    smsReadPaused = false
                    state.smsReadIssue = 0
                }
                val local = state.data.smsLocal.withReadAccess(mirror, generation)
                if (local != state.data.smsLocal && !updateData(state.data.copy(smsLocal = local))) {
                    smsReadPaused = true
                }
                if (restartSync || syncAgain && smsReadRequest == null) {
                    syncAgain = false
                    sync()
                }
                if (mirror) flushSmsRead()
                smsLookupSupported = message.optBoolean("sms_status")
                smsMessageIDSupported = message.optBoolean("sms_message_id")
                if (firstCapabilities && pendingSmsID != null) checkPendingSms()
                state.changed()
            }
            "contact_result" -> finishContactWrite(id, message.optString("status"))
            "ping" -> if (id.length == 36 && runCatching { UUID.fromString(id).toString().equals(id, true) }.getOrDefault(false)) {
                val diagnostic = message.optString("diagnostic") == "1"
                ConnectionCheck.respond(this, "android_receiver", ReceiverBluetooth.hasPermission(this),
                    current === this, id, diagnostic) { send("pong", id) }
                if (diagnostic) state.changed()
            }
            "pong" -> {
                ConnectionCheck.receivedPong(id)
                ConnectionCheck.reply(id)
            }
            DiagnosticReportWire.REQUEST -> if (DiagnosticReportWire.validId(id)) {
                val report = ConnectionCheck.receiverReport(this, ReceiverBluetooth.hasPermission(this),
                    current === this, audioProbes())
                send(DiagnosticReportWire.REPLY, id, JSONObject().put("report", report))
            }
            DiagnosticReportWire.AUDIO_PROBE -> recordAudioProbe(id)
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
                state.senderBattery?.let { level ->
                    val tier = senderBatteryTier(level)
                    if (tier > batteryTier) healthAlert(BATTERY_ALERT, ezcallContext().getString(SharedR.string.health_low, level))
                    if (tier == 0) alerts.cancel(BATTERY_ALERT)
                    batteryTier = tier
                }
                state.senderNetworkAllowed = message.opt("network_allowed") as? Boolean
                state.senderInternet = if (state.senderNetworkAllowed == true) {
                    message.opt(SenderNetwork.INTERNET.field) as? Boolean
                } else null
                state.senderInternetToggle = if (state.senderNetworkAllowed == true) {
                    message.opt(SenderNetwork.INTERNET_TOGGLE.field) as? Boolean
                } else null
                state.wifiTools = state.senderNetworkAllowed == true && message.opt("wifi_tools") == true
                state.senderWifi = (message.opt("wifi") as? Boolean).takeIf { state.wifiTools }
                if (state.senderWifi != true) state.wifiNetworks = null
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
            "phone_tools_result" -> if (phoneRequest?.id == id) finishPhoneTool(message)
            "call" -> message.call()?.let(::receiveCall)
            "call_error" -> if (id == pendingCallID || state.call(id) != null || id == recovery?.id) {
                if (state.call(id)?.state == "ringing") {
                    locallyAnswered.remove(id)
                }
                if (id == pendingCallID) {
                    pendingCall = null
                    state.pendingCall = false
                    if (audio == null) releaseMicrophone()
                }
                if (audioID == null && audioIntentID == id &&
                    (state.call(id)?.acceptsAudio() != true)) stopAudio()
                if (recovery?.id == id) finishRecovery()
                updateCallPriority()
                val detail = senderNotice(message.optString("message", "The sending phone could not complete the call action.").take(250))
                state.callError = id to detail
                show(detail)
            }
            "call_resumed" -> if (recovery?.let { it.id == id && !it.ending } == true) {
                val retainedWifi = hasRetainedWifiAudio()
                recovery = null
                handler.removeCallbacks(watchRetainedWifi)
                if (message.optBoolean("audio")) {
                    if (retainedWifi) link?.selectMedia(CallMedia.WIFI)
                    else if (keepsWifiAudio) stopPlayback()
                    show("Call reconnected.")
                    updateAudioReadiness()
                } else {
                    stopPlayback(notifySender = false)
                    show(if (state.call(id)?.state == "active") getString(R.string.r_call_restoring_audio) else "Call reconnected.")
                }
            }
            "sms" -> {
                val sms = message.sms()
                if (sms == null) Log.w("EzcallSms", "receiver live_invalid")
                else receiveSms(if (sms.direction == "in" && sms.read == null) sms.copy(read = false) else sms)
            }
            "sms_read_result" -> finishSmsRead(id, message)
            "sms_delete_result" -> smsDeletionResult(id, message)
            "sms_schedule_changed" -> if (watchSmsSchedules && state.canScheduleSms) requestSmsSchedules()
            "sms_schedule_result" -> finishSmsSchedule(id, message)
            "sync_changed" -> sync()
            "sms_result" -> if (id == pendingSmsID) {
                val sent = message.optBoolean("sent")
                finishSms(if (sent) "SMS sent." else senderNotice(message.optString("message", "The sending phone could not send this SMS.").take(250)))
                if (sent) {
                    if (smsMessageIDSupported && sharing?.first != false) {
                        val attempt = state.attempts.firstOrNull { it.sms.id == id }
                        if (attempt != null) {
                            val messageID = (message.opt("message_id") as? String)
                                ?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: "sent:$id"
                            val copy = attempt.sms.copy(id = messageID, confirmedRequest = id)
                            val data = state.data
                            if (messageID in data.smsLocal.deleted) {
                                state.attempts = state.attempts.filterNot { it.sms.id == id }
                                state.changed()
                            } else {
                                val confirmed = data.messages.firstOrNull { it.id == messageID }
                                    ?.copy(confirmedRequest = id) ?: copy
                                updateData(data.mergeSmsPage(listOf(confirmed), data.smsCursor))
                            }
                        }
                    }
                    sync()
                }
            }
            "sms_status" -> if (id == pendingSmsID && message.optString("state") == "unknown") finishSms(SMS_UNCONFIRMED)
            LanAudio.PREPARE_MESSAGE -> prepareLanAudio(id, message)
            "audio_start" -> startAudio(id, message)
            BleAudioChannel.SWITCH_REQUEST -> if (id == audioID && recovery == null && !calibratingAudio &&
                audioCommitted && audioSession != null && message.optInt("audio_session") == audioSession &&
                pendingReadyID > 0 && message.optInt("ready_id") == pendingReadyID && link?.switchToGatt() == true) {
                send(BleAudioChannel.SWITCH_ACK, id, JSONObject().put("audio_session", audioSession).put("ready_id", pendingReadyID))
            }
            LanAudio.REFRESH_MESSAGE -> if (id == audioID && recovery == null &&
                audioSession != null && message.opt("audio_session") == audioSession) {
                lanAudio?.updateOffer(message)
            }
            "audio_active" -> if (id == audioID && recovery == null && audioSession != null &&
                message.optInt("audio_session") == audioSession && pendingReadyID > 0 &&
                message.optInt("ready_id") == pendingReadyID && playbackReady && state.microphoneAvailable) {
                val mode = message.optString("mode")
                if (mode != "normal" && mode != "redirect") return
                handler.removeCallbacks(repeatReady)
                if (audioCommitted) return
                if (reportHealth) startHealthReports(id, message.optInt("audio_session"), pendingReadyID)
                audioCommitted = true
                recordAudioProbe(audioDiagnosticId, "active")
                realAudioLog()?.add("Sender call audio active in ${mode} mode")
                show(when {
                    numberTest -> getString(R.string.r_number_listen)
                    digitalAudioTest -> getString(R.string.r_calibration_digital)
                    calibratingAudio -> getString(R.string.r_calibration_listen)
                    else -> "Call audio is on this phone."
                })
            }
            "audio_calibration_speak", "audio_calibration_done" -> if (calibratingAudio && audioCommitted &&
                id == audioID && message.optInt("audio_session") == audioSession &&
                message.optInt("ready_id") == pendingReadyID) {
                if (type == "audio_calibration_done") numberTest = false
                show(getString(if (type == "audio_calibration_speak") R.string.r_calibration_speak else R.string.r_calibration_done))
            }
            "audio_retry", "audio_stop" -> if (id == audioID || audioID == null && audioIntentID == id) {
                val session = message.optInt("audio_session").takeIf { it > 0 }
                incomingAudioOffer?.takeIf { (call, offer) ->
                    call == id && offer.optInt("audio_session").takeIf { it > 0 } == session
                }?.let { incomingAudioOffer = null }
                if (audioSession != null && session != audioSession ||
                    audioSession == null && session != null && session < latestAudioSession) return
                val retrying = type == "audio_retry"
                val preserveMic = retrying || state.managedCalls.values.any { it.control?.owned == true }
                if (preserveMic) stopPlayback(notifySender = false) else stopAudio(notifySender = false)
                val messageText = if (retrying) "Connecting…" else senderNotice(message.optString("message").take(250))
                if (state.call(id)?.state != "held" || messageText.isNotEmpty()) {
                    show(messageText.ifEmpty { getString(R.string.r_call_audio_unavailable) }.take(250))
                }
            }
            "recordings_batch" -> receiveRecordings(id, message)
            "recording_lan" -> receiveRecordingLan(id, message)
            "recording_error" -> receiveRecordingError(id, message)
            "sync_lan", "sync_begin", "sms_batch", "sms_deleted_batch", "sms_unread_batch",
            "contacts_batch", "calls_batch", "sync_end", "error" -> receiveSyncControl(type, id, message)
            "unpair" -> if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
                // Stop reconnecting first: the Sender has already forgotten this phone.
                leaving = true
                dropPendingPersist()
                clearStoredData { result ->
                    result.onFailure { Log.w("EzcallReceiver", "Could not clear receiver data", it) }
                    runCatching { RelayConnectionService.unregister(this) }
                    state.paired = false
                    runCatching { ConnectionCheck.reset(this) }
                    diagnosticPreferences.edit().clear().apply()
                    syncPreferences.edit().clear().apply()
                    callAudioReportPreferences().edit().clear().apply()
                    RecentOtpIndex.clear()
                    state.lastSyncedAt = null
                    state.syncFailed = false
                    state.vaultUnreadable = false
                    state.dataLoading = false
                    audioDiagnosticId = null
                    state.data = ReceiverData()
                    state.attempts = emptyList()
                    runCatching { clearDownloadedRecordings() }
                    runCatching { stopAudio() }
                    runCatching { clearSmsAlerts() }
                    alerts.cancel(CALL_ALERT)
                    send("unpair_ack", id)
                    show("The sending phone removed this link.")
                    handler.postDelayed({ stopSelf() }, 700)
                }
            }
        }
    }

    private fun receiveCall(call: ReceivedCall) {
        if (preparedLanAudio?.first == call.id && (call.state == "ended" || call.state == "held" ||
                call.state == "active" && call.controlOffered == false)) clearPreparedLanAudio()
        if (pendingCall?.hides(call.id, call.state) == true) return
        val previous = state.inCall
        val priorManaged = state.managedCalls[call.id]
        if (call.control != null && priorManaged == null && call.state != "ended" && state.managedCalls.size >= 8) return
        val existing = state.data.calls.find { it.id == call.id }
        val action = pendingCall?.takeIf { it.id == call.id }?.command
        val prior = priorManaged ?: previous?.takeIf { it.id == call.id } ?: existing
        val kind = call.historyKind(prior, action)
        if (state.callError?.first == call.id && call.state != prior?.state) state.callError = null
        recovery?.let {
            if (it.id == call.id && call.controlOffered == false) finishRecovery()
            else if (it.id == call.id) it.confirmedActive = call.canRecoverControl()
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
        if (state.inCall?.id != previous?.id || state.inCall?.state != "active") setCallTransport(null)
        val completedAction = pendingCall?.takeIf { it.accepts(call.id, call.state) }
        if (completedAction != null) {
            pendingCall = null
            state.pendingCall = false
        }
        if (call.controlOffered == false && locallyAnswered.remove(call.id)) {
            if (pendingCallID == call.id) {
                pendingCall = null
                state.pendingCall = false
            }
        }
        val relinquished = call.controlOffered == false ||
            (priorManaged?.control?.owned == true && call.control?.owned == false)
        if (relinquished && (audioID == call.id || audioID == null && audioIntentID == call.id)) {
            if (state.managedCalls.values.any { it.control?.owned == true }) {
                stopPlayback()
                audioIntentID = null
            } else stopAudio()
        }
        if (recovery?.id == call.id && call.canRecoverControl()) requestCallRecovery()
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
            if (recovery?.id == call.id) finishRecovery("Call ended.")
            if (audioID == call.id || audioID == null && audioIntentID == call.id) {
                val preserveMic = call.control != null && state.managedCalls.values.any { it.control?.owned == true }
                if (preserveMic) stopPlayback() else stopAudio()
            }
            locallyAnswered.remove(call.id)
        }
        state.changed()
        val next = state.data.copy(calls = (listOf(call.copy(kind = kind)) + state.data.calls.filterNot { it.id == call.id })
            .sortedByDescending { it.date }.take(100))
        saveLiveCalls(next)
        if (completedAction != null && call.state != "dialing") {
            show(if (call.state == "ended") "Call ended." else "Call connected.")
        }
        if (call.state != "ringing" || relinquished) {
            incomingAudioOffer?.takeIf { it.first == call.id }?.let { (_, offer) ->
                incomingAudioOffer = null
                if (call.state == "active" && call.acceptsAudio()) startAudio(call.id, offer)
            }
        }
    }

    private fun receiveSms(sms: ReceivedSms) {
        val local = state.data.smsLocal
        val stored = state.data.messages.firstOrNull { it.id == sms.id }
        if (sharing?.first == false || local.isDeleted(sms) ||
            sms.row == null && stored == null && sms.id in local.deletedRows) {
            Log.d("EzcallSms", "receiver live_skipped sharing=${sharing?.first != false}")
            return
        }
        val known = stored != null || sms.row != null && state.data.messages.any { it.row == sms.row }
        val live = ReceiverSmsGuard.classifyIncoming(
            if (stored != null && sms.row == null) stored.copy(read = stored.read ?: sms.read) else sms,
            state.data.smsLocal
        )
        snapshot?.let { it.live = mergeSms(listOf(live), it.live, keepHistory = true) }
        var data = state.data.mergeSmsPage(listOf(live), state.data.smsCursor)
        if (!known && sms.direction == "in" && sms.read != true && sms.id !in data.smsLocal.read) {
            data = data.copy(smsLocal = data.smsLocal.copy(read = data.smsLocal.read + (sms.id to false)))
        }
        val saved = updateData(data)
        Log.i("EzcallSms", "receiver live known=$known saved=$saved named=${sms.address.any(Char::isLetter)}")
        if (saved && !known && state.data.smsLocal.unread(live)) alertSms(live)
    }

    fun refreshRecordings() {
        val current = state
        if (!current.connected || !current.recordingSupported) {
            current.recordingsError = getString(if (!current.connected) R.string.r_recordings_connect
                else R.string.r_recordings_sender_update)
            current.recordingsLoading = false
            current.changed()
            return
        }
        val id = UUID.randomUUID().toString()
        recordingsRequestId = id
        current.recordingsLoading = true
        current.recordingsError = null
        current.changed()
        if (!send("recordings", id)) {
            recordingsRequestId = null
            current.recordingsLoading = false
            current.recordingsError = getString(R.string.r_recordings_failed)
            current.changed()
            return
        }
        handler.postDelayed({
            if (recordingsRequestId == id) {
                recordingsRequestId = null
                state.recordingsLoading = false
                state.recordingsError = getString(R.string.r_recordings_failed)
                state.changed()
            }
        }, RECORDINGS_TIMEOUT_MS)
    }

    fun downloadRecording(meta: RecordingMeta) {
        if (state.recordingDownloadId != null) return
        if (!state.connected || !state.recordingSupported) {
            state.recordingDownloadError = getString(R.string.r_recordings_connect)
            state.changed()
            return
        }
        val request = UUID.randomUUID().toString()
        pendingDownloadRequestId = request
        pendingDownloadMeta = meta
        state.recordingDownloadId = meta.id
        state.recordingDownloadError = null
        state.changed()
        if (!send("recording_fetch", request, JSONObject().put("recording", meta.id))) {
            failRecordingDownload(getString(R.string.r_recordings_failed))
            return
        }
        handler.postDelayed({
            if (pendingDownloadRequestId == request) {
                failRecordingDownload(getString(R.string.r_recordings_transfer_failed))
            }
        }, DOWNLOAD_TIMEOUT_MS)
    }

    private fun receiveRecordings(id: String, message: JSONObject) {
        if (id != recordingsRequestId) return
        recordingsRequestId = null
        state.recordingsLoading = false
        val items = message.optJSONArray("items")
        if (items == null || items.length() > 100) {
            state.recordingsError = getString(R.string.r_recordings_failed)
            state.changed()
            return
        }
        val parsed = ArrayList<RecordingMeta>(items.length())
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            RecordingStore.readWire(item)?.let(parsed::add)
        }
        state.recordings = parsed
        state.recordingsError = null
        state.recordingDownloadError = null
        state.changed()
    }

    private fun receiveRecordingError(id: String, message: JSONObject) {
        if (id == recordingsRequestId) {
            recordingsRequestId = null
            state.recordingsLoading = false
            state.recordingsError = senderNotice(message.optString("message", "Could not load recordings.").take(250))
            state.changed()
            return
        }
        if (id != pendingDownloadRequestId) return
        failRecordingDownload(senderNotice(message.optString("message", "Could not transfer this recording.").take(250)))
    }

    private fun receiveRecordingLan(id: String, message: JSONObject) {
        val meta = pendingDownloadMeta?.takeIf { id == pendingDownloadRequestId } ?: return
        if (pendingDownloadImport != null) {
            failRecordingDownload(getString(R.string.r_recordings_transfer_failed))
            return
        }
        val offer = RecordingLanOffer.read(message)?.takeIf { it.recordingId == meta.id }
        if (offer == null) {
            failRecordingDownload(getString(R.string.r_recordings_transfer_failed))
            return
        }
        val store = RecordingStore.get(applicationContext)
        val imported = runCatching { store.beginImport(meta) }.getOrNull()
        if (imported == null) {
            failRecordingDownload(getString(R.string.r_recordings_transfer_failed))
            return
        }
        pendingDownloadImport = imported
        val client = RecordingLanClient(offer)
        pendingDownloadClient = client
        client.start(applicationContext, onChunk = { chunk ->
            if (pendingDownloadImport === imported) {
                runCatching { store.appendImport(imported, chunk) }.onFailure {
                    pendingDownloadClient?.cancel(0L)
                }
            }
        }, onFinished = { ok ->
            val finished = if (ok && pendingDownloadImport === imported) {
                runCatching { store.finishImport(imported) }.getOrElse {
                    runCatching { store.abortImport(imported) }
                    null
                } != null
            } else {
                runCatching { store.abortImport(imported) }
                false
            }
            handler.post {
                if (pendingDownloadImport === imported) {
                    pendingDownloadImport = null
                    pendingDownloadClient = null
                    pendingDownloadRequestId = null
                    pendingDownloadMeta = null
                    state.recordingDownloadId = null
                    state.recordingDownloadError = if (finished) null else getString(R.string.r_recordings_transfer_failed)
                    state.changed()
                }
            }
        })
    }

    private fun resetRecordingRequests() {
        pendingDownloadClient?.cancel(1_000L)
        pendingDownloadClient = null
        pendingDownloadImport?.let { runCatching { RecordingStore.get(applicationContext).abortImport(it) } }
        pendingDownloadImport = null
        pendingDownloadRequestId = null
        pendingDownloadMeta = null
        recordingsRequestId = null
        state.recordingDownloadId = null
        state.recordingsLoading = false
    }

    private fun clearDownloadedRecordings() {
        resetRecordingRequests()
        state.recordingDownloadError = null
        state.recordingsError = null
        state.recordings = null
        state.changed()
    }

    private fun failRecordingDownload(message: String) {
        pendingDownloadClient?.cancel(1_000L)
        pendingDownloadClient = null
        pendingDownloadImport?.let { runCatching { RecordingStore.get(applicationContext).abortImport(it) } }
        pendingDownloadImport = null
        pendingDownloadRequestId = null
        pendingDownloadMeta = null
        state.recordingDownloadId = null
        state.recordingDownloadError = message
        state.changed()
    }

    private fun receiveSyncControl(type: String, id: String, packet: JSONObject) {
        val stage = snapshot?.takeIf { it.id == id && !it.saving } ?: return
        if (!stage.wantsLan) {
            if (type != "sync_lan") receiveSnapshot(type, id, packet)
            return
        }
        when {
            type == "sync_begin" && stage.lan == null -> {
                // Sender can answer the original request directly over BLE.
                stage.wantsLan = false
                receiveSnapshot(type, id, packet)
            }
            type == "sync_lan" && stage.lan == null -> {
                val lan = runCatching { SmsLanSync.offer(id, packet) }.getOrElse { return retrySyncOverBle() }
                stage.lan = lan
                armSyncTimeout()
                if (snapshot !== stage) return
                lan.start(this, handler, onFrame = { frame ->
                    if (snapshot === stage) {
                        runCatching {
                            val frameType = frame.get("type") as String
                            lan.page.frame(frameType)
                            receiveSnapshot(frameType, id, frame)
                        }.onFailure { if (snapshot === stage) retrySyncOverBle() }
                    }
                }, onDone = { ok ->
                    if (snapshot === stage) {
                        if (!ok) retrySyncOverBle()
                        else runCatching {
                            lan.page.completeStream()
                            commitLanPage(stage, lan)
                        }.onFailure { if (snapshot === stage) retrySyncOverBle() }
                    }
                })
            }
            type == "sync_end" && stage.lan != null -> {
                val lan = checkNotNull(stage.lan)
                runCatching {
                    lan.page.completion(packet)
                    commitLanPage(stage, lan)
                }.onFailure { if (snapshot === stage) retrySyncOverBle() }
            }
            else -> retrySyncOverBle()
        }
    }

    private fun commitLanPage(stage: Snapshot, lan: SmsLanSync) {
        val end = lan.page.committable ?: return
        receiveSnapshot("sync_end", stage.id, end)
        if (snapshot === stage) {
            lan.close()
            stage.lan = null
            stage.wantsLan = false
            armSyncTimeout()
        }
    }

    private fun retrySyncOverBle() {
        val stage = snapshot?.takeIf { it.wantsLan } ?: return
        stage.lan?.close()
        snapshot = null
        smsLanRetryAfter = SystemClock.elapsedRealtime() + 30_000L
        Log.i("EzcallSms", "receiver SMS LAN interrupted; retrying over BLE")
        if (!state.connected || leaving || closing || !startSync(useLan = false)) {
            finishSync("Sync could not finish. Try again.")
        }
    }

    private fun receiveSnapshot(type: String, id: String, packet: JSONObject) {
        val stage = snapshot?.takeIf { it.id == id && !it.saving } ?: return
        armSyncTimeout()
        if (snapshot !== stage) return
        fun invalidPacket() {
            if (stage.wantsLan) retrySyncOverBle() else finishSync("Sync failed. Try again.")
        }
        when (type) {
            "sync_begin" -> {
                stage.begun = true
                stage.country = packet.optString("country").uppercase(java.util.Locale.ROOT)
                    .takeIf { it.length == 2 && it.all { letter -> letter in 'A'..'Z' } }.orEmpty()
            }
            "error" -> {
                Log.w("EzcallSms", "receiver sync_sender_error")
                finishSync(senderNotice(packet.optString("message", "Sync failed. Try again.").take(250)))
            }
            "sms_batch" -> if (stage.begun) {
                val items = packet.optJSONArray("items") ?: return invalidPacket()
                val messages = items.read(100, JSONObject::sms)
                if (stage.wantsLan && (messages.size != items.length() || stage.messages.size + messages.size > 100)) {
                    return invalidPacket()
                }
                messages.forEach { if (stage.messages.size < 100) stage.messages[it.id] = it }
            }
            "sms_deleted_batch" -> if (stage.begun && sharing?.first == true) {
                val deleted = packet.smsDeletionIDs() ?: return invalidPacket()
                val receipts = packet.smsDeletionReceipts(deleted.size) ?: return invalidPacket()
                if (receipts.any { it.id !in deleted }) return invalidPacket()
                stage.deletedSmsCount += packet.getJSONArray("ids").length()
                if (stage.deletedSmsCount > 5_000) return invalidPacket()
                stage.deletedSms.addAll(deleted)
                stage.deletionReceipts.addAll(receipts)
            }
            "sms_unread_batch" -> if (stage.begun && smsWorkflow) {
                val rows = packet.optJSONArray("rows") ?: return invalidPacket()
                if (rows.length() > 250 || stage.unreadRows.size + rows.length() > 5_000) return invalidPacket()
                for (index in 0 until rows.length()) {
                    val row = rows.optLong(index, -1)
                    if (row <= 0) return invalidPacket()
                    stage.unreadRows.add(row)
                }
            }
            "calls_batch" -> if (stage.begun && sharesCallHistory && !stage.callsRevoked) {
                val items = packet.optJSONArray("items") ?: return invalidPacket()
                val calls = items.read(CALL_HISTORY_LIMIT) { it.call() }
                if (calls.size != items.length() || stage.calls.size + calls.size > CALL_HISTORY_LIMIT || calls.any {
                    !it.id.startsWith("history:") || it.date !in 0 until 4_102_444_800_000L ||
                        it.state != "ended" || it.kind == null || it.duration == null
                }) return invalidPacket()
                calls.forEach { stage.calls[it.id] = it }
            }
            "contacts_batch" -> if (stage.begun) {
                val items = packet.optJSONArray("items") ?: return invalidPacket()
                val contacts = items.read(5_000, JSONObject::contact)
                if (stage.wantsLan && (contacts.size != items.length() || stage.contacts.size + contacts.size > 5_000)) {
                    return invalidPacket()
                }
                contacts.forEach {
                    if (stage.contacts.size < 5_000 && !it.id.startsWith(DEVICE_CONTACT_PREFIX)) stage.contacts[it.id] = it
                }
            }
            "sync_end" -> if (stage.begun) {
                val smsAllowed = sharing?.first != false
                val cursor = (packet.opt("smsCursor") as? String)?.let(SmsCursor::decode)
                val more = smsAllowed && packet.optBoolean("moreSMS")
                val version = (packet.opt("contactsVersion") as? String)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                val floor = (packet.opt("smsReadFloor") as? String)?.let(SmsCursor::decode)
                val ceiling = (packet.opt("smsReadCeiling") as? String)?.let(SmsCursor::decode)
                val hasReadState = packet.has("smsReadFloor") || packet.has("smsReadCeiling")
                if ((stage.wantsLan && stage.cursor != null && cursor == null) ||
                    (hasReadState && (!smsWorkflow || floor == null || ceiling == null || floor > ceiling || more)) ||
                    (packet.has("smsCursor") && (stage.cursor == null || cursor == null || cursor < stage.cursor)) ||
                    (more && (cursor == null || cursor == stage.cursor || stage.messages.isEmpty())) ||
                    (packet.has("contactsVersion") && version == null)) {
                    Log.w("EzcallSms", "receiver sync_invalid")
                    return invalidPacket()
                }
                val callVersion = packet.opt("callHistoryVersion") as? String
                if (packet.has("callHistoryVersion") && callVersion?.matches(Regex("[a-f0-9]{64}")) != true) {
                    return invalidPacket()
                }
                val updateContacts = sharing?.second != false && (stage.cursor == null || version != null)
                val updateCalls = callVersion != null && sharesCallHistory && !stage.callsRevoked
                val deleted = if (sharing?.first == true) stage.deletedSms.toSet() else emptySet()
                val workflow = smsWorkflow
                val importStarted = smsImportStarted
                val page = stage.messages.values + stage.live
                val before = state.data
                stage.saving = true
                fun discardLater(prepared: ReceiverVault.PreparedSync?) {
                    if (prepared == null) return
                    val task = Runnable { runCatching { prepared.discard() } }
                    if (runCatching { syncWriter.execute(task) }.isFailure) ReceiverDiskIo.execute { task.run() }
                }
                syncWriter.execute {
                    val prepared = runCatching { vault.beginSyncSave() }.getOrNull()
                    var keepPrepared = false
                    val result = if (prepared == null) Result.failure<Pair<ReceiverData?, Pair<List<String>, List<ReceivedSms>>>>(
                        IllegalStateException("Could not prepare vault save")
                    ) else runCatching {
                        val country = stage.country.ifEmpty { before.country }
                        var data = before.deletingSms(deleted, stage.deletionReceipts)
                        if (country != before.country) {
                            data = data.copy(country = country, smsLocal = data.smsLocal.normalizedThreads(country))
                        }
                        var alertRows: Collection<ReceivedSms> = emptyList()
                        if (smsAllowed) {
                            val incomingPage = page.map { ReceiverSmsGuard.classifyIncoming(it, data.smsLocal) }
                            alertRows = incomingPage
                            if (cursor != null) {
                                val previous = data
                                data = data.mergeSmsPage(incomingPage, cursor).copy(smsWorkflow = workflow || data.smsWorkflow,
                                    smsImportComplete = data.smsImportComplete || !more)
                                if (previous.smsImportComplete && stage.cursor != SmsCursor.START && (!workflow || previous.smsWorkflow)) {
                                    val known = previous.messages.mapTo(mutableSetOf()) { it.id }
                                    val unread = incomingPage.filter { it.direction == "in" && it.id !in known &&
                                        !data.smsLocal.isDeleted(it) && it.id !in data.smsLocal.read }.associate { it.id to false }
                                    if (unread.isNotEmpty()) data = data.copy(smsLocal = data.smsLocal.copy(read = data.smsLocal.read + unread))
                                }
                            } else if (stage.cursor == null && data.smsCursor == null) data = data.mergeSmsPage(incomingPage, null)
                            else if (stage.cursor == null) data = data.mergeSmsPage(incomingPage, data.smsCursor)
                            if (floor != null && ceiling != null) {
                                data = data.copy(messages = data.messages.map { sms ->
                                    if (sms.direction != "in" || sms.row == null || SmsCursor(sms.date, sms.row) !in floor..ceiling) sms
                                    else sms.copy(read = sms.row !in stage.unreadRows)
                                })
                            }
                        }
                        if (updateContacts) {
                            val contacts = stage.contacts.values.sortedBy { it.name.lowercase() }
                            data = data.copy(contacts = contacts, contactsVersion = version,
                                favoriteContacts = retainContactFavorites(data.directory, contacts + data.deviceContacts, data.favoriteContacts))
                        }
                        if (updateCalls) {
                            data = data.copy(importedCalls = stage.calls.values.toList(), callHistoryVersion = callVersion)
                        }
                        val changed = data != before
                        val cleared = if (hasReadState && changed) {
                            val unread = before.messages.filter(before.smsLocal::unread).mapTo(mutableSetOf()) { it.id }
                            data.messages.filter { it.id in unread && !data.smsLocal.unread(it) }.map { it.id }
                        } else emptyList()
                        val alerts = if (smsAllowed && stage.cursor != null &&
                            (importStarted != null || stage.cursor != SmsCursor.START)) {
                            data.newSyncedSmsAlerts(before, alertRows, System.currentTimeMillis(), importStarted)
                        } else emptyList()
                        if (changed) {
                            vault.prepareSyncSave(data, prepared)
                            keepPrepared = true
                        }
                        data.takeIf { changed } to (cleared to alerts)
                    }
                    if (!keepPrepared) prepared?.let { runCatching { it.discard() } }
                    handler.post {
                        if (snapshot !== stage || leaving || closing) {
                            stage.saving = false
                            discardLater(prepared.takeIf { keepPrepared })
                            return@post
                        }
                        val computed = result.getOrElse {
                            stage.saving = false
                            finishSync("Could not save the sync. Try again.")
                            return@post
                        }
                        if (state.data !== before) {
                            stage.saving = false
                            syncAgain = true
                            discardLater(prepared.takeIf { keepPrepared })
                            finishSync("Syncing the latest changes…")
                            return@post
                        }
                        val (data, rest) = computed
                        if (data == null) {
                            stage.saving = false
                            discardLater(prepared.takeIf { keepPrepared })
                            finishSync(if (more) "Syncing messages and contacts…" else "Messages and contacts are up to date.")
                            return@post
                        }
                        val (cleared, alerts) = rest
                        syncWriter.execute {
                            val committed = runCatching { vault.commitSyncSave(prepared!!) }
                            if (committed.isFailure) runCatching { prepared!!.discard() }
                            handler.post {
                                stage.saving = false
                                if (committed.isFailure) {
                                    finishSync("Could not save the sync. Try again.")
                                    return@post
                                }
                                if (snapshot !== stage || leaving || closing) return@post
                                if (state.data !== before) {
                                    syncAgain = true
                                    finishSync("Syncing the latest changes…")
                                    return@post
                                }
                                publishSavedData(data)
                                cleared.forEach(::clearSmsAlert)
                                alerts.forEach(::alertSms)
                                if (smsAllowed && cursor != null && !more) smsImportStarted = null
                                if (more) syncAgain = true
                                finishSync(if (more) "Syncing messages and contacts…" else "Messages and contacts are up to date.")
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Publishes [data] at once and writes it on [syncWriter]. Writes coalesce: only the latest snapshot
     * is written, and a full save also covers any call-journal update queued before it.
     */
    private fun updateData(data: ReceiverData, afterSaved: (() -> Unit)? = null): Boolean {
        if (!vault.writable) {
            show("Could not save relayed data on this phone.")
            return false
        }
        publishSavedData(data)
        persist(data, full = true, afterSaved)
        return true
    }

    private fun saveLiveCalls(next: ReceiverData) {
        if (next === state.data) return
        if (!vault.writable) {
            show("Could not save relayed data on this phone.")
            return
        }
        state.data = next
        state.changed()
        persist(next, full = false)
    }

    private val persistence = ReceiverPersistQueue()

    private fun persist(data: ReceiverData, full: Boolean, afterSaved: (() -> Unit)? = null) {
        if (!persistence.offer(data, full, afterSaved)) return
        val queued = runCatching {
            syncWriter.execute {
                persistence.drain(write = { pending, wantsFull ->
                    // [leaving] is checked under the vault lock so a clear() always wins over a late write.
                    vault.locked {
                        if (leaving) return@locked
                        if (wantsFull) vault.save(pending) else vault.saveLiveCalls(pending)
                    }
                }, failed = { error ->
                    Log.w("EzcallReceiver", "Could not save relayed data", error)
                    handler.post { if (!leaving) show("Could not save relayed data on this phone.") }
                })
            }
        }
        if (queued.isFailure) {
            // The writer only stops when the service is destroyed; keep the write off the main thread.
            ReceiverDiskIo.execute {
                persistence.drain(write = { pending, wantsFull ->
                    vault.locked { if (!leaving) { if (wantsFull) vault.save(pending) else vault.saveLiveCalls(pending) } }
                }, failed = { Log.w("EzcallReceiver", "Could not save relayed data", it) })
            }
        }
    }

    private fun dropPendingPersist() = persistence.clear()

    private fun publishSavedData(data: ReceiverData) {
        val removedRows = state.data.messages.filter { data.smsLocal.isDeleted(it) && !state.data.smsLocal.isDeleted(it) }
            .map { it.id }
        val deleted = (data.smsLocal.deleted - state.data.smsLocal.deleted) + removedRows
        if (deleted.isNotEmpty()) {
            state.attempts = state.attempts.filterNot { it.sms.id in deleted || it.syncedID in deleted }
            deleted.forEach(::clearSmsAlert)
        }
        if (data.messages !== state.data.messages) {
            state.attempts = reconcileAttempts(state.attempts, state.data.messages, data.messages, data.country)
        }
        state.data = data
        state.changed()
    }

    private fun purgeRevokedData(texts: Boolean, contacts: Boolean, history: Boolean) {
        val pending = vault.revokedData()
        val flags = pending or (if (texts) REVOKE_SMS else 0) or (if (contacts) REVOKE_CONTACTS else 0) or
            (if (history) REVOKE_CALL_HISTORY else 0)
        val retained = state.data.withoutRevokedData(flags)
        if (retained == state.data && pending == 0) return
        if (vault.writable) queueVaultTask { runCatching { vault.saveRevokedData(flags) } }
        val recorded = !vault.writable && runCatching { vault.saveRevokedData(flags) }.isSuccess
        state.data = retained
        val saved = updateData(retained) { runCatching { vault.saveRevokedData(0) } }
        if (!saved && !recorded) show("Could not save the sharing change on this phone.")
    }

    private fun queueVaultTask(task: () -> Unit) {
        val runnable = Runnable { task() }
        if (runCatching { syncWriter.execute(runnable) }.isFailure) ReceiverDiskIo.execute { runnable.run() }
    }

    private fun waitForCall(id: String, command: String, detail: String, quickEnd: Boolean = false) {
        val action = CallAction(id, command, SystemClock.elapsedRealtime(), quickEnd)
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
                val detail = "Call status was not confirmed. Check the sending phone."
                state.callError = id to detail
                show(detail)
            }
        }, 16_000)
    }

    private fun updateCallPriority() {
        val priority = !closing && (state.inCall != null || pendingCallID != null)
        link?.setCallPriority(priority)
        val active = priority && (state.connected || hasRetainedWifiAudio())
        if (active && !callWakeLock.isHeld) {
            callWakeLock.acquire(30 * 60_000L)
            handler.removeCallbacks(renewCallLock)
            handler.postDelayed(renewCallLock, 25 * 60_000L)
        } else if (!active) {
            handler.removeCallbacks(renewCallLock)
            if (callWakeLock.isHeld) callWakeLock.release()
        }
    }

    private val callWakeLock by lazy {
        getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "$packageName:receiver-call")
            .apply { setReferenceCounted(false) }
    }
    private val renewCallLock = object : Runnable {
        override fun run() {
            if (!closing && state.inCall != null && (state.connected || hasRetainedWifiAudio())) {
                callWakeLock.acquire(30 * 60_000L)
                handler.postDelayed(this, 25 * 60_000L)
            }
        }
    }

    private fun prepareMicrophone(requested: Boolean): Boolean {
        if (checkSelfPermission(permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        if (!requested) {
            return false
        }
        microphoneDeferred = false
        microphone = true
        val granted = runCatching { updateForeground() }.getOrNull()
        if (!microphoneForegroundAllowed(Build.VERSION.SDK_INT, granted)) {
            microphone = false
            microphoneDeferred = true
            realAudioLog()?.add("Microphone deferred: foreground type unavailable")
        }
        return microphone
    }

    private fun releaseMicrophone() {
        microphoneDeferred = false
        val wasEnabled = microphone
        microphone = false
        state.microphoneAvailable = false
        state.microphoneLive = false
        if (wasEnabled && !closing) runCatching { updateForeground() }
    }

    private fun clearPreparedLanAudio() {
        preparedLanAudio?.second?.close()
        preparedLanAudio = null
    }

    private fun prepareLanAudio(id: String, message: JSONObject) {
        if (audioID == id || preparedLanAudio?.first == id) return
        if (pendingCallID == id && pendingCall?.command == "call_end") return
        if (!state.call(id).canPrepareWifi(isDialing(id))) return
        val encoded = (message.opt("key") as? String)?.takeIf { it.length == 44 } ?: return
        val key = runCatching { java.util.Base64.getDecoder().decode(encoded) }.getOrNull() ?: return
        val path = try {
            if (key.size != 32) return
            LanAudio.connect(this, message, key, onAudio = { candidate, packet ->
                val receivedAt = SystemClock.elapsedRealtime()
                handler.post { if (lanAudio === candidate) playPacket(packet, ReceiverCallTransport.WIFI, receivedAt) }
            }, onFallback = { _, _, _ -> })
        } finally {
            key.fill(0)
        } ?: return
        clearPreparedLanAudio()
        preparedLanAudio = id to path
        handler.postDelayed({
            if (preparedLanAudio?.second === path) clearPreparedLanAudio()
        }, LanAudio.PREPARE_TIMEOUT_MS + 5_000)
    }

    private fun startAudio(id: String, message: JSONObject) {
        if (recovery != null) return
        val answer = pendingCall?.takeIf { it.id == id }?.command
        if (state.call(id)?.waitsForAnswerAudio(answer) == true) {
            incomingAudioOffer = id to message
            return
        }
        if (!acceptsAudio(id)) return
        val session = message.optInt("audio_session").takeIf { supportsAudioRouteV2 && it > 0 }
        if (session != null && session <= latestAudioSession) return
        val requestedMedia = message.optString(CallMedia.FIELD)
        val media = CallMedia.read(requestedMedia)
        if (requestedMedia.isNotEmpty() && media == null) return
        val offerReceivedAt = SystemClock.elapsedRealtime()
        val diagnosticId = message.optString("diagnostic_id").takeIf(DiagnosticReportWire::validId)
        recordAudioProbe(diagnosticId, "offered")
        Log.i("EzcallReceiver", "Call audio offer received")
        val keyBytes = runCatching { java.util.Base64.getDecoder().decode(message.getString("key")) }.getOrNull()
        if (keyBytes?.size != 32) {
            keyBytes?.fill(0)
            return
        }
        stopPlayback(notifySender = false)
        link?.selectMedia(media)
        val cipher = Wire.AudioSeal(keyBytes, Wire.AudioSeal.IPHONE_TO_ANDROID, Wire.AudioSeal.ANDROID_TO_IPHONE)
        seal = cipher
        audioID = id
        audioDiagnosticId = diagnosticId
        audioIntentID = id
        audioSession = session
        calibratingAudio = session != null && message.optBoolean("audio_calibration")
        digitalAudioTest = calibratingAudio && message.optBoolean("audio_digital")
        numberTest = calibratingAudio && !digitalAudioTest && message.optBoolean("audio_number")
        reportHealth = !calibratingAudio && session != null && message.optBoolean("audio_health")
        keepsWifiAudio = session != null && media == CallMedia.WIFI && !calibratingAudio &&
            message.opt(LanAudio.KEEP_CAPABILITY) == true
        dtmfOffered = message.optBoolean("dtmf")
        if (session != null) latestAudioSession = session
        val offeredLanPcm = message.optBoolean(LanPcm.CAPABILITY)
        if (preparedLanAudio?.first == id) {
            if (media == CallMedia.WIFI && message.optBoolean(LanAudio.PREPARED_FIELD)) {
                lanAudio = preparedLanAudio?.second
                preparedLanAudio = null
            } else clearPreparedLanAudio()
        }
        if (lanAudio == null && (audioSession != null || media == CallMedia.WIFI)) {
            lanAudio = LanAudio.connect(this, message, keyBytes, onAudio = { path, packet ->
                val receivedAt = SystemClock.elapsedRealtime()
                handler.post { if (lanAudio === path) playPacket(packet, ReceiverCallTransport.WIFI, receivedAt) }
            }, onFallback = { path, packet, expires ->
                handler.post {
                    if (media == null && !offeredLanPcm && lanAudio === path && microphoneSending()) {
                        link?.sendAudio(packet, expires, expires - 80)
                    }
                }
            })
        }
        keyBytes.fill(0)
        pairedAudio = message.optBoolean("audio_pairs")
        val directOpus = NativeCallOpus.acceptsDownlink(media, message.optBoolean(NativeCallOpus.CAPABILITY), pairedAudio)
        lanPcm = offeredLanPcm && lanAudio != null
        if (lanPcm) Log.i("EzcallReceiver", "10 ms PCM Wi-Fi audio negotiated")
        armSyncTimeout()
        state.microphoneOffered = message.optBoolean("uplink")
        if (!state.microphoneOffered) {
            releaseMicrophone()
        }
        val manager = getSystemService(AudioManager::class.java)
        if (reportedAudioID != id) {
            microphoneRepairs = DeviceRepairs(limit = 1)
            reportedAudioID = id
            state.lastCallAudio = AudioTestLog("Receiver", now = SystemClock::elapsedRealtime).apply {
                describeDevice(this@ReceiverService)
                add("Audio offer at ${java.time.Instant.now()}")
                link?.describeLink(this)
            }
        }
        val diagnostics = realAudioLog()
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
                    updateAudioReadiness()
                }
            }
        }, { error ->
            handler.post {
                if (seal === cipher) {
                    diagnostics?.add("Audio playback exception: ${error.javaClass.simpleName}")
                    stopPlayback()
                    show(ezcallContext().getString(R.string.r_playback_failed))
                }
            }
        }, onTestDetail = detail,
            onCalibrationSpeech = if ((calibratingAudio || reportHealth) && session != null) {
                {
                    handler.post {
                        if (seal === cipher && audioCommitted && pendingReadyID > 0) {
                            if (reportHealth) healthPlayed = true
                            else {
                                recordAudioProbe(diagnosticId, "downlink_played")
                                send("audio_calibration_played", id,
                                    JSONObject().put("audio_session", session).put("ready_id", pendingReadyID))
                            }
                        }
                    }
                    Unit
                }
            } else null,
            paired = pairedAudio, directOpus = directOpus)
        if (state.microphoneOffered && microphoneDeferred) prepareMicrophone(requested = true)
        if (microphone) startMicrophone()
    }

    private fun startHealthReports(id: String, session: Int, ready: Int) {
        val cipher = seal ?: return
        var window = 0
        fun reset() {
            healthReceived = false
            healthSent = 0
            healthPlayed = false
        }
        reset()
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!audioCommitted || seal !== cipher || audioID != id ||
                    audioSession != session || pendingReadyID != ready) return
                if (recovery == null) {
                    send("audio_health", id, JSONObject().put("audio_session", session).put("ready_id", ready)
                        .put("window", ++window).put("received", healthReceived).put("played", healthPlayed)
                        .put("mic_expected", state.microphoneOffered && !muted)
                        .put("sending", !muted && healthSent >= 20))
                }
                reset()
                handler.postDelayed(this, 3_000)
            }
        }, 3_000)
    }

    private fun acceptsAudio(id: String): Boolean {
        if (pendingCallID == id && pendingCall?.command == "call_end") return false
        return state.call(id)?.acceptsAudio() ?: (pendingCallID == id &&
            pendingCall?.command in setOf("call_answer", "call_dial"))
    }

    private fun startMicrophone() {
        val id = audioID ?: return
        val media = audio ?: return
        val cipher = seal ?: return
        fun currentCapture() = audio === media && seal === cipher && audioID == id && acceptsAudio(id)
        if (!microphone || !state.microphoneOffered || !state.connected || recovery != null || !currentCapture()) return
        val diagnostics = realAudioLog()
        val payloadLimit = link?.audioPayloadLimit()?.takeIf { it > 0 } ?: return
        diagnostics?.add("Microphone Opus payload limit: $payloadLimit bytes")
        val mute = media.microphoneMute
        mute.setMuted(muted)
        val pinnedWifi = link?.usesPinnedWifi() == true
        val pcmPath = lanAudio?.takeIf { lanPcm && !pinnedWifi }
        val sendRaw: ((ByteArray, Long, MicrophoneMute.State) -> Boolean)? = pcmPath?.let { path ->
            { bytes, capturedAt, capture ->
                if (!path.ready()) false else {
                    val frame = bytes.copyOf()
                    val expires = minOf(SystemClock.elapsedRealtime() + LanPcm.QUEUE_MS, capturedAt + PcmCaptureClock.MAX_DELAY_MS)
                    handler.post {
                        if (lanAudio === path && currentCapture() && mute.accepts(capture) && microphoneSending()) {
                            if (path.send(cipher.seal(frame), expires) && reportHealth) healthSent++
                        }
                    }
                    true
                }
            }
        }
        media.startMicrophone(payloadLimit, sendRaw, send = { bytes, capturedAt, capture ->
            val readyAt = SystemClock.elapsedRealtime()
            val expires = minOf(readyAt + 80, capturedAt + PcmCaptureClock.MAX_DELAY_MS)
            handler.post {
                if (!currentCapture()) return@post
                diagnostics?.count(AudioTestMetric.UPLINK_ENCODED)
                if (!mute.accepts(capture) || !microphoneSending()) return@post
                if (SystemClock.elapsedRealtime() >= expires) {
                    diagnostics?.count(AudioTestMetric.UPLINK_STALE)
                    return@post
                }
                val queued = runCatching {
                    val packet = cipher.seal(bytes)
                    val sent = if (pinnedWifi) lanAudio?.send(packet, expires) == true
                        else (!lanPcm && lanAudio?.send(packet, expires) == true) ||
                            link?.sendAudio(packet, expires, readyAt) == true
                    sent
                }.onFailure { error -> diagnostics?.add("Microphone packet could not be sealed or queued: ${error.javaClass.simpleName}") }.getOrDefault(false)
                if (queued && reportHealth) healthSent++
                diagnostics?.count(if (queued) AudioTestMetric.UPLINK_QUEUED else AudioTestMetric.UPLINK_QUEUE_REJECTED)
            }
        }, onRecording = {
            handler.post {
                if (currentCapture()) {
                    state.microphoneAvailable = true
                    state.microphoneLive = !muted
                    Log.i("EzcallReceiver", "Microphone capture started")
                    updateAudioReadiness()
                }
            }
        }, onInterrupted = {
            handler.post {
                if (currentCapture()) {
                    state.microphoneAvailable = false
                    state.microphoneLive = false
                    clearMicrophonePackets()
                    pauseAudioRoute()
                    updateAudioReadiness()
                }
            }
        }, onError = { error ->
            handler.post {
                if (seal === cipher) {
                    Log.w("EzcallReceiver", "Microphone capture failed", error)
                    diagnostics?.add("Microphone capture exception: ${error.javaClass.simpleName}")
                    clearMicrophonePackets()
                    releaseMicrophone()
                    microphoneDeferred = true
                    pauseAudioRoute()
                    updateAudioReadiness()
                    if (error !is SecurityException && !calibratingAudio && !muted &&
                        microphoneRepairs.reserve(SystemClock.elapsedRealtime())) {
                        handler.postDelayed({
                            if (!closing && !leaving && currentCapture() && microphoneDeferred &&
                                recovery == null && !muted && appVisible() &&
                                checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                diagnostics?.add("Retrying interrupted microphone in the foreground")
                                retryDeferredMicrophone()
                            }
                        }, 750L)
                    }
                }
            }
        })
    }

    private fun microphoneSending() = state.microphoneOffered && state.microphoneLive &&
        (state.connected && recovery == null || hasRetainedWifiAudio()) &&
        (audioSession == null || audioCommitted)

    private fun hasRetainedWifiAudio(): Boolean =
        keepsWifiAudio && audioCommitted && playbackReady && state.microphoneAvailable &&
            recovery?.permitsRetainedWifi(audioID) == true &&
            state.call(audioID)?.let { it.state == "active" && it.acceptsAudio() } == true &&
            lanAudio?.ready() == true

    private fun clearMicrophonePackets() {
        lanAudio?.discardPending()
        link?.clearMicrophonePackets()
    }

    private fun updateAudioReadiness() {
        handler.removeCallbacks(retryAudioReadiness)
        val id = audioID ?: return
        if (!playbackReady || !state.connected || recovery != null) return
        if (supportsAudioRoute && state.microphoneAvailable && pendingReadyID == 0) {
            val revision = ++lastReadyID
            pendingReadyID = revision
            val body = audioSession?.let { JSONObject().put("audio_session", it).put("ready_id", revision) }
            val queued = send("audio_ready", id, body ?: JSONObject())
            if (!queued) {
                pendingReadyID = 0
                handler.postDelayed(retryAudioReadiness, 300)
            } else if (audioSession != null && pendingReadyID == revision && !audioCommitted) {
                handler.removeCallbacks(repeatReady)
                handler.postDelayed(repeatReady, 3_000)
            }
            realAudioLog()?.add("Receiver audio ready: sent=$queued")
        }
        if (audioID == id && state.connected) {
            when {
                state.microphoneAvailable && (audioSession == null || audioCommitted) ->
                    show("Call audio is on this phone.")
                state.microphoneOffered && !state.microphoneAvailable -> show(
                    when {
                        checkSelfPermission(permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                            "Allow microphone access to take the call."
                        microphoneDeferred -> ezcallContext().getString(R.string.r_mic_deferred)
                        else -> "Connecting…"
                    })
                !state.microphoneOffered -> show("Listening on this phone. Speak into the sending phone.")
                else -> state.changed()
            }
        }
    }

    private fun pauseAudioRoute() {
        handler.removeCallbacks(repeatReady)
        handler.removeCallbacks(retryAudioReadiness)
        val revision = pendingReadyID
        val session = audioSession
        pendingReadyID = 0
        audioCommitted = false
        setCallTransport(null)
        lanAudio?.discardPending()
        audio?.discardPlayback()
        if (!supportsAudioRoute || (session != null && revision == 0)) return
        val id = audioID ?: return
        val body = session?.let { JSONObject().put("audio_session", it).put("ready_id", revision) }
        send("audio_paused", id, body ?: JSONObject())
    }

    private fun playPacket(packet: ByteArray, transport: ReceiverCallTransport,
                           receivedAt: Long = SystemClock.elapsedRealtime()) {
        if (recovery != null && (transport != ReceiverCallTransport.WIFI || !hasRetainedWifiAudio()) ||
            audioSession != null && !audioCommitted) return
        val raw = lanPcm && transport == ReceiverCallTransport.WIFI
        if (raw && packet.size != LanPcm.PACKET_BYTES) return
        val cipher = seal ?: return
        val frame = cipher.open(packet)
        if (frame != null) {
            val sequence = Wire.AudioSeal.sequence(packet)
            if (reportHealth) healthReceived = true
            downlinkReception.record(sequence, transport, raw, pairedAudio)?.let { realAudioLog()?.add(it) }
            if (raw) {
                audio?.offer(frame, sequence, receivedAt, raw = true)
            } else if (pairedAudio) {
                val (first, second) = Wire.AudioSeal.splitPair(frame) ?: return
                audio?.offer(first, sequence * 2, receivedAt)
                audio?.offer(second, sequence * 2 + 1, receivedAt)
            } else audio?.offer(frame, sequence, receivedAt)
            val call = state.inCall
            if (playbackReady && call?.id == audioID && call?.state == "active") {
                if (transport == ReceiverCallTransport.WIFI) lastWifiAudioAt = receivedAt
                if (transport.canReplaceWifi(lastWifiAudioAt?.let { receivedAt - it })) setCallTransport(transport)
            }
        }
    }

    private fun setCallTransport(transport: ReceiverCallTransport?) {
        if (transport == null) lastWifiAudioAt = null
        if (state.callTransport == transport) return
        state.callTransport = transport
        if (!closing) alerts.notify(LINK_ALERT, linkNotification())
        state.changed()
    }

    private fun stopPlayback(notifySender: Boolean = true) {
        handler.removeCallbacks(repeatReady)
        handler.removeCallbacks(retryAudioReadiness)
        val downlink = downlinkReception.finish()
            ?: "${if (lanAudio == null) "BLE" else "Call"} downlink RX: received=0 missingInSpan=0 missingAudioMs=0"
        clearMicrophonePackets()
        realAudioLog()?.let { report ->
            report.add(downlink)
            audio?.playbackSummary()?.let { report.add(it) }
            report.add("Receiver closing the audio path")
            callAudioReportPreferences().edit().putString("last", report.text(CALL_AUDIO_REPORT_TITLE)).apply()
        }
        if (notifySender) pauseAudioRoute()
        setCallTransport(null)
        pendingReadyID = 0
        audioCommitted = false
        keepsWifiAudio = false
        handler.removeCallbacks(watchRetainedWifi)
        lanAudio?.close()
        lanAudio = null
        audio?.close()
        audio = null
        seal = null
        audioID = null
        audioSession = null
        dtmfOffered = false
        numberTest = false
        lastReadyID = 0
        pairedAudio = false
        lanPcm = false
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

    private fun stopAudio(notifySender: Boolean = true) {
        stopPlayback(notifySender)
        incomingAudioOffer = null
        audioIntentID = null
        releaseMicrophone()
        muted = false
    }

    private var batteryTier = 0
    private val linkWarning = Runnable {
        if (!closing && !leaving && state.paired && !state.connected)
            healthAlert(LOST_ALERT, ezcallContext().getString(SharedR.string.health_lost))
    }

    private fun healthAlert(id: Int, message: String) {
        if (!alerts.areNotificationsEnabled()) return
        alerts.notify(id, NotificationCompat.Builder(this, "sender_health")
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(ezcallContext().getString(R.string.r_receiver_name))
            .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true).setContentIntent(open()).build())
    }

    private fun disconnected() {
        alerts.cancel(BATTERY_ALERT)
        if (closing || leaving) {
            alerts.cancel(LOST_ALERT)
            handler.removeCallbacks(linkWarning)
        } else if (state.connected) handler.postDelayed(linkWarning, 120_000L)
        clearPreparedLanAudio()
        resetRecordingRequests()
        incomingAudioOffer = null
        realAudioLog()?.add("Bluetooth disconnected during call audio")
        val hadUnconfirmedSms = pendingSmsID != null && !pendingSmsRecoverable
        handler.removeCallbacks(smsTimeout)
        checkingSms = false
        smsLookupSupported = false
        smsMessageIDSupported = false
        latestAudioSession = 0
        audioRetryAcknowledged = false
        val interruptedCall = state.call(audioID)?.takeIf { it.canRecoverControl() }
            ?: state.call(audioIntentID)?.takeIf { it.canRecoverControl() }
            ?: state.inCall?.takeIf { persistentCallSupported && it.canRecoverControl() }
            ?: state.managedCalls.values.firstOrNull { persistentCallSupported && it.canRecoverControl() }
        val pendingDial = pendingCall?.takeIf { persistentCallSupported && it.command == "call_dial" }
        val interruptedID = interruptedCall?.id ?: pendingDial?.id
        if (recovery == null && state.connected && resumeSupported && !leaving && !closing &&
            interruptedID != null) {
            val interrupted = ReceiverCallRecovery(interruptedID, SystemClock.elapsedRealtime() + ReceiverCallRecovery.WINDOW_MS,
                persistent = persistentCallSupported)
            recovery = interrupted
            if (link?.radioOn() == true && hasRetainedWifiAudio()) {
                realAudioLog()?.add("Keeping authenticated Wi-Fi audio during Bluetooth recovery")
                handler.post(watchRetainedWifi)
            } else if (audioSession != null) {
                stopPlayback(notifySender = false)
            } else {
                pendingReadyID = 0
                audioCommitted = false
            }
            handler.postDelayed({
                if (recovery === interrupted) {
                    if (interrupted.persistent) {
                        if (!interrupted.ending) show(getString(R.string.r_call_waiting_to_reconnect))
                    } else if (interrupted.ending) finishUnconfirmedRecoveryEnd(interrupted)
                    else finishRecovery()
                }
            }, ReceiverCallRecovery.WINDOW_MS)
        } else if (recovery == null || leaving || closing) {
            recovery = null
            state.inCall = null
            stopAudio()
        } else recovery?.let {
            it.confirmedActive = false
            it.requested = false
        }
        if (!hasRetainedWifiAudio()) setCallTransport(null)
        state.connected = false
        state.callError = null
        state.smsReadIssue = 0
        state.managedCalls = recovery?.let { interrupted ->
            state.managedCalls.filter { (id, call) ->
                id == interrupted.id || interrupted.persistent && call.control?.owned == true && call.canRecoverControl()
            }
        }.orEmpty()
        if (leaving || closing) {
            locallyAnswered.clear()
        }
        state.callControls = false
        resumeSupported = false
        persistentCallSupported = false
        ringPresentationSupported = false
        presentedRing = null
        state.perSimAccounts = false
        state.canControl = false
        state.canDial = false
        state.canSendSms = false
        state.canDeleteSms = false
        state.canDeclineWithSms = false
        finishSmsDeletion(false)
        state.contactPhotos = false
        state.canWriteContacts = false
        contactWrite?.let { finishContactWrite(it.first, "unconfirmed") }
        state.senderBattery = null
        senderSignal = null
        state.senderNetworkAllowed = null
        state.wifiTools = false
        state.senderWifi = null
        state.wifiNetworks = null
        state.senderInternet = null
        state.senderInternetToggle = null
        state.senderStatusSeen = false
        state.phoneTools = null
        if (leaving || closing || phoneRequest?.keepOnReconnect != true) {
            if (state.phoneToolsPending) state.phoneToolOutcome = "unknown"
            state.phoneToolsPending = false
            phoneRequest = null
        }
        state.carrierSession = null
        state.carrierText = null
        state.simRoutes = null
        if (state.networkPending) state.networkFailed = true
        state.networkPending = false
        pendingNetworkID = null
        state.audioMode = "none"
        if (hadUnconfirmedSms || leaving || closing) {
            if (pendingSmsID != null) setSmsStatus(SMS_UNCONFIRMED)
            pendingSmsID = null
            pendingSmsRecoverable = false
        }
        state.pendingSms = pendingSmsID != null
        state.syncing = false
        snapshot?.lan?.close()
        snapshot = null
        syncAgain = false
        sharing = null
        smsWorkflow = false
        sharesCallHistory = false
        smsReadRequest = null
        smsReadPaused = false
        smsScheduleRequest = null
        refreshSmsSchedules = false
        state.canScheduleSms = false
        state.schedules = null
        state.scheduleBusy = false
        state.scheduleCreated = null
        incrementalSync = false
        supportsSmsLan = false
        smsLanRetryAfter = 0L
        handler.removeCallbacks(syncTimeout)
        lastCallAlert = null
        awaitingSystemCall = null
        pendingCall = pendingDial?.takeIf { recovery?.id == it.id }
        state.pendingCall = pendingCall != null
        updateCallPriority()
        if (hadUnconfirmedSms) smsUnconfirmed = true
        alerts.cancel(CALL_ALERT)
        if (state.paired && !leaving && !closing) saveLiveCalls(state.data.closeCallHistory(recovery?.id.orEmpty()))
        if (!closing) updateForeground()
        state.changed()
    }

    private var smsUnconfirmed = false

    private fun finishUnconfirmedRecoveryEnd(interrupted: ReceiverCallRecovery) {
        val detail = "Call status was not confirmed. Check the sending phone."
        state.callError = interrupted.id to detail
        finishRecovery(detail)
    }

    private fun requestCallRecovery() {
        handler.removeCallbacks(retryCallRecovery)
        val interrupted = recovery ?: return
        if (!state.connected || !resumeSupported) return
        if (!interrupted.ending && state.call(interrupted.id) == null && pendingCall?.id == interrupted.id) return
        val command = interrupted.nextCommand(SystemClock.elapsedRealtime()) ?: return
        if (command == "call_end" && !state.canEndRealCalls) {
            finishRecovery("Call status was not confirmed. Check the sending phone.")
            return
        }
        interrupted.requested = if (command == "call_end") send(command, interrupted.id) else {
            val hasAudio = if (keepsWifiAudio) hasRetainedWifiAudio() else seal != null
            send(command, interrupted.id, JSONObject().put("audio", if (hasAudio) "1" else "0"))
        }
        if (!interrupted.requested) handler.postDelayed(retryCallRecovery, 300)
    }

    private fun finishRecovery(detail: String = getString(R.string.r_call_connection_lost)) {
        val interrupted = recovery ?: return
        recovery = null
        stopAudio()
        if (!interrupted.confirmedActive) {
            state.managedCalls = state.managedCalls - interrupted.id
            if (state.inCall?.id == interrupted.id) state.inCall = state.managedCalls.values.foregroundCall()
            if (!interrupted.ending && state.paired && !leaving && !closing) {
                saveLiveCalls(state.data.closeCallHistory(matching = interrupted.id))
            }
        }
        updateCallPriority()
        show(detail)
    }

    private fun finishSync(detail: String) {
        val outcome = syncOutcome(detail)
        if (outcome != null) {
            state.syncFailed = !outcome
            if (outcome) {
                val now = System.currentTimeMillis()
                state.lastSyncedAt = now
                syncPreferences.edit().putLong("last_synced", now).apply()
            }
        }
        snapshot?.lan?.close()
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
        if (pendingSmsRecoverable) queueVaultTask { runCatching { vault.savePendingSms(null) } }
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
        val transport = state.callTransport
        val signal = senderSignal.takeIf { state.connected && transport == null }
        val detail = if (transport != null) {
            localized.getString(transport.label)
        } else if (signal != null) {
            localized.getString(R.string.r_sender_cellular_signal, signal, SenderNetwork.MAX_SIGNAL_LEVEL)
        } else localized.getString(if (state.connected) R.string.r_bt_connected else R.string.r_wait_sender)
        return Notification.Builder(this, "link")
            .setSmallIcon(transport?.icon ?: SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(localized.getString(R.string.r_receiver_name))
            .setContentText(detail)
            .apply { if (signal != null) setProgress(SenderNetwork.MAX_SIGNAL_LEVEL, signal, false) }
            .setContentIntent(open())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    private fun updateForeground(): Int? = when (val outcome = updateForegroundOutcome()) {
        is ForegroundOutcome.Started -> outcome.type
        else -> null
    }

    private fun fallbackNotification(): Notification {
        val localized = ezcallContext()
        return Notification.Builder(this, "link")
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(localized.getString(R.string.r_receiver_name))
            .setContentText(localized.getString(R.string.r_wait_sender))
            .setContentIntent(open())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    private fun updateForegroundOutcome(): ForegroundOutcome {
        val link = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (ReceiverBluetooth.needsLocation()) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        val types = link or (if (Build.VERSION.SDK_INT >= 30 && microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        val notification = runCatching { linkNotification() }.getOrElse {
            Log.w("EzcallReceiver", "Could not build the link notification", it)
            null
        } ?: runCatching { fallbackNotification() }.getOrElse {
            Log.w("EzcallReceiver", "Could not build a fallback notification", it)
            return ForegroundOutcome.Failed
        }
        // Android 14+ rejects some types (notably microphone) while the app is in the background.
        // Fall back to narrower types instead of crashing the service.
        for (attempt in foregroundTypeFallbacks(types, link)) {
            try {
                startForeground(LINK_ALERT, notification, attempt)
                return ForegroundOutcome.Started(attempt)
            } catch (error: Exception) {
                val kind = classifyForegroundError(Build.VERSION.SDK_INT,
                    notAllowed = Build.VERSION.SDK_INT >= 31 &&
                        error is android.app.ForegroundServiceStartNotAllowedException,
                    security = error is SecurityException,
                    illegalState = error is IllegalStateException,
                    illegalArgument = error is IllegalArgumentException)
                when (kind) {
                    ForegroundErrorKind.NOT_ALLOWED -> {
                        Log.w("EzcallReceiver", "Foreground service start is not allowed", error)
                        return ForegroundOutcome.NotAllowed
                    }
                    ForegroundErrorKind.RETRY_NARROWER ->
                        Log.w("EzcallReceiver", "Foreground service types $attempt were not allowed", error)
                    ForegroundErrorKind.FATAL -> throw error
                }
            }
        }
        runCatching { alerts.notify(LINK_ALERT, notification) }
        return ForegroundOutcome.Failed
    }

    fun canActOnCallNotification(callID: String?): Boolean =
        isCurrentCallNotification(callID, lastCallAlert, state.pendingCall) && state.canPresentIncoming(callID) &&
            awaitingSystemCall != callID && systemCalls[callID] == null

    fun ringPresented(callID: String) {
        val call = state.call(callID) ?: return
        if (!ringPresentationSupported || presentedRing == callID || !state.connected || !state.canControlCurrentCall ||
            call.state != "ringing" || call.controlOffered == false || !canAnswerWithAudio(callID) ||
            alerts.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return
        if (send("ring_presented", callID)) presentedRing = callID
    }

    fun ringFallback(callID: String) {
        val call = state.inCall
        if (awaitingSystemCall != callID || call?.id != callID ||
            call.state != "ringing" || systemCalls[callID] != null) return
        awaitingSystemCall = null
        state.changed()
        if (state.presentedCall == callID || !alerts.areNotificationsEnabled()) return
        val callChannel = callNotificationChannelId(alerts)
        val screen = PendingIntent.getActivity(this, 0, receiverCallScreen(callID), PendingIntent.FLAG_IMMUTABLE)
        val fullScreenAllowed = Build.VERSION.SDK_INT < 34 || alerts.canUseFullScreenIntent()
        val locale = ezcallContext()
        val incoming = locale.getString(R.string.r_call_incoming)
        val description = locale.getString(R.string.r_call_from_sender)
        val caller = if (call.address.isBlank()) description else
            state.data.name(call.address, description).let { if (it == call.address) locale.receiverNumberDisplay(it) else it }
        val public = NotificationCompat.Builder(this, callChannel)
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(incoming)
            .setContentText(description)
            .setContentIntent(screen)
        val builder = NotificationCompat.Builder(this, callChannel)
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(incoming)
            .setContentText(caller)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(screen)
            .setOngoing(true)
        if (fullScreenAllowed) builder.setFullScreenIntent(screen, true)
        if (canActOnCallNotification(callID)) {
            val answer = PendingIntent.getActivity(this, 0,
                receiverCallScreen(callID).setAction(ANSWER_CALL_NOTIFICATION)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val decline = if (canEnd(callID)) PendingIntent.getBroadcast(this, 0,
                Intent(this, DeclineCallNotification::class.java).setIdentifier(callID), PendingIntent.FLAG_IMMUTABLE)
                else null
            if (decline != null && fullScreenAllowed) {
                builder.setStyle(NotificationCompat.CallStyle.forIncomingCall(
                    Person.Builder().setName(caller.ifBlank { description }).build(), decline, answer))
                public.setStyle(NotificationCompat.CallStyle.forIncomingCall(
                    Person.Builder().setName(description).build(), decline, answer))
            } else {
                for (version in listOf(builder, public)) {
                    version.addAction(SharedR.drawable.ic_call, locale.getString(R.string.r_answer), answer)
                    if (decline != null) version.addAction(R.drawable.receiver_end, locale.getString(R.string.r_decline), decline)
                }
            }
        }
        if (canReplyToCall(callID)) {
            val reply = Intent(this, SmsNotificationAction::class.java)
                .setAction(SmsNotificationAction.DECLINE).setIdentifier(callID).putExtra("id", callID)
            val action = PendingIntent.getBroadcast(this, 0, reply, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
            builder.addAction(NotificationCompat.Action.Builder(0, locale.getString(R.string.r_decline_with_sms), action)
                .addRemoteInput(androidx.core.app.RemoteInput.Builder(SmsNotificationAction.TEXT)
                    .setLabel(locale.getString(R.string.sms_reply)).build())
                .setAuthenticationRequired(true).setShowsUserInterface(false).build())
        }
        val notification = builder.setPublicVersion(public.build()).build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        alerts.notify(CALL_ALERT, notification)
        if (alerts.getNotificationChannel(callChannel)?.let { it.importance >= NotificationManager.IMPORTANCE_HIGH &&
                it.sound != null } == true) {
            handler.postDelayed({
                if (lastCallAlert == callID && alerts.activeNotifications.any { it.id == CALL_ALERT }) ringPresented(callID)
            }, 250)
        }
    }

    private fun alertSms(sms: ReceivedSms) {
        val thread = conversationKey(sms.address, state.data.country)
        val allowed = alerts.areNotificationsEnabled()
        val channelBlocked = alerts.getNotificationChannel("messages")?.importance == NotificationManager.IMPORTANCE_NONE
        val muted = thread in state.data.smsLocal.muted
        val blocked = thread in state.data.smsLocal.blocked
        val guarded = state.data.smsLocal.isGuardSpam(sms)
        if (!allowed || channelBlocked || muted || blocked || guarded || !state.data.smsLocal.unread(sms)) {
            Log.i("EzcallSms", "receiver alert_skipped allowed=$allowed channelBlocked=$channelBlocked muted=$muted blocked=$blocked guarded=$guarded")
            return
        }
        val locale = ezcallContext()
        val body = sms.body.ifBlank { locale.getString(R.string.r_open_message_alert) }
        val redacted = Notification.Builder(this, "messages")
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(locale.getString(R.string.r_new_relayed))
            .build()
        alerts.notify("sms:${sms.id}", SMS_ALERT, NotificationCompat.Builder(this, "messages")
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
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
                if (smsCopyCode(sms.body) != null) {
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
        Log.i("EzcallSms", "receiver alert_submitted silent=${state.inCall?.state == "active"}")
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
            mode == "two_way" && !micAllowed -> R.string.r_dial_microphone_needed
            else -> null
        }

        private const val PAIR = "pairing"
        private const val LINK_ALERT = 20
        private const val CALL_ALERT = 21
        private const val SMS_ALERT = 22
        private const val BATTERY_ALERT = 23
        private const val LOST_ALERT = 24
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

internal fun callNotificationChannelId(alerts: NotificationManager): String {
    // Android freezes channel sound on creation. Keep an existing user's explicit choice.
    val legacy = alerts.getNotificationChannel("calls")
    return if (legacy != null && (legacy.hasUserSetImportance() ||
            (Build.VERSION.SDK_INT >= 30 && legacy.hasUserSetSound()))) legacy.id else "ringing_calls"
}

internal fun isCurrentCallNotification(id: String?, alertID: String?, pending: Boolean) =
    id != null && id == alertID && !pending

internal class DeclineCallNotification : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.identifier ?: return
        val service = ReceiverService.current ?: return
        if (service.canActOnCallNotification(id)) service.end(id)
    }
}

private fun Context.receiverResumeNotice(message: Int = R.string.r_resume_after_boot) =
    resumeNotice(ReceiverActivity::class.java, "sender_health", SharedR.string.health_channel,
        SharedR.drawable.ic_ezcall_notification, R.string.r_receiver_name, message)

internal class ReceiverBoot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED) ||
            !PairKey(context).exists()) return
        when {
            ReceiverBluetooth.needsLocation() -> context.receiverResumeNotice()
            !ReceiverBluetooth.hasPermission(context) -> context.receiverResumeNotice(R.string.r_nearby_denied)
            else -> runCatching { ReceiverService.start(context) }.onFailure { context.receiverResumeNotice() }
        }
    }
}
