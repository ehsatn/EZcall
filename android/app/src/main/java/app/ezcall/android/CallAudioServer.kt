package app.ezcall.android

import app.ezcall.android.AudioDiagnostics.Stage
import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.AudioRouting
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Call audio component started as shell or root. It exchanges call audio with an authenticated ezcall relay on loopback.
 */
@SuppressLint("MissingPermission")
class CallAudioServer private constructor(private val token: ByteArray) {
    private val audio: AudioManager? by lazy(::audioManager)
    private val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
    private val isolateAndroid13Tx = firmware.supportsAndroid13Tx(Build.VERSION.SDK_INT)
    private val directRoot = android12Audio() && Process.myUid() == 0
    private val recorderRoute = legacyRecorderSdk() && !directRoot
    private val hanofer by lazy {
        if (HanoferAudio.matchesDevice() && Process.myUid() == 0) runCatching {
            HanoferAudio(checkNotNull(audio))
        }.getOrNull() else null
    }
    private val clients = AtomicInteger()
    private val handset = HandsetAudio()
    private var media: Media? = null
    @Volatile private var lastCheck = "none"

    private fun serve(socket: Socket) {
        var owner: Media? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 3_000
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val (type, hello) = AudioBridge.read(input)
            if (type != AudioBridge.HELLO || hello.size != 17) return
            val client = hello.copyOfRange(1, 17)
            val server = AudioBridge.nonce()
            val capabilities = (if (canIntercept() == true) AudioBridge.CAN_INJECT else 0) or
                AudioBridge.CAN_CONTROL_NETWORK or AudioBridge.CAN_CONTROL_RADIO
            AudioBridge.write(output, AudioBridge.SERVER_HELLO, byteArrayOf(AudioBridge.VERSION.toByte(),
                capabilities.toByte()) + server + AudioBridge.serverProof(token, client, server))
            val (kind, proof) = AudioBridge.read(input)
            if (kind != AudioBridge.AUTH || !AudioBridge.matches(AudioBridge.clientProof(token, client, server), proof)) return
            socket.soTimeout = 0
            while (true) {
                val (message, payload) = AudioBridge.read(input)
                when (message) {
                    AudioBridge.START, AudioBridge.START_CALIBRATION, AudioBridge.START_ACOUSTIC, AudioBridge.START_DIGITAL -> {
                        val (attempt, request) = requireNotNull(AudioBridge.untag(payload))
                        require(attempt > 0)
                        val requestStart = requireNotNull(AudioBridge.CallStart.decode(request))
                        val acoustic = message == AudioBridge.START_ACOUSTIC
                        val digital = message == AudioBridge.START_DIGITAL
                        require(!(digital || acoustic) || requestStart.allowsAcoustic(supportsHandsetAudioIsolation()))
                        val route = when {
                            directRoot -> requireNotNull(requestStart.android12Direct(Process.myUid()))
                            recorderRoute -> requireNotNull(requestStart.recorderRoute(Build.VERSION.SDK_INT, Process.myUid()))
                            else -> requestStart
                        }
                        owner = start(output, attempt, route, message != AudioBridge.START, acoustic, digital)
                    }
                    AudioBridge.STOP -> {
                        val restore = AudioBridge.stopRestoresHandset(payload)
                        synchronized(this) {
                            val current = owner
                            if (current != null && current === media) {
                                current.close(restore)
                                media = null
                            } else if (restore && media == null) {
                                releaseHanofer()
                                handset.resumeHandset()
                            }
                        }
                        owner = null
                    }
                    AudioBridge.RECEIVER_READY -> {
                        val (readiness, extra) = requireNotNull(AudioBridge.untag(payload))
                        val keepSilent = AudioBridge.pauseKeepsHandsetSilent(readiness, extra)
                        synchronized(this) {
                            if (owner === media) {
                                if (keepSilent && (supportsHandsetAudioIsolation() || isolateAndroid13Tx)) {
                                    runCatching { handset.keepSilentUntilIdle() }
                                        .onFailure { log("Could not fully silence handset during Bluetooth recovery: ${it.javaClass.simpleName}") }
                                }
                                owner?.setReceiverReady(readiness)
                            }
                        }
                    }
                    AudioBridge.PCM, AudioBridge.WIFI_UPLINK_PCM -> AudioBridge.untag(payload)?.let { (readiness, frame) ->
                        owner?.play(readiness, frame, wifi = message == AudioBridge.WIFI_UPLINK_PCM)
                    }
                    AudioBridge.DTMF -> {
                        val digit = payload.singleOrNull()?.toInt()?.toChar()
                        if (digit != null && digit in AudioBridge.DTMF_DIGITS) owner?.queueDtmf(digit)
                    }
                    AudioBridge.DIAGNOSE -> AudioBridge.write(output, AudioBridge.DIAGNOSTICS, diagnostics())
                    AudioBridge.END_FOREGROUND -> {
                        require(hanofer != null && payload.size == 9)
                        val request = java.nio.ByteBuffer.wrap(payload)
                        val sent = request.long
                        val expected = request.get().toInt()
                        val accepted = runCatching {
                            val context = AudioProcessContext.context
                            val telecom = context.getSystemService(android.telecom.TelecomManager::class.java)
                            @Suppress("DEPRECATION")
                            val state = context.getSystemService(TelephonyManager::class.java).callState
                            AudioBridge.validEndRequest(expected, state, SystemClock.elapsedRealtime() - sent) &&
                                android.telecom.TelecomManager::class.java.getMethod("endCall").invoke(telecom) == true
                        }.getOrDefault(false)
                        log("Hanofer foreground end accepted=$accepted")
                    }
                    AudioBridge.CALL_PROGRESS -> {
                        require(payload.isEmpty())
                        val progress = CellularCallProgress.read()
                        AudioBridge.write(output, AudioBridge.CALL_PROGRESS, byteArrayOf(progress.wire.toByte()))
                    }
                    AudioBridge.NETWORK -> {
                        val result = runCatching { SenderNetworkControl.respond(AudioProcessContext.context, payload, ::log) }
                        AudioBridge.write(output, AudioBridge.NETWORK, result.getOrElse { "{}".toByteArray() })
                    }
                    AudioBridge.RADIO -> {
                        val result = runCatching {
                            SenderRadioTools.respond(AudioProcessContext.context, org.json.JSONObject(Wire.decode(payload)))
                        }.onFailure { error -> log("Radio request failed: ${error.javaClass.simpleName}") }
                        AudioBridge.write(output, AudioBridge.RADIO, (result.getOrNull()?.toString() ?: "{}").toByteArray())
                    }
                    AudioBridge.SHUTDOWN -> {
                        log("Shutdown requested")
                        synchronized(this) {
                            if (handset.holdingSilence) {
                                AudioBridge.write(output, AudioBridge.ERROR, ByteArray(0))
                                return
                            }
                            media?.close()
                            releaseHanofer()
                            handset.resumeHandset()
                        }
                        SenderRadioTools.restorePendingAirplane()
                        exitProcess(0)
                    }
                }
            }
        } catch (_: IOException) {
        } catch (_: IllegalArgumentException) {
        } finally {
            runCatching { socket.close() }
            synchronized(this) {
                owner?.takeIf { it === media }?.let(::stop)
            }
            clients.decrementAndGet()
        }
    }

    private var modemWatch: ScheduledFuture<*>? = null

    private fun isolateHanofer() {
        val modem = hanofer ?: return
        if (modemWatch == null) modemWatch = routeChecks.scheduleWithFixedDelay({
            synchronized(this@CallAudioServer) {
                if (audio?.mode == AudioManager.MODE_NORMAL) releaseHanofer()
            }
        }, 300, 300, TimeUnit.MILLISECONDS)
        modem.isolate()
        log("Hanofer handset mute requested")
    }

    private fun releaseHanofer() {
        if (modemWatch == null) return
        if (hanofer?.restore() == false) {
            log("Hanofer handset restore failed")
            return
        }
        modemWatch?.cancel(false)
        modemWatch = null
        log("Hanofer handset mute released")
    }

    private fun start(output: DataOutputStream, attempt: Int, request: AudioBridge.CallStart,
                      calibration: Boolean, acoustic: Boolean, digital: Boolean): Media? {
        val redirect = request.mode == AudioBridge.MODE_REDIRECT
        val next = Media(output, attempt, redirect, request.fastCapture, calibration, request.isolateHandset || isolateAndroid13Tx,
            request.allowsMicTrial(calibration, supportsHandsetAudioIsolation()), request.method, request.sim, acoustic, digital,
            (request.monitorRate && !calibration) || isolateAndroid13Tx)
        synchronized(this) {
            media?.close()
            media = null
            val opened = runCatching { next.open() }.onFailure {
                log("Couldn't open call audio: ${it.javaClass.simpleName}")
            }
            if (opened.isFailure || (next.record == null && !next.captureAfterVolume) || (!redirect && next.track == null)) {
                if (opened.exceptionOrNull() is HandsetIsolationException) next.stage = Stage.ISOLATION
                next.close()
                val reason = when {
                    opened.exceptionOrNull() is HandsetIsolationException -> AudioBridge.HANDSET_ISOLATION_FAILED
                    next.telephonyAudioUnavailable -> AudioBridge.TELEPHONY_AUDIO_UNAVAILABLE
                    else -> "Call audio is unavailable on the receiver."
                }
                next.send(AudioBridge.ROUTE_FAILED, reason.toByteArray())
                log("Two-way call audio route unavailable")
                return null
            }
            next.openedAt = SystemClock.elapsedRealtime()
            log(if (redirect) "Call downlink opened for redirect" else "Two-way call audio opened")
            try {
                next.send(AudioBridge.STARTED, byteArrayOf((AudioBridge.DOWNLINK or AudioBridge.UPLINK).toByte()))
            } catch (error: IOException) {
                next.close()
                throw error
            }
            media = next
            next.begin()
        }
        return next
    }

    private fun stop(owner: Media) {
        synchronized(this) {
            if (media !== owner) return
            owner.close()
            media = null
        }
    }

    @SuppressLint("InlinedApi") // Redirection uses telephony devices opened only on Android 13 and later.
    private inner class Media(private val output: DataOutputStream, private val attempt: Int,
                              val allowRedirect: Boolean, private val fastCapture: Boolean,
                              private val calibration: Boolean, private val requireIsolation: Boolean,
                              private val micTrial: Boolean, private val method: HandsetMethod,
                              private val sim: SimPath, private val acoustic: Boolean, private val digital: Boolean, private val monitorRate: Boolean) {
        @Volatile private var digitalSession: DigitalCalibration? = null
        @Volatile private var probeSession: AcousticCalibration? = null
        private var rxPort: AudioDeviceInfo? = null
        private var txPort: AudioDeviceInfo? = null
        private val samsungRedirect = when {
            A22CallAudio.shellDevice() && Process.myUid() == 2000 -> A22CallAudio.allowsRedirect(Process.myUid(), sim,
                allowRedirect, requireIsolation, method, micTrial)
            A32CallAudio.device() -> A32CallAudio.allowsRedirect(Process.myUid(), sim,
                allowRedirect, requireIsolation, method, micTrial)
            else -> false
        }
        private val a22Shell = A22CallAudio.shellDevice() && Process.myUid() == 2000 && (samsungRedirect || A22CallAudio.allows(Process.myUid(), sim,
            !allowRedirect, requireIsolation, method, micTrial))
        private val pinnedRx = sim.rx || samsungRedirect
        private val samsungMode = if (samsungRedirect) AudioManager.MODE_CALL_REDIRECT else AudioManager.MODE_IN_CALL
        private val samsungRecorder = samsungRedirect || a22Shell || (A32CallAudio.device() && A32CallAudio.allows(Process.myUid(), sim,
            !allowRedirect, requireIsolation, method, micTrial))
        private var modemProbe: String? = null
        private val txTrace = if (A32CallAudio.device()) A32TxTrace() else null
        private val survey = if (calibration && !digital && !acoustic) OutputSurvey() else null

        private fun surveyOutputs(phase: String) {
            survey?.start(phase) { CallMicGain.AndroidPorts(checkNotNull(audio)).outputGraph() }
        }
        private var txPreference: Boolean? = null

        private fun traceTx(phase: String) {
            txTrace?.snapshot(phase) { CallMicGain.AndroidPorts(checkNotNull(audio)).a32Snapshot() }
        }
        private val portAuthorization by lazy {
            // The public recorder and preferred-device APIs enforce their own permissions.
            // A recorder-capable shell need not have the global routing privilege.
            val required = when {
                recorderRoute -> listOf("CAPTURE_AUDIO_OUTPUT", "RECORD_AUDIO")
                samsungRedirect -> listOf("CAPTURE_AUDIO_OUTPUT", "MODIFY_AUDIO_ROUTING", "RECORD_AUDIO",
                    "CALL_AUDIO_INTERCEPTION", "MODIFY_PHONE_STATE")
                samsungRecorder -> listOf("CAPTURE_AUDIO_OUTPUT", "MODIFY_AUDIO_ROUTING", "RECORD_AUDIO", "CALL_AUDIO_INTERCEPTION")
                directRoot -> listOf("CAPTURE_AUDIO_OUTPUT", "MODIFY_AUDIO_ROUTING", "RECORD_AUDIO")
                else -> listOf("CALL_AUDIO_INTERCEPTION", "CAPTURE_AUDIO_OUTPUT", "MODIFY_AUDIO_ROUTING")
            }
            required.all { name ->
                AudioProcessContext.context.checkPermission("android.permission.$name", Process.myPid(), Process.myUid()) ==
                    PackageManager.PERMISSION_GRANTED
            }
        }

        @Volatile private var running = true
        private val isolateHandset = supportsHandsetAudioIsolation()
        private val holdHandsetSilence = fastCapture && isolateHandset && !requireIsolation
        // Wait for the authenticated receiver, then set minimum volume before opening capture.
        val captureAfterVolume = Build.VERSION.SDK_INT >= 33 &&
            requireIsolation && method == HandsetMethod.LOW && sim == SimPath.SYSTEM && !allowRedirect
        private val extraUplinkFrames = if (allowRedirect) 0 else firmware.normalUplinkExtraFrames
        private val burstFrames = if (allowRedirect || calibration || sim != SimPath.SYSTEM) 0 else firmware.normalBurstFrames
        private val uplink = ArrayBlockingQueue<AudioBridge.QueuedPcm>(
            AudioBridge.uplinkQueueFrames(fastCapture, extraUplinkFrames, burstFrames))
        private val uplinkOverflow = AtomicInteger()
        private val receivedMs = AtomicInteger()
        private val voicedMs = AtomicInteger()
        private val missingMs = AtomicInteger()
        private val downlinkMs = AtomicInteger()
        private val downlinkVoicedMs = AtomicInteger()
        private val measureLevels = calibration || firmware.skipPassiveMonitor(calibration) || samsungRecorder || directRoot || recorderRoute || firmware == SenderFirmware.NOTHING_PHONE_2A_CALIBRATION ||
            firmware == SenderFirmware.NOKIA_61_PL2_AUDIO || firmware == SenderFirmware.GALAXY_A05_DZL1_AUDIO ||
            firmware == SenderFirmware.REDMI_OCEAN_AUDIO || firmware == SenderFirmware.GALAXY_A14_AUDIO
        // Per-stream maxima only. No PCM or time series are retained for diagnostics.
        @Volatile private var rxRawPeak = 0
        @Volatile private var rxSentPeak = 0
        @Volatile private var txInputPeak = 0
        @Volatile private var txOutputPeak = 0
        @Volatile private var echoSuppressedMs = 0
        private val expiredFrames = AtomicInteger()
        private val writtenReceiverBytes = AtomicLong()
        private val startedAt = SystemClock.elapsedRealtime()
        @Volatile private var outputType: Int? = null
        @Volatile private var readError: Int? = null
        @Volatile private var writeError: Int? = null
        private val deferMonitor = firmware.deferMonitor(calibration, allowRedirect, sim, method)
        @Volatile private var firstRxVoiceMs: Long? = null
        @Volatile private var firstTxVoiceMs: Long? = null
        @Volatile private var firstPcmMs: Long? = null
        private var activeRoute: String? = null
        private var muteRequested: Boolean? = null
        private var microphoneMuted: Boolean? = null
        private var playback: String? = null
        private var rxPorts: Int? = null
        private var txPorts: Int? = null
        private val atOpenRx get() = rxPorts?.let { it > 0 }
        private val atOpenTx get() = txPorts?.let { it > 0 }
        private var atOpenIntercept: Boolean? = null
        @Volatile private var observedPaths: DirectCallPaths? = null
        @Volatile private var uplinkVerdict: String? = null
        private var openError: String? = null
        private var reported = false
        var stage = Stage.INTERCEPT_UNAVAILABLE
        var telephonyAudioUnavailable = false
            private set
        private val dtmf = ArrayBlockingQueue<Char>(12)
        private val workers = mutableListOf<Thread>()
        private val echoFilter = if (allowRedirect) null else CallEchoFilter(modemMix = recorderRoute || hanofer != null || sim == SimPath.CALL_RX)
        private val downlinkGain = if (hanofer != null && !calibration) HanoferDownlink() else null
        private val returnEcho = if (downlinkGain != null) CallEchoFilter(modemMix = true) else null
        var record: AudioRecord? = null
        @Volatile var track: AudioTrack? = null
            private set
        var openedAt = 0L
        @Volatile private var readiness = 0
        private val receiverReady get() = readiness > 0
        private var watch: ScheduledFuture<*>? = null
        @Volatile private var readyAt = 0L
        @Volatile private var uplinkGeneration = 0
        @Volatile private var failed = false
        @Volatile private var lastDownlinkAt = 0L
        @Volatile private var check: UplinkCheck? = null
        @Volatile private var monitor: Thread? = null
        @Volatile private var checkedRevision = 0
        @Volatile private var lastWriteAt = 0L
        private var stall: String? = null
        @Volatile private var voiceAtActivation = 0
        private var trialDeadline: Long? = null

        // Keep the handset silent in both normal and redirect recorder trials.
        private val isolatedPort = requireIsolation && (isolateHandset || samsungRecorder ||
            (directRoot && sim == SimPath.BOTH) || (recorderRoute && sim == SimPath.TX) || (sim.tx && !sim.rx && isolateAndroid13Tx))

        fun open() {
            var interceptionChecked = false
            if (isolateAndroid13Tx && (method == HandsetMethod.GAIN || micTrial)) {
                openError = "permission_denied"
                return
            }
            if (sim != SimPath.SYSTEM && (!isolatedPort || !portAuthorization ||
                    (!directRoot && !samsungRecorder && !firmware.supportsPath(sim, Build.VERSION.SDK_INT)) ||
                    micTrial || !sim.allowed(!allowRedirect, method))) {
                openError = "permission_denied"
                return
            }
            if (allowRedirect && !isolateHandset && !samsungRedirect) {
                stage = Stage.REDIRECT_UNAVAILABLE
                return
            }
            stage = Stage.CALL_MODE
            // OFFHOOK can precede Telecom entering cellular call mode.
            val deadline = SystemClock.elapsedRealtime() + CALL_AUDIO_OPEN_TIMEOUT_MS
            while (true) {
                val mode = audio?.mode
                val inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_CALL_REDIRECT
                if (inCall) {
                    if (isolateAndroid13Tx && (!handset.holdingSilence || !handset.isSilent(muteMic = true))) {
                        muteRequested = true
                        handset.keepSilentUntilIdle(allowMinimum = captureAfterVolume)
                    }
                    // TX can appear later than MODE_IN_CALL. Don't mute a handset with no available route.
                    if (!interceptionChecked) interceptionChecked = checkInterception()
                    if (!interceptionChecked || (!samsungRecorder && !allowRedirect)) surveyOutputs("before")
                    if (interceptionChecked && record == null) {
                        isolateHanofer()
                        if (requireIsolation && (!handset.holdingSilence ||
                                (sim != SimPath.SYSTEM && !handset.isSilent(muteMic = true)))) {
                            muteRequested = true
                            handset.keepSilentUntilIdle(allowMinimum = method.reduced)
                        }
                        if (samsungRecorder && !handset.isSilent(true)) throw HandsetIsolationException()
                        if (!captureAfterVolume) {
                            stage = Stage.DOWNLINK_OPEN
                            openTelephonyDownlink()
                        }
                    }
                    if (record != null || (captureAfterVolume && interceptionChecked)) {
                        stage = Stage.WAITING_RECEIVER
                        if (allowRedirect) return
                        stage = Stage.UPLINK_OPEN
                        if (track == null) openUplink()
                        if (samsungRecorder && track == null) return // all rates have already been probed
                        if (track != null) {
                            stage = Stage.WAITING_RECEIVER
                            return
                        }
                    }
                } else {
                    telephonyAudioUnavailable = false
                }
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return
                // Poll mode quickly, but give a HAL that refused the streams time before reopening them.
                Thread.sleep(minOf(remaining, if (inCall) CALL_AUDIO_RETRY_MS else AUDIO_READY_POLL_MS))
            }
        }

        private fun checkInterception(): Boolean {
            traceTx("before")
            val interceptable = canIntercept()
            atOpenIntercept = interceptable
            rxPorts = telephonyPortCount(AudioManager.GET_DEVICES_INPUTS)
            txPorts = telephonyPortCount(AudioManager.GET_DEVICES_OUTPUTS)
            telephonyAudioUnavailable = false
            if (samsungRecorder) {
                stage = Stage.INTERCEPT_UNAVAILABLE
                if (!Samsung13Recorder.canProbe(audio?.mode == AudioManager.MODE_IN_CALL, rxPorts, txPorts, portAuthorization))
                    return false
                rxPort = uniqueTelephonyPort(AudioManager.GET_DEVICES_INPUTS)
                return rxPort != null
            }
            if (recorderRoute) {
                txPort = uniqueTelephonyPort(AudioManager.GET_DEVICES_OUTPUTS)
                if (txPorts == 0 && txPort == null && isolatedPort && portAuthorization &&
                    firmware.retryRecorderPort(Build.VERSION.SDK_INT)) {
                    // A31 can have RX without a public TX. Accept only one actual modem
                    // sink and still require an exact route match before sending speech.
                    txPort = runCatching { CallMicGain.AndroidPorts(checkNotNull(audio))
                        .modemOutputs().distinctBy { it.id }.singleOrNull() }.getOrNull()
                }
                if (txPort != null && isolatedPort && portAuthorization) return true
            }
            if (sim == SimPath.SYSTEM && interceptable == true) {
                // This firmware routes the system injection track to the loudspeaker.
                if (firmware == SenderFirmware.HONOR_RMO_AUDIO && isolateAndroid13Tx &&
                    requireIsolation && portAuthorization && !allowRedirect && txPorts == 1) {
                    txPort = uniqueTelephonyPort(AudioManager.GET_DEVICES_OUTPUTS)
                }
                return true
            }
            if (sim != SimPath.SYSTEM && sim.canOpen(interceptable, atOpenRx, atOpenTx,
                    isolatedPort, portAuthorization)) {
                rxPort = if (sim.rx) uniqueTelephonyPort(AudioManager.GET_DEVICES_INPUTS) else null
                txPort = if (sim.tx) uniqueTelephonyPort(AudioManager.GET_DEVICES_OUTPUTS) else null
                if ((!sim.rx || rxPort != null) && (!sim.tx || txPort != null)) return true
            }
            stage = Stage.INTERCEPT_UNAVAILABLE
            telephonyAudioUnavailable = recorderRoute || directRoot ||
                AudioBridge.telephonyAudioUnavailable(interceptable, audio?.mode, atOpenTx)
            return false
        }

        fun begin() {
            if (record != null) traceTx("capture")
            record?.let(::startCapture)
            workers += thread(name = "xcall-uplink") { inject() }
        }

        private fun startCapture(input: AudioRecord) {
            workers += thread(name = "xcall-downlink") { capture(input) }
        }

        fun play(expected: Int, pcm: ByteArray, wifi: Boolean) {
            if (pcm.size != AudioBridge.FRAME_BYTES || (wifi && !fastCapture)) return
            val frame = AudioBridge.QueuedPcm(pcm, SystemClock.elapsedRealtime(), wifi)
            synchronized(this@CallAudioServer) {
                if (media !== this || !running || readiness == 0 || readiness != expected) return
                // Wi-Fi microphone callbacks can arrive in batches larger than the Bluetooth queue.
                val limit = AudioBridge.uplinkQueueFrames(wifi, extraUplinkFrames, burstFrames)
                while (uplink.size >= limit) if (uplink.poll() != null) uplinkOverflow.incrementAndGet()
                uplink.add(frame)
            }
        }

        fun queueDtmf(digit: Char) {
            synchronized(this@CallAudioServer) {
                if (!acoustic && !digital && media === this && running && receiverReady) dtmf.offer(digit)
            }
        }

        fun send(type: Int, payload: ByteArray) = AudioBridge.write(output, type, AudioBridge.tagged(attempt, payload))

        fun setReceiverReady(next: Int) {
            if (next == readiness || !running || failed) return
            if (receiverReady || next == 0) pauseRelay()
            if (next == 0) return
            val acknowledgedAt = SystemClock.elapsedRealtime()
            runCatching {
                stage = Stage.ACTIVATE
                val redirectDeadline = acknowledgedAt + REDIRECT_READY_TIMEOUT_MS
                if (samsungRedirect) {
                    if (!handset.isSilent(true)) throw HandsetIsolationException()
                    modemProbe = "redirect_request"
                }
                val mode = try {
                    handset.activate(allowRedirect, redirectDeadline)
                } catch (error: Exception) {
                    if (samsungRedirect) modemProbe = "redirect_refused"
                    throw error
                }
                if (samsungRedirect) {
                    // A change in call mode can replace the selected ports. Never rely on
                    // the earlier recorder check or send microphone data to the earpiece.
                    traceTx("redirect")
                    modemProbe = "redirect_rx"
                    val input = checkNotNull(record)
                    val deadline = SystemClock.elapsedRealtime() + 250
                    while (!matches(rxPort, singleRoute(input)) && waitForAudio(deadline)) Unit
                    check(audio?.mode == samsungMode && matches(rxPort, singleRoute(input)) && validRecorder(input))
                    if (!handset.isSilent(true)) throw HandsetIsolationException()
                    txPorts = telephonyPortCount(AudioManager.GET_DEVICES_OUTPUTS)
                    atOpenIntercept = canIntercept()
                }
                if (captureAfterVolume) {
                    handset.reduce(method)
                    if (record == null) {
                        stage = Stage.DOWNLINK_OPEN
                        openTelephonyDownlink()
                        startCapture(checkNotNull(record) { "Call capture unavailable at minimum volume" })
                    }
                }
                // Open the redirect track after switching modes so audio policy selects the new route.
                if (track == null) {
                    stage = Stage.UPLINK_OPEN
                    openUplink()
                    while (allowRedirect && !samsungRedirect && track == null && waitForAudio(redirectDeadline)) openUplink()
                }
                val sink = checkNotNull(track) { "Couldn't open telephony uplink in ${modeName(mode)} mode" }
                stage = Stage.ACTIVATE
                hanofer?.start()
                sink.play()
                val silence = ByteArray(AudioBridge.FRAME_BYTES * 2 * sink.sampleRate / AudioBridge.SAMPLE_RATE)
                val primed = sink.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                surveyOutputs(if (allowRedirect) "redirect" else "playing")
                if (primed < 0) writeError = primed
                check(primed >= 0) { "Uplink priming failed: $primed" }
                val deadline = SystemClock.elapsedRealtime() + 250
                while (streamFailure(activating = true) != null && waitForAudio(deadline)) Unit
                checkTelephonyOutput(sink)
                streamFailure(activating = true)?.let { error(it) }
                check(probeMode() == mode) { "Call audio mode changed during activation" }
                val muteMic = method != HandsetMethod.GAIN && !micTrial && (requireIsolation || (isolateHandset && (fastCapture ||
                    !firmware.keepsHandsetMicState(allowRedirect))))
                activeRoute = if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal"
                stage = Stage.ISOLATION
                muteRequested = muteMic || holdHandsetSilence
                if (method.reduced) {
                    if (!captureAfterVolume) handset.reduce(method)
                    else check(handset.reduced(method)) { "Minimum volume changed during activation" }
                } else if (micTrial) {
                    check(trialDeadline == null) { "Microphone trial already used" }
                    trialDeadline = SystemClock.elapsedRealtime() + CallAudioCalibration.ATTEMPT_MS
                    handset.isolate(muteMic = false)
                } else if (requireIsolation || holdHandsetSilence) handset.keepSilentUntilIdle()
                else if (isolateHandset) handset.silence(muteMic)
                else if (hanofer == null) handset.quietNormalCall()
                // Validate this endpoint after routing. A previous endpoint's success
                // cannot authorize exposing the call on a different microphone.
                if (muteMic && method == HandsetMethod.MUTE && !handset.microphoneMuted()) {
                    throw HandsetIsolationException(IllegalStateException("Route microphone still live"))
                }
                stage = Stage.ENDED
                send(AudioBridge.ROUTE_ACTIVE, AudioBridge.tagged(next, byteArrayOf(mode.toByte())))
                digitalSession = if (digital) DigitalCalibration(next) else null
                probeSession = if (acoustic) AcousticCalibration(next) else null
                readyAt = SystemClock.elapsedRealtime()
                voiceAtActivation = voicedMs.get()
                uplinkVerdict = null
                readiness = next
                observedPaths = null
                val playback = PlaybackProgress()
                val pressure = if (isolateAndroid13Tx) UplinkOverflowWatch(readyAt, uplinkOverflow.get()) else null
                watch = routeChecks.scheduleWithFixedDelay({
                    // Sample once after activation on an ordinary call, outside the audio and control locks.
                    val sample = if (!calibration && observedPaths == null && readiness == next) directPaths() else null
                    synchronized(this@CallAudioServer) {
                        if (readiness == next) {
                            if (sample != null) observedPaths = sample
                            if (trialDeadline?.let { SystemClock.elapsedRealtime() >= it } == true) {
                                mediaFailed(Stage.ENDED, "Microphone test ended.", IOException("Trial timeout"), routeFailed = false)
                                return@synchronized
                            }
                            if (method.reduced) {
                                if (!handset.reduced(method)) {
                                    mediaFailed(Stage.ISOLATION, AudioBridge.HANDSET_ISOLATION_FAILED,
                                        IllegalStateException("Handset attenuation lost"))
                                    return@synchronized
                                }
                            } else if ((requireIsolation || holdHandsetSilence) && !handset.isSilent(muteMic)) {
                                val isolation = runCatching {
                                    if (micTrial) handset.isolate(muteMic = false) else handset.keepSilentUntilIdle()
                                }
                                if (isolation.isFailure) {
                                    mediaFailed(Stage.ISOLATION, AudioBridge.HANDSET_ISOLATION_FAILED, checkNotNull(isolation.exceptionOrNull()))
                                    return@synchronized
                                }
                            }
                            val actualMode = probeMode()
                            val reason = when {
                                actualMode != mode -> "Mode changed from ${modeName(mode)} to ${modeName(actualMode)}"
                                muteMic && !handset.microphoneMuted() -> "Handset microphone is no longer muted"
                                else -> streamFailure()
                            }
                            if (reason != null) {
                                mediaFailed(Stage.ROUTE_LOST, "Android lost the call audio route.", IllegalStateException(reason))
                            } else if (pressure?.stalled(SystemClock.elapsedRealtime(), uplinkOverflow.get()) == true) {
                                mediaFailed(Stage.INJECT_STALLED, "Telephony output cannot keep up with incoming audio.",
                                    IOException("Persistent uplink overflow"), stall = "slow_output")
                            } else if (playback.stalled(runCatching { sink.playbackHeadPosition }.getOrNull(),
                                    SystemClock.elapsedRealtime())) {
                                mediaFailed(Stage.INJECT_STALLED, "Android stopped playing audio into the call.",
                                    IOException("Telephony playback position stalled"), stall = "playback_head")
                            } else if (SystemClock.elapsedRealtime() - maxOf(lastDownlinkAt, readyAt) >= STREAM_GAP_MS) {
                                mediaFailed(Stage.CAPTURE_STALLED, "Android stopped delivering call audio frames.",
                                    IOException("Downlink capture stalled"), stall = "capture_worker")
                            } else if (SystemClock.elapsedRealtime() - maxOf(lastWriteAt, readyAt) >= STREAM_GAP_MS) {
                                // A frozen HAL can block inside write() and never reach the worker's zero-write timeout.
                                mediaFailed(Stage.INJECT_STALLED, "Android stopped accepting call audio frames.",
                                    IOException("Uplink worker stalled"), stall = "write_worker")
                            } else if (calibration || (voicedMs.get() - voiceAtActivation >= 200 &&
                                    (!deferMonitor || SystemClock.elapsedRealtime() - readyAt >= 12_000L))) {
                                startCheck()
                            }
                        }
                    }
                }, 500, if (hanofer == null) 500 else 100, TimeUnit.MILLISECONDS)
                log("Call audio relay active in ${modeName(mode)} mode; Receiver ready ${acknowledgedAt - openedAt}ms after offer, SIM path=$sim")
                if (calibration) startCheck()
            }.onFailure {
                val message = if (it is HandsetIsolationException) AudioBridge.HANDSET_ISOLATION_FAILED
                else "Android couldn't relay call audio to the receiving phone."
                mediaFailed(if (it is HandsetIsolationException) Stage.ISOLATION else stage, message, it)
            }
        }

        fun relaying() = running && receiverReady && !failed

        private fun streamFailure(activating: Boolean = false): String? {
            val input = record ?: return "Telephony capture is missing"
            val sink = track ?: return "Telephony playback is missing"
            val outputs = if (Build.VERSION.SDK_INT >= 36) sink.routedDevices else null
            val actual = if (outputs != null) outputs.singleOrNull() else routedOutput(sink)
            val route = actual?.type
            outputType = route
            return when {
                !running || failed -> "Telephony streams are closed"
                input.recordingState != AudioRecord.RECORDSTATE_RECORDING -> "Telephony capture stopped"
                (recorderRoute || samsungRecorder) && !validRecorder(input) -> "Call recorder source unavailable"
                (activating || samsungRecorder) && pinnedRx && !matches(rxPort, singleRoute(input)) -> "Telephony input was not selected"
                hanofer?.valid(true) == false -> "Hanofer call mix lost exclusive playback"
                (samsungRecorder || honorPort) && !matches(txPort, actual) -> "Lost the verified modem output"
                hanofer == null && !sim.acceptsOutput(outputs?.size ?: if (actual == null) 0 else 1,
                    txPort?.id, actual?.id, route == AudioDeviceInfo.TYPE_TELEPHONY, isolateAndroid13Tx) -> "Telephony output was not selected"
                // Once active, the capture worker waits for persistent silencing before giving up.
                activating && Build.VERSION.SDK_INT >= 29 && input.activeRecordingConfiguration?.isClientSilenced == true -> "Android silenced telephony capture"
                sink.playState != AudioTrack.PLAYSTATE_PLAYING -> "Telephony playback stopped"
                else -> null
            }
        }

        fun close(restoreHandset: Boolean = false) {
            if (!running) return
            running = false
            val evidence = runCatching { collectEvidence() }.getOrNull()
            pauseRelay(restoreHandset)
            runCatching { record?.stop() }
            runCatching { track?.stop() }
            val input = record
            val sink = track
            val threads = (workers + listOfNotNull(monitor)).filter { it !== Thread.currentThread() }
            val release = {
                runCatching { input?.release() }
                runCatching { sink?.release() }
            }
            val deadline = SystemClock.elapsedRealtime() + CLOSE_JOIN_MS
            threads.forEach { it.join((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1)) }
            // Releasing a stream that a blocked worker still reads or writes can crash in native code.
            if (threads.none(Thread::isAlive)) release()
            else thread(name = "xcall-audio-release", isDaemon = true) {
                threads.forEach(Thread::join)
                release()
            }
            sendEvidence(evidence)
        }

        private fun pauseRelay(restoreHandset: Boolean = false) {
            if (receiverReady) {
                microphoneMuted = runCatching { audio?.isMicrophoneMute }.getOrNull()
                playback = runCatching { handset.playbackState() }.getOrNull()
            }
            readiness = 0
            probeSession = null
            digitalSession = null
            watch?.cancel(false)
            watch = null
            uplinkGeneration++
            uplink.clear()
            dtmf.clear()
            runCatching {
                track?.pause()
                track?.flush()
            }
            runCatching { hanofer?.stop() }.onFailure { log("Modem stop failed") }
            if (restoreHandset) runCatching { releaseHanofer() }.onFailure { log("Modem restore failed") }
            if (restoreHandset) handset.resumeHandset() else handset.pauseRelay()
        }

        private fun collectEvidence(): String? {
            if (reported) return null
            reported = true
            digitalSession?.let {
                log("Digital attempt=$attempt sim=$sim route=$activeRoute receiverFlow=${it.receiverFlow} ${it.stats()}")
            }
            probeSession?.takeUnless { it.verified }?.let {
                log("Acoustic attempt=$attempt receiver=${it.receiver.matched} cellular=${it.cellular.matched} incomplete")
            }
            if (receiverReady || stage == Stage.ISOLATION || playback == null) {
                microphoneMuted = runCatching { audio?.isMicrophoneMute }.getOrNull()
                playback = handset.playbackState()
            }
            val voicedTime = voicedMs.get()
            // Read before releasing the streams. Export only types and comparisons, never device IDs.
            val input = runCatching { record?.let(::singleRoute) }.getOrNull()
            val output = runCatching { track?.let {
                if (Build.VERSION.SDK_INT >= 36) it.routedDevices.singleOrNull() else routedOutput(it)
            } }.getOrNull()
            val silenced = if (Build.VERSION.SDK_INT >= 29) runCatching {
                record?.activeRecordingConfiguration?.isClientSilenced
            }.getOrNull() else null
            val test = digitalSession
            traceTx("end")
            val detail = AudioDiagnostics.encode(
                "tap_hz" to test?.tapRate?.takeIf { it > 0 }, "tap_state" to test?.tapState,
                "tap_score" to test?.tapScore, "reply_score" to test?.replyScore,
                "attempt" to attempt, "stage" to stage.name.lowercase(),
                "stall" to stall,
                "root_process" to (Process.myUid() == 0),
                "port_permission" to if (sim != SimPath.SYSTEM || samsungRedirect) runCatching { portAuthorization }.getOrNull() else null,
                (if (a22Shell) "a22_probe" else "a32_probe") to modemProbe,
                "rx_ports" to rxPorts, "tx_ports" to txPorts,
                "input_type" to input?.type, "capture_silenced" to silenced,
                "rx_matched" to rxPort?.let { expected -> input?.let { matches(expected, it) } },
                "tx_matched" to txPort?.let { expected -> output?.let { matches(expected, it) } },
                "end_mode" to runCatching { audio?.mode }.getOrNull(),
                "route" to if (allowRedirect) "redirect" else "normal", "active_route" to activeRoute,
                "duration_ms" to SystemClock.elapsedRealtime() - startedAt,
                "received_ms" to receivedMs.get(), "voiced_ms" to voicedTime, "missing_ms" to missingMs.get(),
                "downlink_ms" to downlinkMs.get(), "written_receiver_bytes" to writtenReceiverBytes.get(),
                "downlink_voiced_ms" to downlinkVoicedMs.get().takeIf { measureLevels },
                "rx_raw_peak_rms" to rxRawPeak.takeIf { measureLevels },
                "rx_sent_peak_rms" to rxSentPeak.takeIf { measureLevels },
                "tx_input_peak_rms" to txInputPeak.takeIf { measureLevels },
                "tx_output_peak_rms" to txOutputPeak.takeIf { measureLevels },
                "echo_suppressed_ms" to echoSuppressedMs.takeIf { measureLevels },
                "expired_frames" to expiredFrames.get(), "overflow_frames" to uplinkOverflow.get(),
                "underruns" to runCatching { track?.underrunCount }.getOrNull(),
                "first_rx_voice_ms" to firstRxVoiceMs, "first_tx_voice_ms" to firstTxVoiceMs,
                "first_pcm_ms" to firstPcmMs, "output_type" to outputType, "open_error" to openError,
                "read_error" to readError, "write_error" to writeError,
                "mute_requested" to muteRequested, "microphone_muted" to microphoneMuted,
                "handset_method" to method.name.lowercase(), "sim_path" to sim.name.lowercase(),
                "recorder_source" to if (recorderRoute || samsungRecorder) when (record?.audioSource) {
                    MediaRecorder.AudioSource.VOICE_CALL -> "mixed"
                    MediaRecorder.AudioSource.VOICE_DOWNLINK -> "downlink"
                    else -> "unavailable"
                } else null,
                "mic_trial" to micTrial, "direct" to observedPaths?.name?.lowercase(), "uplink_check" to uplinkVerdict,
                "telephony_rx" to atOpenRx, "telephony_tx" to atOpenTx, "interceptable" to atOpenIntercept,
                "playback" to playback, "rx_channels" to record?.channelCount, "rx_hz" to record?.sampleRate, "tx_hz" to track?.sampleRate
            )
            val trace = txTrace?.encode()?.let { " a32_tx=$it" }.orEmpty()
            val base = (detail + trace).takeIf { it.length <= AudioDiagnostics.MAX_DETAIL } ?: detail
            val extra = survey?.finish()?.takeIf { OutputSurvey.decode(it) != null } ?: return base
            return "$base output_survey=$extra".takeIf { it.length <= AudioDiagnostics.MAX_DETAIL } ?: base
        }

        private fun sendEvidence(detail: String?) {
            if (detail != null) runCatching { send(AudioBridge.AUDIO_EVIDENCE, detail.toByteArray(Charsets.UTF_8)) }
        }

        private fun mediaFailed(stage: Stage, message: String, error: Throwable, routeFailed: Boolean = true,
                                expectedReadiness: Int? = null, stall: String? = null) {
            if (!running) return
            val evidence = synchronized(this@CallAudioServer) {
                if (!running || failed || expectedReadiness != null && readiness != expectedReadiness) return
                failed = true
                this.stage = stage
                this.stall = stall
                val detail = runCatching { collectEvidence() }.getOrNull()
                pauseRelay()
                detail
            }
            log("$message: ${error.javaClass.simpleName}")
            sendEvidence(evidence)
            runCatching { send(if (routeFailed) AudioBridge.ROUTE_FAILED else AudioBridge.ERROR, message.toByteArray()) }
        }

        private fun capture(input: AudioRecord) {
            val wireBytes = if (fastCapture) LanPcm.FRAME_BYTES else AudioBridge.FRAME_BYTES
            val rate = input.sampleRate
            val monoBytes = wireBytes * rate / AudioBridge.SAMPLE_RATE
            val stereo = if (input.channelCount == 2) StereoDownlink(monoBytes) else null
            val buffer = ByteArray(monoBytes * input.channelCount)
            val converter = TelephonyPcm.converter(rate, upsample = true, wireBytes)
            var captureGeneration = 0
            var repinnedAt = 0
            val captureClock = PcmCaptureClock(rate)
            var checkCaptureAt = 0L
            val captureSilence = CaptureSilence()
            var echoLogged = false
            val frameMs = wireBytes * 500L / AudioBridge.SAMPLE_RATE
            val stats = AudioStats("Far-end audio", "captured", frameMs)
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                while (running) {
                    var filled = 0
                    while (running && filled < buffer.size) {
                        val count = input.read(buffer, filled, buffer.size - filled)
                        if (count < 0) {
                            readError = count
                            throw IOException("Audio read failed: $count")
                        }
                        filled += count
                    }
                    if (!running) break
                    val capturedAt = captureClock.read(input, monoBytes)
                    lastDownlinkAt = SystemClock.elapsedRealtime()
                    val activeReadiness = readiness
                    if (!running || activeReadiness == 0) {
                        captureSilence.reset()
                        stats.flush()
                        continue
                    }
                    if (samsungRecorder && (audio?.mode != samsungMode || !handset.isSilent(true))) {
                        mediaFailed(Stage.ISOLATION, AudioBridge.HANDSET_ISOLATION_FAILED,
                            IOException("Samsung call mode or isolation lost"), expectedReadiness = activeReadiness)
                        continue
                    }
                    if ((recorderRoute || samsungRecorder || sim == SimPath.CALL_RX) && !handset.microphoneMuted()) {
                        mediaFailed(Stage.ISOLATION, AudioBridge.HANDSET_ISOLATION_FAILED,
                            IOException("Microphone unmuted during mixed capture"), expectedReadiness = activeReadiness)
                        continue
                    }
                    if ((recorderRoute || samsungRecorder) && !validRecorder(input)) {
                        mediaFailed(Stage.ROUTE_LOST, "Call recorder route changed.",
                            IOException("Unexpected input"), expectedReadiness = activeReadiness)
                        continue
                    }
                    if (pinnedRx && !matches(rxPort, singleRoute(input))) {
                        // Never forward the frame that revealed the wrong or missing route.
                        val port = rxPort
                        if (port != null && repinnedAt != activeReadiness && input.setPreferredDevice(port)) {
                            repinnedAt = activeReadiness
                            val deadline = SystemClock.elapsedRealtime() + 250
                            while (running && readiness == activeReadiness && !matches(port, singleRoute(input)) &&
                                waitForAudio(deadline)) Unit
                            if (!running || readiness != activeReadiness || matches(port, singleRoute(input))) {
                                converter?.reset()
                                continue
                            }
                        }
                        mediaFailed(Stage.ROUTE_LOST, "Android lost the telephony input.",
                            IOException("Downlink route changed"), expectedReadiness = activeReadiness)
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now >= checkCaptureAt) {
                        checkCaptureAt = now + 250
                        if (Build.VERSION.SDK_INT >= 29 && captureSilence.failed(activeReadiness, input.activeRecordingConfiguration?.isClientSilenced == true, now)) {
                            mediaFailed(Stage.CAPTURE, "Android stopped capturing call audio.",
                                IllegalStateException("PSTN capture silenced"), expectedReadiness = activeReadiness)
                            continue
                        }
                    }
                    if (readiness == activeReadiness && captureClock.isStale(capturedAt, now)) {
                        if (captureClock.isStalled(now)) {
                            mediaFailed(Stage.CAPTURE_STALLED, "Android could not keep telephony capture current.",
                                IOException("Downlink capture delivered stale audio"),
                                expectedReadiness = activeReadiness, stall = "stale_capture")
                        }
                        continue
                    }
                    if (readiness == activeReadiness) {
                        if (captureGeneration != activeReadiness) {
                            converter?.reset()
                            captureGeneration = activeReadiness
                        }
                        val mono = stereo?.convert(buffer) ?: buffer
                        val captured = converter?.convert(mono) ?: mono
                        if (measureLevels) rxRawPeak = maxOf(rxRawPeak, UplinkCheck.rms(captured).toInt())
                        val frame = if (digital) {
                            val session = digitalSession?.takeIf { it.revision == activeReadiness } ?: continue
                            session.toReceiver(captured, now - readyAt)
                        } else if (acoustic) {
                            val session = probeSession?.takeIf { it.revision == activeReadiness } ?: continue
                            session.receiver.process(captured, now - readyAt)
                        } else captured
                        val matched = !digital && !acoustic && echoFilter?.suppress(uplinkGeneration, frame) == true
                        if (matched && !echoLogged) {
                            echoLogged = true
                            log("Normal call: suppressed injected audio in the downlink")
                        }
                        val voiced = stats.add(captured)
                        if (deferMonitor && voiced && firstRxVoiceMs == null) firstRxVoiceMs = now - readyAt
                        downlinkGain?.process(frame, matched)
                        returnEcho?.remember(activeReadiness, frame)
                        send(AudioBridge.PCM, AudioBridge.tagged(activeReadiness, frame))
                        if (measureLevels) {
                            rxSentPeak = maxOf(rxSentPeak, UplinkCheck.rms(frame).toInt())
                            if (matched) echoSuppressedMs += frameMs.toInt()
                        }
                        downlinkMs.addAndGet(frameMs.toInt())
                        if (voiced) downlinkVoicedMs.addAndGet(frameMs.toInt())
                    }
                }
            } catch (error: Exception) {
                mediaFailed(Stage.CAPTURE, "Android stopped capturing call audio.", error)
            } finally {
                stats.flush()
            }
        }

        private fun inject() {
            var generation = uplinkGeneration
            var returnMatches = 0
            var pace = UplinkPace()
            var writeProbe = SilentWriteProbe()
            val lowLatency = hanofer != null && !calibration && !fastCapture
            var voice = AudioBridge.UplinkPcm(extraUplinkFrames, lowLatency, burstFrames)
            var converter: TelephonyPcm? = null
            var tone: ByteArray? = null
            var toneOffset = 0
            var firstFrame = true
            val stats = AudioStats("Receiver audio", "received") {
                ", PCM expired=${voice.expiredFrames}, silence trimmed=${voice.trimmedFrames}, overflow in stream=${uplinkOverflow.get()}, " +
                    "track underruns=${runCatching { track?.underrunCount }.getOrNull()}" +
                    (if (lowLatency) ", mean queue=${voice.queueMs / maxOf(1, voice.playedFrames)}ms" else "") +
                    if (returnEcho != null) ", return echo frames=$returnMatches" else ""
            }
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                while (running) {
                    if (!receiverReady) {
                        stats.flush()
                        Thread.sleep(10)
                        continue
                    }
                    val sink = checkNotNull(track)
                    if (converter == null && sink.sampleRate != AudioBridge.SAMPLE_RATE) {
                        converter = TelephonyPcm.converter(sink.sampleRate, upsample = false, AudioBridge.FRAME_BYTES)
                    }
                    if (generation != uplinkGeneration) {
                        converter?.reset()
                        stats.flush()
                        generation = uplinkGeneration
                        pace = UplinkPace()
                        writeProbe = SilentWriteProbe()
                        voice = AudioBridge.UplinkPcm(extraUplinkFrames, lowLatency, burstFrames)
                        tone = null
                        firstFrame = true
                    }
                    if (tone == null) {
                        tone = dtmf.poll()?.let(AudioBridge::dtmfPcm)
                        toneOffset = 0
                    }
                    val signal = tone
                    // A mixer wakeup can precede the next BLE packet by a few ms. Use a little
                    // of the primed track's slack instead of immediately inserting 20 ms of silence.
                    if (lowLatency && !voice.awaitingSpeech && signal == null && uplink.isEmpty()) {
                        val until = SystemClock.elapsedRealtime() + 7
                        while (uplink.isEmpty() && SystemClock.elapsedRealtime() < until) Thread.sleep(1)
                        if (!running || !receiverReady || generation != uplinkGeneration) continue
                    }
                    val expiredBefore = voice.expiredFrames
                    val received = voice.poll(uplink, SystemClock.elapsedRealtime())
                    if (measureLevels && received != null)
                        txInputPeak = maxOf(txInputPeak, UplinkCheck.rms(received).toInt())
                    val expired = voice.expiredFrames - expiredBefore
                    if (expired > 0) expiredFrames.addAndGet(expired)
                    // Compare the receiver microphone with audio sent to its earpiece before boosting or mixing DTMF.
                    val reflected = received != null && returnEcho?.suppress(readiness, received) == true
                    if (reflected) returnMatches++
                    val voiced = stats.add(received)
                    if (deferMonitor && voiced && firstTxVoiceMs == null)
                        firstTxVoiceMs = SystemClock.elapsedRealtime() - readyAt
                    val frameMs = AudioBridge.FRAME_MS.toInt()
                    if (received == null) missingMs.addAndGet(frameMs)
                    else {
                        receivedMs.addAndGet(frameMs)
                        if (voiced) voicedMs.addAndGet(frameMs)
                    }
                    if (received != null && firstFrame) {
                        firstFrame = false
                        val delay = SystemClock.elapsedRealtime() - readyAt
                        if (firstPcmMs == null) firstPcmMs = delay
                        log("First Receiver PCM ready for injection ${delay}ms after relay activation")
                    }
                    val pcm = if (digital) {
                        val session = digitalSession ?: continue
                        if (session.revision != readiness || generation != uplinkGeneration) continue
                        session.toCellular(received, SystemClock.elapsedRealtime() - readyAt)
                    } else if (acoustic) {
                        val session = probeSession ?: continue
                        if (session.revision != readiness || generation != uplinkGeneration) continue
                        session.cellular.process(received, SystemClock.elapsedRealtime() - readyAt)
                    } else voice.frame(received, boost = !reflected && !handset.isRedirected())
                    if (signal != null) {
                        AudioBridge.mixDtmf(pcm, signal, toneOffset)
                        toneOffset += pcm.size
                        if (toneOffset >= signal.size) tone = null
                    }
                    if (signal == null) check?.injected(SystemClock.elapsedRealtime(), UplinkCheck.rms(pcm))
                    echoFilter?.remember(generation, pcm)
                    var outputPcm = converter?.convert(pcm) ?: pcm
                    if (measureLevels) txOutputPeak = maxOf(txOutputPeak, UplinkCheck.rms(outputPcm).toInt())
                    val activeReadiness = readiness
                    var probing = false
                    var offset = 0
                    var writeProgressAt = SystemClock.elapsedRealtime()
                    var blockedMs = 0L
                    while (running && receiverReady && generation == uplinkGeneration && offset < outputPcm.size) {
                        checkTelephonyOutput(sink)
                        val written = sink.write(outputPcm, offset, outputPcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        if (!receiverReady || generation != uplinkGeneration) break
                        if (written < 0) {
                            writeError = written
                            throw IOException("Call audio injection failed: $written")
                        }
                        if (written == 0) {
                            if (SystemClock.elapsedRealtime() - writeProgressAt >= PcmCaptureClock.MAX_DELAY_MS) {
                                // Never replay stale speech. Give a full HAL buffer one silent frame
                                // of grace before handing off to the existing bounded route recovery.
                                val canProbe = when {
                                    digital || acoustic || micTrial -> false
                                    calibration -> writeProbe.reserveStartup(firmware, sim, allowRedirect,
                                        firstFrame && received == null, offset, signal != null)
                                    else -> writeProbe.reserve(offset, calibration = false, tone = signal != null)
                                }
                                if (canProbe) {
                                    probing = true
                                    outputPcm = ByteArray(outputPcm.size)
                                    if (received != null) expiredFrames.incrementAndGet()
                                    writeProgressAt = SystemClock.elapsedRealtime()
                                    continue
                                }
                                mediaFailed(Stage.INJECT_STALLED, "Android could not keep telephony playback current.",
                                    IOException("Uplink playback stalled"), expectedReadiness = activeReadiness,
                                    stall = "write_zero")
                                break
                            }
                            Thread.sleep(3)
                            blockedMs += 3
                            continue
                        }
                        writeProgressAt = SystemClock.elapsedRealtime()
                        lastWriteAt = writeProgressAt
                        offset += written
                        if (!probing && !digital && !acoustic && received != null) writtenReceiverBytes.addAndGet(written.toLong())
                    }
                    // A positive end-to-end voice check outranks an indirect rate estimate.
                    if (monitorRate && uplinkVerdict != "reached" && voicedMs.get() - voiceAtActivation >= 200 &&
                        offset == outputPcm.size && generation == uplinkGeneration &&
                        pace.slow(lastWriteAt, offset / 2, sink.sampleRate, blockedMs)) {
                        mediaFailed(Stage.INJECT_STALLED, "Telephony playback persistently below real time.",
                            IOException("Slow telephony output"), expectedReadiness = activeReadiness, stall = "slow_output")
                        // A concurrent route change may have retired this readiness already.
                        if (failed || !running) return
                    }
                }
            } catch (error: Exception) {
                mediaFailed(Stage.INJECT, "Android stopped receiving call audio.", error)
            } finally {
                stats.flush()
            }
        }

        /** Shows, every 5 s, whether audio flows through this component in one direction and how loud it is. */
        private inner class AudioStats(private val label: String, private val verb: String,
                                       private val frameMs: Long = AudioBridge.FRAME_MS,
                                       private val details: () -> String = { "" }) {
            private var frames = 0
            private var voiced = 0
            private var gaps = 0
            private var peak = 0f
            private var sum = 0.0

            fun add(pcm: ByteArray?): Boolean {
                var speech = false
                if (pcm == null) gaps++ else {
                    val level = UplinkCheck.level(UplinkCheck.rms(pcm))
                    frames++
                    sum += level
                    peak = maxOf(peak, level)
                    speech = level >= 45f
                    if (speech) voiced++
                }
                if ((frames + gaps) * frameMs >= PROGRESS_MS) flush()
                return speech
            }

            fun flush() {
                if (frames + gaps == 0) return
                val average = if (frames == 0) 0 else (sum / frames).toInt()
                log("$label: ${frames * frameMs}ms $verb, ${gaps * frameMs}ms missing, ${voiced * frameMs}ms voiced, " +
                    "level=${average}dB peak=${peak.toInt()}dB, ${modeName()} mode, track=${track?.playState}${details()}")
                frames = 0
                voiced = 0
                gaps = 0
                peak = 0f
                sum = 0.0
            }
        }

        /**
         * Confirms in the live call that the receiver's voice reaches the modem. Only a match counts: some HALs tap the
         * uplink capture before injected audio is mixed in, so no match is no evidence of a fault.
         */
        private fun startCheck() {
            val revision = readiness
            if (revision == 0 || checkedRevision == revision || monitor != null || !relaying()) return
            val worker = thread(start = false, name = "xcall-uplink-check", isDaemon = true) {
                try {
                    when {
                        digital -> watchDigital(revision)
                        acoustic -> watchAcoustic(revision)
                        else -> watchUplink(revision)
                    }
                } catch (error: Exception) {
                    log("Uplink monitor unavailable: ${error.javaClass.simpleName}")
                } finally {
                    checkedRevision = revision
                    check = null
                    monitor = null
                }
            }
            monitor = worker
            worker.start()
        }

        private fun directPaths(): DirectCallPaths = runCatching {
            val patches = CallMicGain.AndroidPorts(checkNotNull(audio)).patches()
            DirectCallPaths.inspect(patches)
        }.getOrElse {
            log("Direct path check unavailable: ${it.javaClass.simpleName}")
            DirectCallPaths.UNKNOWN
        }

        private fun watchDigital(revision: Int) {
            val session = digitalSession?.takeIf { it.revision == revision } ?: return
            val mode = probeMode() ?: return
            val initial = directPaths()
            fun active() = relaying() && digitalSession === session && readiness == revision
            if (!active()) return
            fun elapsed() = SystemClock.elapsedRealtime() - readyAt
            fun waitUntil(limit: Long) {
                while (active() && elapsed() < limit && session.result(elapsed()) == null) Thread.sleep(20)
            }

            // Give the SIM route time to settle. If the first burst is silent or unreadable,
            // reopen once at another rate before the second burst. Never mix their histories.
            waitUntil(600)
            var previousRate = 0
            for (pass in 1..2) {
                if (!active() || elapsed() >= DigitalCalibration.TIMEOUT_MS || session.translated) break
                val rates = TelephonyPcm.rates.filter { it != previousRate }
                val probe = runCatching { openUplinkMonitor(rates) }.onFailure {
                    log("Digital open attempt=$attempt pass=$pass error=${it.javaClass.simpleName}")
                }.getOrNull()
                val limit = if (pass == 1) 3_900L else DigitalCalibration.LOCAL_AT_MS
                if (probe == null) {
                    session.tapState = "unavailable"
                    log("Digital attempt=$attempt pass=$pass monitor unavailable")
                    waitUntil(limit)
                    continue
                }
                var bytes = 0
                var empty = 0
                var error = 0
                var conflict = false
                try {
                    val rate = probe.sampleRate
                    previousRate = rate
                    session.openTap(rate)
                    val frame = ByteArray(rate / 50 * 2)
                    val converter = TelephonyPcm.converter(rate, true, AudioBridge.FRAME_BYTES)
                    var filled = 0
                    var nextConflict = 0L
                    while (active() && !session.translated && !session.tap) {
                        val now = elapsed()
                        if (now >= limit) break
                        if (now >= nextConflict) {
                            nextConflict = now + 150
                            val mainSilent = record?.activeRecordingConfiguration?.isClientSilenced == true
                            val probeSilent = probe.activeRecordingConfiguration?.isClientSilenced == true
                            if (mainSilent || probeSilent) {
                                session.tapState = if (mainSilent) "capture_silenced" else "tap_silenced"
                                conflict = true
                                break
                            }
                        }
                        val count = probe.read(frame, filled, frame.size - filled, AudioRecord.READ_NON_BLOCKING)
                        when {
                            count < 0 -> { error = count; session.tapState = "read_error"; break }
                            count == 0 -> { empty++; Thread.sleep(5) }
                            else -> {
                                bytes += count
                                filled += count
                                if (filled == frame.size) {
                                    session.observeTap(converter?.convert(frame) ?: frame, now)
                                    filled = 0
                                }
                            }
                        }
                    }
                    session.finishTap(bytes)
                } catch (e: RuntimeException) {
                    session.tapState = "read_error"
                    log("Digital read attempt=$attempt pass=$pass error=${e.javaClass.simpleName}")
                } finally {
                    runCatching { probe.stop() }
                    runCatching { probe.release() }
                    log("Digital attempt=$attempt pass=$pass ms=${elapsed()} bytes=$bytes empty=$empty " +
                        "error=$error ${session.tapStats()}")
                }
                if (conflict || session.tap || session.translated) break
                waitUntil(limit)
            }
            // Even a device without a tap can receive a translated reply.
            waitUntil(DigitalCalibration.TIMEOUT_MS)
            val result = session.result(elapsed()) ?: return
            val paths = initial.confirmedBy(directPaths())
            if (!active() || probeMode() != mode || !handset.isSilent(true)) return
            observedPaths = paths
            log("Digital result=$result attempt=$attempt direct=$paths")
            val payload = byteArrayOf(result.toByte(), mode.toByte(), paths.wire)
            send(AudioBridge.UPLINK_CHECK, AudioBridge.tagged(revision, payload))
        }

        private fun watchAcoustic(revision: Int) {
            val session = probeSession?.takeIf { it.revision == revision } ?: return
            val mode = probeMode() ?: return
            val initial = directPaths()
            val until = readyAt + AcousticCalibration.TIMEOUT_MS
            while (relaying() && probeSession === session && SystemClock.elapsedRealtime() < until) {
                if (session.verified) {
                    val final = directPaths()
                    if (!relaying() || probeSession !== session || probeMode() != mode || !handset.isSilent(true)) return
                    val paths = initial.confirmedBy(final)
                    observedPaths = paths
                    uplinkVerdict = "reached"
                    log("Acoustic attempt=$attempt receiver=true cellular=true before=$initial after=$final")
                    val payload = byteArrayOf(AudioBridge.CHECK_ACOUSTIC.toByte(), mode.toByte(), paths.wire)
                    send(AudioBridge.UPLINK_CHECK, AudioBridge.tagged(revision, payload))
                    return
                }
                Thread.sleep(50)
            }
        }

        private fun watchUplink(revision: Int) {
            fun currentRoute() = relaying() && readiness == revision
            fun finishCheck(mode: Int, result: Int, detail: String,
                            paths: DirectCallPaths = DirectCallPaths.UNKNOWN) {
                if (!currentRoute()) return
                uplinkVerdict = if (result == AudioBridge.CHECK_REACHED) "reached" else "unknown"
                if (result == AudioBridge.CHECK_REACHED) observedPaths = paths
                lastCheck = "$detail (${modeName(mode)} mode)" + (check?.let { "; ${it.summary()}" } ?: "")
                log("Uplink check: $lastCheck")
                val payload = byteArrayOf(result.toByte(), mode.toByte(), paths.wire)
                runCatching { send(AudioBridge.UPLINK_CHECK, AudioBridge.tagged(revision, payload)) }
            }

            // Let the handset redirect settle first, so the check measures the mode the call stays in.
            if (!settle(revision)) return stoppedEarly("before uplink capture opened")
            val mode = probeMode() ?: return stoppedEarly("call audio mode unavailable")
            log("Uplink check starting in ${modeName(mode)} mode")
            val initial = directPaths()
            if (!currentRoute()) return
            observedPaths = initial
            if (firmware.skipPassiveMonitor(calibration)) {
                finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "keeping call capture exclusive")
                return
            }
            val probe = openUplinkMonitor()
            if (probe == null) {
                finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "uplink capture unavailable")
                return
            }
            log("Uplink capture open: ${probe.sampleRate} Hz, route=${runCatching { probe.routedDevice?.type }.getOrNull()}")
            try {
                val frame = ByteArray(probe.sampleRate / 50 * 2)
                val current = UplinkCheck().also { check = it }
                val started = SystemClock.elapsedRealtime()
                val deadline = if (calibration) readyAt + CallAudioCalibration.UPLINK_CHECK_UNTIL_MS
                    else started + CHECK_TIMEOUT_MS
                var nextVerdict = minOf(started + 1_000, deadline)
                var nextConflictCheck = 0L
                var nextProgress = SystemClock.elapsedRealtime() + PROGRESS_MS
                var lastAudioAt = SystemClock.elapsedRealtime()
                while (currentRoute()) {
                    // Non-blocking, so a capture that never delivers can't hold this thread or the recording open.
                    val count = probe.read(frame, 0, frame.size, AudioRecord.READ_NON_BLOCKING)
                    if (count < 0) return finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "uplink capture read $count")
                    val now = SystemClock.elapsedRealtime()
                    if (count > 0) {
                        lastAudioAt = now
                        current.captured(now, UplinkCheck.rms(frame, count))
                    } else if (now - lastAudioAt > NO_CAPTURE_MS) {
                        return finishCheck(mode, AudioBridge.CHECK_UNKNOWN,
                            "uplink capture delivered no audio for ${NO_CAPTURE_MS / 1000} s")
                    } else Thread.sleep(10)
                    if (now >= nextConflictCheck) {
                        nextConflictCheck = now + 100
                        if (probeMode() != mode) {
                            return finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "call audio mode changed during check")
                        }
                        // Never let the check take call audio away from the receiver.
                        if (record?.activeRecordingConfiguration?.isClientSilenced == true ||
                            probe.activeRecordingConfiguration?.isClientSilenced == true) {
                            return finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "uplink capture conflicts with call capture")
                        }
                    }
                    if (now < nextVerdict) continue
                    nextVerdict = minOf(now + 1_000, deadline)
                    val verdict = current.evaluate(now)
                    if (verdict == UplinkCheck.Verdict.PENDING && now >= nextProgress) {
                        nextProgress = now + PROGRESS_MS
                        log("Uplink check pending: ${current.summary()}")
                    }
                    if (verdict == UplinkCheck.Verdict.REACHED) {
                        if (!currentRoute()) return stoppedEarly("receiver stopped relaying during check")
                        return if (probeMode() == mode) {
                            val final = directPaths()
                            log("Direct paths attempt=$attempt before=$initial after=$final")
                            finishCheck(mode, AudioBridge.CHECK_REACHED, "receiver voice reached the call",
                                initial.confirmedBy(final))
                        } else {
                            finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "call audio mode changed during check")
                        }
                    }
                    if (now >= deadline) return finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "couldn't confirm from uplink capture")
                }
                stoppedEarly(when {
                    !running -> "call audio closed"
                    failed -> "call audio failed"
                    else -> "receiver paused audio"
                })
            } catch (error: Exception) {
                finishCheck(mode, AudioBridge.CHECK_UNKNOWN, "uplink check failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            } finally {
                runCatching { probe.stop() }
                probe.release()
            }
        }

        private fun settle(revision: Int): Boolean {
            val until = if (calibration) readyAt + CallAudioCalibration.SPEAK_AT_MS
                else readyAt + CHECK_SETTLE_MS
            while (relaying() && readiness == revision && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            return relaying() && readiness == revision
        }

        private fun probeMode() = when (runCatching { audio?.mode }.getOrNull()) {
            AudioManager.MODE_CALL_REDIRECT -> AudioBridge.MODE_REDIRECT
            AudioManager.MODE_IN_CALL -> AudioBridge.MODE_IN_CALL
            else -> null
        }

        private fun modeName(mode: Int? = probeMode()) = when (mode) {
            AudioBridge.MODE_REDIRECT -> "redirect"
            AudioBridge.MODE_IN_CALL -> "in-call"
            else -> "unknown"
        }

        /** Leaves the check undecided, so it resumes if the receiver comes back during this call. */
        private fun stoppedEarly(reason: String) {
            lastCheck = "stopped early, $reason (${modeName()} mode); ${check?.summary() ?: "no audio measured"}"
            log("Uplink check $lastCheck")
        }

        private fun openUplinkMonitor(rates: List<Int> = TelephonyPcm.rates): AudioRecord? {
            if (Build.VERSION.SDK_INT < 33) return null
            for (rate in rates) {
                val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minimum <= 0) {
                    log("Uplink capture $rate Hz: no buffer size ($minimum)")
                    continue
                }
                val format = AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                val probe = runCatching {
                    AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_UPLINK).setAudioFormat(format)
                        .setBufferSizeInBytes(maxOf(minimum, rate / 50 * 2 * 4)).setContext(AudioProcessContext.context)
                        .build()
                }.onFailure {
                    log("Uplink capture $rate Hz refused: ${it.javaClass.simpleName}")
                }.getOrNull() ?: continue
                val state = probe.state
                if (started(probe)) return probe
                log("Uplink capture $rate Hz didn't start (state=$state)")
            }
            return null
        }

        private fun routedOutput(sink: AudioTrack) = sink.routedDevice ?:
            if (samsungRecorder) Samsung13Recorder.nativeMatch(sink, txPort) else null

        private fun checkTelephonyOutput(sink: AudioTrack) {
            hanofer?.let {
                check(it.valid(false)) { "Hanofer call mix unavailable" }
                return
            }
            // Some HALs only report the route after playback starts.
            val outputs = if (Build.VERSION.SDK_INT >= 36) sink.routedDevices else null
            val actual = if (outputs != null) outputs.singleOrNull() else routedOutput(sink)
            val route = actual?.type
            outputType = route
            if (honorPort) check(matches(txPort, actual)) { "Honor modem output changed" }
            if (samsungRecorder) {
                check(matches(txPort, actual) && audio?.mode == samsungMode &&
                    handset.isSilent(true)) { "Samsung modem route or handset isolation lost" }
            }
            check(sim.acceptsOutput(outputs?.size ?: if (actual == null) 0 else 1,
                txPort?.id, actual?.id, route == AudioDeviceInfo.TYPE_TELEPHONY, isolateAndroid13Tx)) {
                "Uplink left the modem route (device type=$route, mode=${modeName()})"
            }
        }

        // A mirrored output can include both the modem and a local playback device.
        private fun singleRoute(stream: AudioRouting): AudioDeviceInfo? =
            if (Build.VERSION.SDK_INT >= 36) stream.routedDevices.singleOrNull() else stream.routedDevice

        private fun matches(expected: AudioDeviceInfo?, actual: AudioDeviceInfo?) =
            sim.matchesPort(expected?.id, actual?.id, actual?.type == AudioDeviceInfo.TYPE_TELEPHONY)

        private fun uniqueTelephonyPort(flag: Int) =
            audio?.getDevices(flag)?.singleOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }

        private fun downlinkFormat(rate: Int, mask: Int = AudioFormat.CHANNEL_IN_MONO) =
            AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()

        private fun validRecorder(input: AudioRecord): Boolean {
            val source = input.audioSource
            return (source == MediaRecorder.AudioSource.VOICE_DOWNLINK || source == MediaRecorder.AudioSource.VOICE_CALL) &&
                singleRoute(input)?.type == AudioDeviceInfo.TYPE_TELEPHONY
        }

        private fun callRecorder(rate: Int, mask: Int, source: Int): AudioRecord? {
            val minimum = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) return null
            val builder = AudioRecord.Builder().setAudioSource(source).setAudioFormat(downlinkFormat(rate, mask))
                .setBufferSizeInBytes(maxOf(minimum, rate / 50 * 2 * 4 * Integer.bitCount(mask)))
            if (Build.VERSION.SDK_INT >= 31) builder.setContext(AudioProcessContext.context)
            val input = builder.build()
            if (firmware.pinLegacyInput(Build.VERSION.SDK_INT)) {
                // A preference is only a hint. validRecorder still checks the actual source and route.
                runCatching { uniqueTelephonyPort(AudioManager.GET_DEVICES_INPUTS)?.let { input.setPreferredDevice(it) } }
            }
            return input
        }

        private fun openTelephonyDownlink() {
            if (recorderRoute) {
                for (source in listOf(MediaRecorder.AudioSource.VOICE_DOWNLINK, MediaRecorder.AudioSource.VOICE_CALL)) {
                    tryRates(null) { openTelephonyDownlink(it, AudioFormat.CHANNEL_IN_MONO, source) }
                    if (record != null) return
                    if (firmware.pinLegacyInput(Build.VERSION.SDK_INT) && retryFormat()) {
                        tryRates(null) { openTelephonyDownlink(it, AudioFormat.CHANNEL_IN_STEREO, source) }
                        if (record != null) return
                    }
                }
                return
            }
            tryRates(rxPort) { openTelephonyDownlink(it, AudioFormat.CHANNEL_IN_MONO) }
            // Keep the system extraction path mono. Only retry a format failure on the pinned RX source.
            if (pinnedRx && sim != SimPath.CALL_RX && record == null && retryFormat()) {
                tryRates(rxPort) { openTelephonyDownlink(it, AudioFormat.CHANNEL_IN_STEREO) }
            }
        }

        private fun retryFormat() = when (openError) {
            "invalid_format", "unsupported", "not_initialized", "not_recording" -> true
            else -> false
        }

        private fun tryRates(port: AudioDeviceInfo?, systemRates: List<Int> = TelephonyPcm.rates, open: (Int) -> Unit) {
            val rates = if (hanofer != null) listOf(16000) else if (port == null) systemRates else
                TelephonyPcm.portRates(runCatching { port.sampleRates }.getOrNull())
            for (rate in rates) {
                open(rate)
                if (!retryFormat()) return
            }
        }

        private fun openTelephonyDownlink(rate: Int, mask: Int, source: Int? = null) {
            val intercepted = runCatching {
                if (hanofer != null) checkNotNull(hanofer).input()
                else if (source != null) callRecorder(rate, mask, source)
                else if (pinnedRx) portRecord(rate, mask)
                else hidden("getCallDownlinkExtractionAudioRecord", downlinkFormat(rate)) as? AudioRecord
            }.getOrElse { error ->
                openError = openErrorCode(error)
                return
            }
            val initialized = intercepted?.state == AudioRecord.STATE_INITIALIZED
            val channels = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            if (initialized && (intercepted.channelCount != channels || intercepted.sampleRate != rate)) {
                intercepted.release()
                openError = "invalid_format"
                return
            }
            if (intercepted != null && started(intercepted)) {
                if (source != null || samsungRecorder) {
                    val deadline = SystemClock.elapsedRealtime() + 180
                    val valid = runCatching {
                        while (!validRecorder(intercepted) && waitForAudio(deadline)) Unit
                        validRecorder(intercepted) && (!samsungRecorder || matches(rxPort, singleRoute(intercepted))) &&
                            intercepted.activeRecordingConfiguration?.isClientSilenced != true
                    }.getOrDefault(false)
                    if (!valid) {
                        intercepted.release()
                        openError = "not_recording"
                        return
                    }
                }
                record = intercepted
                openError = null
            } else {
                openError = if (initialized) "not_recording" else "not_initialized"
            }
        }

        private fun portRecord(rate: Int, mask: Int): AudioRecord? {
            val port = rxPort ?: return null
            if (Build.VERSION.SDK_INT < 31 || (Build.VERSION.SDK_INT < 34 && !directRoot && !samsungRecorder)) return null
            val minimum = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) return null
            val channels = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val input = AudioRecord.Builder().setContext(AudioProcessContext.context)
                .setAudioSource(if (sim == SimPath.CALL_RX) MediaRecorder.AudioSource.VOICE_CALL
                    else MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(downlinkFormat(rate, mask)).setBufferSizeInBytes(maxOf(minimum, rate / 50 * 2 * 4 * channels)).build()
            // Some Samsung policies reject the preference but select the modem on start.
            // The Samsung recorder checks the actual input before keeping the recorder and on every read.
            return prefer(input, { input.setPreferredDevice(port) || samsungRecorder }, input::release)
        }

        private fun portTrack(format: AudioFormat): AudioTrack? {
            val port = txPort ?: return null
            val rate = format.sampleRate
            val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) return null
            val sink = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minimum, rate / 50 * 2 * 4)).build()
            // Some policies select telephony automatically but reject a preferred-device request.
            // Prime with silence only. Activation and every write still require the exact modem port.
            return try {
                val accepted = sink.setPreferredDevice(port)
                txPreference = accepted
                if (!accepted) log("TX preference declined, verifying policy-selected port")
                sink
            } catch (error: Exception) {
                sink.release()
                throw error
            }
        }

        private inline fun <T> prefer(stream: T, select: () -> Boolean, release: () -> Unit): T? {
            var accepted = false
            try {
                accepted = select()
                return if (accepted) stream else null
            } finally {
                if (!accepted) release()
            }
        }

        private fun openUplink() {
            if (samsungRecorder && Build.VERSION.SDK_INT >= 33) {
                openSamsungUplink()
                return
            }
            // A saved rate must be the one that was heard, even when the HAL
            // advertises a different preference. A failed trial advances explicitly.
            val rate = sim.fixedTxHz
            if (rate != null) openUplink(rate)
            else tryRates(txPort, firmware.systemUplinkRates(sim), ::openUplink)
        }

        // Starting VOICE_DOWNLINK can change the devices visible to the policy manager.
        // Test a late TX, then the PSTN policy track. Never fall back to media or the earpiece.
        @RequiresApi(31)
        private fun openSamsungUplink() {
            val input = checkNotNull(record)
            traceTx("capture")
            for (policy in listOf(false, true)) {
                for (rate in listOf(16_000, 8_000, 48_000)) {
                    if (audio?.mode != samsungMode || !matches(rxPort, singleRoute(input))) return
                    if (!handset.isSilent(true)) throw HandsetIsolationException()
                    val manager = checkNotNull(audio)
                    val listed = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .filter { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                    val raw = runCatching { CallMicGain.AndroidPorts(manager).modemOutputs() }.getOrNull()
                    val ports = (listed + raw.orEmpty()).distinctBy { it.id }
                    txPreference = null
                    var observedType: Int? = null
                    var latePublic: Int? = null
                    var lateRaw: Int? = null
                    fun note(result: String) {
                        txTrace?.trial(policy, rate, listed.size, raw?.size, txPreference, observedType, result,
                            latePublic, lateRaw)
                    }
                    if (ports.size > 1) {
                        note("ambiguous")
                        modemProbe = "ambiguous"
                        return
                    }
                    txPort = ports.singleOrNull()
                    if (!policy && txPort == null) {
                        note("absent")
                        break
                    }
                    val format = AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                    modemProbe = if (policy) "policy" else if (listed.isEmpty()) "raw_tx" else "late_tx"
                    note("open")
                    val sink = runCatching {
                        if (policy) Samsung13Recorder.policyTrack(format) else portTrack(format)
                    }.onFailure { openError = openErrorCode(it) }.getOrNull() ?: continue
                    try {
                        note("init")
                        if (sink.state != AudioTrack.STATE_INITIALIZED || sink.sampleRate != rate) {
                            openError = "not_initialized"
                            continue
                        }
                        if (policy) txPort?.let { txPreference = sink.setPreferredDevice(it) }
                        note("write")
                        sink.setStartThresholdInFrames(rate / 25)
                        sink.play()
                        val silence = ByteArray(rate / 25 * 2)
                        if (sink.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING) <= 0) {
                            openError = "invalid_state"
                            continue
                        }
                        note("route")
                        surveyOutputs(if (samsungRedirect) "redirect" else "playing")
                        val deadline = SystemClock.elapsedRealtime() + 220
                        var actual = routedOutput(sink)
                        while (actual?.type != AudioDeviceInfo.TYPE_TELEPHONY && waitForAudio(deadline))
                            actual = routedOutput(sink)
                        traceTx("playing")
                        observedType = actual?.type
                        // The policy track itself may publish TX after the initial port enumeration.
                        // Only accept a single modem sink and verify its actual route before speech.
                        if (txPort == null) {
                            val published = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                                .filter { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                            val fresh = runCatching { CallMicGain.AndroidPorts(manager).modemOutputs() }.getOrNull()
                            latePublic = published.size
                            lateRaw = fresh?.size
                            val sinks = (published + fresh.orEmpty()).distinctBy { it.id }
                            if (sinks.size > 1) {
                                note("ambiguous")
                                modemProbe = "ambiguous"
                                return
                            }
                            txPort = sinks.singleOrNull()
                            // The A22 initially reported its earpiece, even with a valid RX.
                            // A newly published TX still needs an explicit routing request.
                            if (txPort != null && !matches(txPort, actual)) {
                                txPreference = sink.setPreferredDevice(checkNotNull(txPort))
                                val until = SystemClock.elapsedRealtime() + 180
                                while (!matches(txPort, routedOutput(sink)) && waitForAudio(until)) Unit
                            }
                            actual = routedOutput(sink)
                        }
                        outputType = actual?.type
                        observedType = outputType
                        if (actual == null || !actual.isSink || actual.id <= 0 || actual.type != AudioDeviceInfo.TYPE_TELEPHONY ||
                            (txPort != null && !matches(txPort, actual))) {
                            note("wrong")
                            modemProbe = if (actual == null) "unreported" else "wrong_output"
                            openError = "unsupported"
                            continue
                        }
                        note("matched")
                        if (samsungRedirect) modemProbe = "redirect_tx"
                        sink.pause()
                        sink.flush()
                        txPort = actual
                        track = sink
                        openError = null
                        return
                    } catch (error: Exception) {
                        openError = openErrorCode(error)
                    } finally {
                        if (track !== sink) sink.release()
                    }
                }
            }
        }

        private val honorPort get() = firmware == SenderFirmware.HONOR_RMO_AUDIO &&
            sim == SimPath.SYSTEM && txPort != null && isolateAndroid13Tx

        private fun openUplink(rate: Int) {
            val format = AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val candidate = runCatching {
                if (hanofer != null) checkNotNull(hanofer).output()
                else if (sim.tx || honorPort) portTrack(format)
                else hidden("getCallUplinkInjectionAudioTrack", format) as? AudioTrack
            }.getOrElse { error ->
                openError = openErrorCode(error)
                return
            }
            if (candidate?.state == AudioTrack.STATE_INITIALIZED && sim.fixedTxHz != null && candidate.sampleRate != rate) {
                candidate.release()
                openError = "invalid_format"
                return
            }
            if (candidate?.state == AudioTrack.STATE_INITIALIZED) {
                runCatching {
                    if (!sim.tx) uniqueTelephonyPort(AudioManager.GET_DEVICES_OUTPUTS)?.let {
                        candidate.setPreferredDevice(it)
                    }
                }
                runCatching {
                    val samples = AudioBridge.FRAME_SAMPLES * rate / AudioBridge.SAMPLE_RATE
                    candidate.setBufferSizeInFrames(samples * 3)
                    if (hanofer != null) log("Hanofer playback buffer=${candidate.bufferSizeInFrames} frames at $rate Hz, fast=$fastCapture")
                    if (Build.VERSION.SDK_INT >= 31) candidate.setStartThresholdInFrames(samples * 2)
                }
                track = candidate
                openError = null
                return
            }
            candidate?.release()
            openError = "not_initialized"
        }

        private fun openErrorCode(error: Throwable): String =
            when ((error as? InvocationTargetException)?.targetException ?: error) {
                is SecurityException -> "permission_denied"
                is UnsupportedOperationException -> "unsupported"
                is IllegalArgumentException -> "invalid_format"
                is IllegalStateException -> "invalid_state"
                is ReflectiveOperationException -> "api_missing"
                else -> "unknown"
            }

        private fun started(candidate: AudioRecord): Boolean {
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                runCatching { candidate.startRecording() }
                if (candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING) return true
            }
            candidate.release()
            return false
        }
    }

    private val routeChecks = Executors.newSingleThreadScheduledExecutor()

    private fun waitForAudio(deadline: Long): Boolean {
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) return false
        Thread.sleep(minOf(remaining, AUDIO_READY_POLL_MS))
        return true
    }

    @SuppressLint("InlinedApi")
    private class HandsetIsolationException(cause: Throwable? = null) : IllegalStateException(cause)

    private inner class HandsetAudio {
        // Changes are serialized by the server lock. The injection worker only reads the effective mode flag.
        @Volatile private var redirected = false
        private var ownsMode = false
        private var savedVolume: Int? = null
        private var loweredTo: Int? = null
        private var beforeMute: Int? = null
        private var gain: CallMicGain? = null
        private var mutedByRelay = false
        private var micMutedByRelay = false
        private var idleCheck: ScheduledFuture<*>? = null
        private var restoreRetry: ScheduledFuture<*>? = null
        private var restoreAttempts = 0
        private var retryIsolationAt = 0L
        val holdingSilence get() = idleCheck != null

        @Suppress("DEPRECATION") // The helper observes carrier call state independently of Wi-Fi routing.
        fun keepSilentUntilIdle(allowMinimum: Boolean = false) = runCatching {
            val telephony = checkNotNull(AudioProcessContext.context.getSystemService(TelephonyManager::class.java))
            check(telephony.callState != TelephonyManager.CALL_STATE_IDLE) { "The cellular call already ended" }
            if (idleCheck == null) {
                idleCheck = routeChecks.scheduleWithFixedDelay({
                    synchronized(this@CallAudioServer) {
                        if (!holdingSilence) return@synchronized
                        if (runCatching { telephony.callState == TelephonyManager.CALL_STATE_IDLE }
                                .getOrElse { audio?.mode == AudioManager.MODE_NORMAL && media == null }) {
                            resumeHandset()
                        } else if (holdingSilence && media?.relaying() != true) {
                            // Telecom can reset either control several times while reconnecting.
                            // Keep checking until explicit handset takeover or call end, even after failed writes.
                            val now = SystemClock.elapsedRealtime()
                            if (isSilent(muteMic = true)) retryIsolationAt = 0L
                            else if (now >= retryIsolationAt) {
                                runCatching { isolate() }.onFailure {
                                    retryIsolationAt = SystemClock.elapsedRealtime() + 1_200L
                                    log("Handset isolation retry pending: ${it.javaClass.simpleName}")
                                }
                            }
                        }
                    }
                }, 400, 400, TimeUnit.MILLISECONDS)
            }
            retryIsolationAt = 0L
            if (allowMinimum) silence(muteMic = true) else isolate()
        }.getOrElse { throw HandsetIsolationException(it) }

        fun reduce(method: HandsetMethod) = runCatching {
            val manager = checkNotNull(audio)
            check(holdingSilence && method.reduced && !manager.isVolumeFixed)
            check(gain?.restore() != false)
            // While opening and between tests we keep the microphone muted. Only release a mute we own.
            if (!microphoneMuted()) silence(muteMic = true)
            check(microphoneMuted())
            if (method == HandsetMethod.GAIN) {
                check(micMutedByRelay)
                val control = CallMicGain(CallMicGain.AndroidPorts(manager))
                gain = control
                control.attenuate()
            }
            val level = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                maxOf(1, manager.getStreamMinVolume(CALL_STREAM))
            } else error("Call volume range unavailable")
            check(level < manager.getStreamMaxVolume(CALL_STREAM))
            val muted = playbackMuted()
            check(!muted || mutedByRelay)
            val previous = if (muted) checkNotNull(beforeMute) else manager.getStreamVolume(CALL_STREAM)
            check(previous > 0 || savedVolume != null)
            if (savedVolume == null) savedVolume = previous
            loweredTo = level
            manager.setStreamVolume(CALL_STREAM, level, 0)
            if (!awaitControl { !playbackMuted() }) {
                // Some phones keep the stream muted when changing its index.
                val last = AudioManager::class.java.getMethod("getLastAudibleStreamVolume", Integer.TYPE)
                    .invoke(manager, CALL_STREAM)
                check(mutedByRelay && last == level)
                manager.adjustStreamVolume(CALL_STREAM, AudioManager.ADJUST_UNMUTE, 0)
            }
            check(awaitControl { !playbackMuted() && manager.getStreamVolume(CALL_STREAM) == level })
            mutedByRelay = false
            if (method == HandsetMethod.GAIN) {
                check(gain?.verified() == true)
                restoreMicrophone(manager)
            }
            check(reduced(method))
        }.getOrElse { throw HandsetIsolationException(it) }

        fun reduced(method: HandsetMethod) = runCatching {
            val manager = checkNotNull(audio)
            !manager.isStreamMute(CALL_STREAM) && manager.getStreamVolume(CALL_STREAM) == loweredTo &&
                if (method == HandsetMethod.GAIN) !manager.isMicrophoneMute && gain?.verified() == true
                else manager.isMicrophoneMute
        }.getOrDefault(false)

        fun isSilent(muteMic: Boolean) = (!muteMic || microphoneMuted()) && playbackMuted()

        fun isolate(muteMic: Boolean = true) = runCatching {
            silence(muteMic)
            check(awaitControl { playbackMuted() }) { "Couldn't verify handset call playback was muted" }
        }.getOrElse { throw HandsetIsolationException(it) }

        fun resumeHandset() {
            idleCheck?.cancel(false)
            idleCheck = null
            restoreRetry?.cancel(false)
            restoreRetry = null
            restore()
            // Telecom can reject a restore while relinquishing its audio route.
            if ((micMutedByRelay || mutedByRelay || savedVolume != null || ownsMode || gain?.pending == true) && restoreAttempts < 4) {
                restoreAttempts++
                restoreRetry = routeChecks.schedule({
                    synchronized(this@CallAudioServer) {
                        if (restoreRetry != null && !holdingSilence) resumeHandset()
                    }
                }, 350, TimeUnit.MILLISECONDS)
            }
        }

        private fun cancelRestore() {
            restoreRetry?.cancel(false)
            restoreRetry = null
            restoreAttempts = 0
        }

        fun quietNormalCall() {
            // Android 13 has no verified redirect. Limit playback to the voice stream.
            cancelRestore()
            mutePlayback()
        }

        fun pauseRelay() {
            if (idleCheck == null) {
                resumeHandset()
            } else {
                runCatching { silence(muteMic = true) }
                    .onFailure { log("Could not keep handset silent: ${it.javaClass.simpleName}") }
                if (microphoneMuted()) gain?.restore()
                audio?.let(::releaseRedirect)
            }
        }

        fun activate(redirect: Boolean, deadline: Long): Int {
            cancelRestore()
            val manager = checkNotNull(audio)
            if (redirect) {
                ownsMode = true
                manager.mode = AudioManager.MODE_CALL_REDIRECT
                while (manager.mode != AudioManager.MODE_CALL_REDIRECT && waitForAudio(deadline)) Unit
                check(manager.mode == AudioManager.MODE_CALL_REDIRECT) { "Android refused call redirect" }
                redirected = true
                return AudioBridge.MODE_REDIRECT
            }
            check(manager.mode == AudioManager.MODE_IN_CALL) { "Telecom is not in normal call mode" }
            return AudioBridge.MODE_IN_CALL
        }

        fun silence(muteMic: Boolean) {
            cancelRestore()
            val manager = checkNotNull(audio)
            if (muteMic && !manager.isMicrophoneMute) {
                manager.isMicrophoneMute = true
                micMutedByRelay = true
            }
            mutePlayback()
            if (muteMic) {
                check(awaitControl { microphoneMuted() }) { "Handset microphone mute did not take effect" }
            } else {
                // A consented trial must never release the mic until playback is isolated.
                check(awaitControl { playbackMuted() })
                restoreMicrophone(manager)
            }
            log(if (muteMic) "Handset microphone muted during call relay"
                else "In-call audio: left handset microphone state unchanged")
        }

        fun isRedirected() = redirected
        fun microphoneMuted() = runCatching { audio?.isMicrophoneMute == true }.getOrDefault(false)
        fun playbackState() = runCatching {
            audio?.let {
                AudioBridge.playbackState(it.isStreamMute(CALL_STREAM), it.getStreamVolume(CALL_STREAM),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.getStreamMinVolume(CALL_STREAM) else 0)
            }
        }.getOrNull()

        private fun playbackMuted() = runCatching { audio?.isStreamMute(CALL_STREAM) == true }.getOrDefault(false)

        private fun awaitControl(applied: () -> Boolean): Boolean {
            val deadline = SystemClock.elapsedRealtime() + 200
            while (!applied()) if (!waitForAudio(deadline)) return false
            return true
        }

        fun restore() {
            val manager = audio ?: return
            gain?.restore()
            restoreMicrophone(manager)
            releaseRedirect(manager)
            if (mutedByRelay) {
                runCatching {
                    if (manager.isStreamMute(CALL_STREAM)) {
                        manager.adjustStreamVolume(CALL_STREAM, AudioManager.ADJUST_UNMUTE, 0)
                    }
                    check(awaitControl { !manager.isStreamMute(CALL_STREAM) }) { "Call stream still muted" }
                    mutedByRelay = false
                    log("Handset call playback unmuted")
                }.onFailure { log("Couldn't unmute handset call playback: ${it.javaClass.simpleName}") }
            }
            val saved = savedVolume ?: return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
            runCatching {
                // Leave the volume alone if the user changed it during the call.
                AudioBridge.restoreCallVolume(saved, manager.getStreamVolume(CALL_STREAM),
                    loweredTo ?: manager.getStreamMinVolume(CALL_STREAM))?.let {
                    manager.setStreamVolume(CALL_STREAM, it, 0)
                    check(manager.getStreamVolume(CALL_STREAM) == it)
                    log("Handset call volume restored to $saved")
                }
                savedVolume = null
                loweredTo = null
            }.onFailure { log("Couldn't restore handset call volume: ${it.javaClass.simpleName}") }
        }

        private fun releaseRedirect(manager: AudioManager) {
            redirected = false
            if (!ownsMode) return
            runCatching { manager.mode = AudioManager.MODE_NORMAL }
                .onSuccess { ownsMode = false }
                .onFailure { log("Couldn't return audio mode to Telecom: ${it.javaClass.simpleName}") }
        }

        private fun mutePlayback() {
            val manager = audio ?: return
            runCatching {
                if (manager.isStreamMute(CALL_STREAM)) return
                beforeMute = manager.getStreamVolume(CALL_STREAM)
                manager.adjustStreamVolume(CALL_STREAM, AudioManager.ADJUST_MUTE, 0)
                // A policy service can acknowledge this asynchronously.
                mutedByRelay = true
                if (awaitControl { playbackMuted() }) {
                    log("Handset call playback muted")
                    return
                }
            }.onFailure { log("Couldn't mute handset call playback: ${it.javaClass.simpleName}") }
            lowerVolume()
        }

        private fun restoreMicrophone(manager: AudioManager) {
            if (!micMutedByRelay) return
            runCatching {
                manager.isMicrophoneMute = false
                check(awaitControl { !manager.isMicrophoneMute }) { "Microphone is still muted" }
                micMutedByRelay = false
                log("Handset microphone restored")
            }.onFailure { log("Couldn't restore handset microphone: ${it.javaClass.simpleName}") }
        }

        private fun lowerVolume() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
            val manager = audio ?: return
            runCatching {
                val current = manager.getStreamVolume(CALL_STREAM)
                val lowest = manager.getStreamMinVolume(CALL_STREAM)
                if (current > lowest) {
                    loweredTo = lowest
                    manager.setStreamVolume(CALL_STREAM, lowest, 0)
                    if (savedVolume == null) savedVolume = current
                    if (playbackMuted()) mutedByRelay = true
                }
                log("Handset call volume lowered ($current -> $lowest)")
            }.onFailure { log("Couldn't lower handset call volume: ${it.javaClass.simpleName}") }
        }

    }

    // Android 13 system APIs route call audio through the HAL's telephony RX and TX devices when the phone has them.
    private fun canIntercept(): Boolean? {
        if (HanoferAudio.matchesDevice()) return hanofer != null
        // Root is not proof of two-way audio. Offer it to a test or a calibrated peer only.
        if (legacyRecorderSdk() || !supportsPstnCallAudio()) return false
        return runCatching {
            AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(audio) as? Boolean
        }.getOrNull()
    }

    private fun telephonyPortCount(flag: Int) = runCatching {
        audio?.getDevices(flag)?.count { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }.getOrNull()

    private fun diagnostics(): ByteArray {
        val manager = audio
        val tx = telephonyPortCount(AudioManager.GET_DEVICES_OUTPUTS)?.let { it > 0 }
        val rx = telephonyPortCount(AudioManager.GET_DEVICES_INPUTS)?.let { it > 0 }
        val uid = Process.myUid()
        val identity = when (uid) {
            0 -> "root"
            2000 -> "shell"
            else -> "other"
        }
        val permissions = AudioDiagnostics.componentPermissions.map { key ->
            key to runCatching {
                AudioProcessContext.context.checkPermission("android.permission.${key.uppercase()}", Process.myPid(), uid) ==
                    PackageManager.PERMISSION_GRANTED
            }.getOrNull()
        }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL} (${Build.HARDWARE})" else Build.HARDWARE
        val header = buildString {
            appendLine("Component: uid=$uid sdk=${Build.VERSION.SDK_INT} android=${Build.VERSION.RELEASE} bridge=${AudioBridge.VERSION}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) soc=$soc")
            appendLine("Build: ${Build.FINGERPRINT}")
            appendLine("Interceptable: ${canIntercept()} mode=${runCatching { manager?.mode }.getOrNull()} telephony tx=$tx rx=$rx")
            appendLine("Redirect: active=${handset.isRedirected()} allowed=${synchronized(this@CallAudioServer) { media?.allowRedirect }}")
            appendLine("Last uplink check: $lastCheck")
            appendLine("Audio patches: " + runCatching {
                val patches = CallMicGain.AndroidPorts(checkNotNull(manager)).patches()
                "${patches.size} direct=${DirectCallPaths.inspect(patches)}"
            }.getOrElse { "unavailable (${it.javaClass.simpleName})" })
            appendLine(AudioDiagnostics.COMPONENT_PREFIX + AudioDiagnostics.encode("identity" to identity,
                "bridge" to AudioBridge.VERSION, "telephony_tx" to tx, "telephony_rx" to rx, *permissions.toTypedArray()))
            appendLine("Log:")
        }
        return fitText(header, synchronized(history) { history.toList() })
    }

    private fun hidden(name: String, format: AudioFormat): Any? =
        AudioManager::class.java.getMethod(name, AudioFormat::class.java).invoke(audio, format)

    private fun audioManager(): AudioManager? = runCatching {
        AudioManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
            .newInstance(AudioProcessContext.context)
    }.recoverCatching { AudioProcessContext.context.getSystemService(AudioManager::class.java) }.getOrNull()

    companion object {
        const val TOKEN_ENV = "XCALL_AUDIO_TOKEN"
        const val PROCESS_NAME = "ezcall_audio"
        private const val CALL_STREAM = AudioManager.STREAM_VOICE_CALL
        private const val AUDIO_READY_POLL_MS = 25L
        // Total wait for the stopped capture, uplink and monitor workers before release moves off this thread.
        private const val CLOSE_JOIN_MS = 1_000L
        private const val CALL_AUDIO_OPEN_TIMEOUT_MS = 1_500L
        private const val CALL_AUDIO_RETRY_MS = 150L
        private const val REDIRECT_READY_TIMEOUT_MS = 400L
        private const val CHECK_SETTLE_MS = 1_500L
        private const val CHECK_TIMEOUT_MS = 15_000L
        private const val PROGRESS_MS = 5_000L
        private const val NO_CAPTURE_MS = 3_000L
        private const val STREAM_GAP_MS = 3_000L
        private const val LOG_LINES = 150
        private val history = ArrayDeque<String>()

        @JvmStatic
        fun main(args: Array<String>) {
            val port = args.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1024..65535 }
            val token = System.getenv(TOKEN_ENV)?.let(::decodeHex)
            if (port == null || token?.size != 32) {
                log("Missing port or token")
                exitProcess(2)
            }
            Looper.prepareMainLooper()
            AudioProcessContext.install()
            val server = CallAudioServer(token)
            val listener = try {
                ServerSocket(port, 4, InetAddress.getLoopbackAddress())
            } catch (_: IOException) {
                log("Port $port is busy")
                exitProcess(3)
            }
            log("Ready, sdk=${Build.VERSION.SDK_INT}, intercept=${server.canIntercept()}")
            while (true) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    continue
                }
                if (server.clients.incrementAndGet() > 4) {
                    server.clients.decrementAndGet()
                    runCatching { socket.close() }
                    continue
                }
                thread(name = "xcall-audio-client") { server.serve(socket) }
            }
        }

        internal fun decodeHex(value: String): ByteArray? {
            if (value.length % 2 != 0) return null
            return ByteArray(value.length / 2) { index ->
                value.substring(index * 2, index * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
            }
        }

        private fun log(message: String) {
            System.err.println("$PROCESS_NAME: $message")
            synchronized(history) {
                history.addLast("${SystemClock.elapsedRealtime() / 1000}s $message")
                while (history.size > LOG_LINES) history.removeFirst()
            }
        }

        internal fun fitText(header: String, lines: List<String>, limit: Int = AudioBridge.MAX_TEXT): ByteArray {
            var kept = lines
            while (true) {
                val text = (header + kept.joinToString(separator = System.lineSeparator())).toByteArray(Charsets.UTF_8)
                if (text.size <= limit) return text
                if (kept.isEmpty()) return text.copyOf(limit)
                kept = kept.drop(maxOf(1, kept.size / 8))
            }
        }
    }
}

internal class CaptureSilence {
    private var readiness = 0
    private var since: Long? = null

    fun reset() {
        readiness = 0
        since = null
    }

    fun failed(readiness: Int, silenced: Boolean, now: Long): Boolean {
        if (!silenced || readiness == 0) {
            reset()
            return false
        }
        if (this.readiness != readiness) {
            this.readiness = readiness
            since = now
        }
        return now - checkNotNull(since) >= 750L
    }
}

// app_process starts without an application. Audio clients still need attribution for the process identity.
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "StaticFieldLeak")
private object AudioProcessContext {
    private val uid = Process.myUid()
    private val identityPackage = if (uid == 0) "root" else "com.android.shell"
    lateinit var context: Context
        private set

    fun install() {
        val threadClass = Class.forName("android.app.ActivityThread")
        val activityThread = threadClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        threadClass.field("sCurrentActivityThread").set(null, activityThread)
        threadClass.field("mSystemThread").setBoolean(activityThread, true)
        runCatching {
            val controller = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"))
                .apply { isAccessible = true }.newInstance(activityThread)
            threadClass.field("mConfigurationController").set(activityThread, controller)
        }
        runCatching {
            val bindingClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val binding = bindingClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            bindingClass.field("appInfo").set(binding, ApplicationInfo().apply { packageName = identityPackage })
            threadClass.field("mBoundApplication").set(activityThread, binding)
        }
        val system = threadClass.getDeclaredMethod("getSystemContext").invoke(activityThread) as Context
        context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ProcessIdentityWithAttribution(system)
            else ProcessIdentity(system)
        runCatching {
            val application = Application()
            ContextWrapper::class.java.field("mBase").set(application, context)
            threadClass.field("mInitialApplication").set(activityThread, application)
        }
    }

    private fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }

    private open class ProcessIdentity(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = identityPackage
        override fun getOpPackageName() = identityPackage
        override fun getApplicationContext(): Context = this
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class ProcessIdentityWithAttribution(base: Context) : ProcessIdentity(base) {
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(uid).setPackageName(identityPackage).build()
    }
}
