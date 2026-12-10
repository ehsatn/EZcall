package app.ezcall.android

import app.ezcall.android.AudioDiagnostics.Stage
import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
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
                    AudioBridge.START, AudioBridge.START_TRIAL, AudioBridge.START_CALIBRATION -> {
                        val (attempt, request) = requireNotNull(AudioBridge.untag(payload))
                        require(attempt > 0)
                        val trial = if (message == AudioBridge.START_TRIAL) requireNotNull(AudioBridge.readTrial(request)) else null
                        val requestStart = if (trial == null) requireNotNull(AudioBridge.CallStart.decode(request))
                        else AudioBridge.CallStart(trial.second, fastCapture = false, isolateHandset = false)
                        owner = start(output, attempt, requestStart, trial?.first, message == AudioBridge.START_CALIBRATION)
                    }
                    AudioBridge.STOP -> {
                        val restore = AudioBridge.stopRestoresHandset(payload)
                        synchronized(this) {
                            owner?.let(::stop)
                            if (restore && media == null) handset.resumeHandset()
                        }
                        owner = null
                    }
                    AudioBridge.RECEIVER_READY -> {
                        val (readiness, extra) = requireNotNull(AudioBridge.untag(payload))
                        val keepSilent = AudioBridge.pauseKeepsHandsetSilent(readiness, extra)
                        synchronized(this) {
                            if (owner === media) {
                                if (keepSilent && supportsHandsetAudioIsolation()) {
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

    private fun start(output: DataOutputStream, attempt: Int, request: AudioBridge.CallStart, trialId: Int?,
                      calibration: Boolean): Media? {
        val redirect = request.mode == AudioBridge.MODE_REDIRECT
        val next = Media(output, attempt, redirect, trialId, request.fastCapture, calibration, request.isolateHandset)
        synchronized(this) {
            media?.close()
            media = null
            val opened = runCatching { next.open() }.onFailure {
                log("Couldn't open call audio: ${it.javaClass.simpleName}")
            }
            if (opened.isFailure || next.record == null || (!redirect && next.track == null)) {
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
                              val allowRedirect: Boolean, private val trialId: Int?, private val fastCapture: Boolean,
                              private val calibration: Boolean, private val requireIsolation: Boolean) {
        @Volatile private var running = true
        private val isolateHandset = supportsHandsetAudioIsolation()
        private val holdHandsetSilence = fastCapture && isolateHandset && !requireIsolation
        private val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
        private val extraUplinkFrames = if (allowRedirect) 0 else firmware.normalUplinkExtraFrames
        private val uplink = ArrayBlockingQueue<AudioBridge.QueuedPcm>(AudioBridge.uplinkQueueFrames(fastCapture, extraUplinkFrames))
        private val uplinkOverflow = AtomicInteger()
        private val receivedMs = AtomicInteger()
        private val voicedMs = AtomicInteger()
        private val missingMs = AtomicInteger()
        private val downlinkMs = AtomicInteger()
        private val expiredFrames = AtomicInteger()
        private val writtenReceiverBytes = AtomicLong()
        private val startedAt = SystemClock.elapsedRealtime()
        @Volatile private var outputType: Int? = null
        @Volatile private var readError: Int? = null
        @Volatile private var writeError: Int? = null
        @Volatile private var firstPcmMs: Long? = null
        private var activeRoute: String? = null
        private var muteRequested: Boolean? = null
        private var microphoneMuted: Boolean? = null
        private var openError: String? = null
        private var reported = false
        var stage = Stage.INTERCEPT_UNAVAILABLE
        var telephonyAudioUnavailable = false
            private set
        private val dtmf = ArrayBlockingQueue<Char>(12)
        private val workers = mutableListOf<Thread>()
        private val echoFilter = if (allowRedirect) null else CallEchoFilter()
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
        @Volatile private var checkDone = false

        fun open() {
            var interceptionChecked = !firmware.checkPstnInterceptionInCall
            if (interceptionChecked && !checkInterception()) return
            if (allowRedirect && !isolateHandset) {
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
                    if (requireIsolation && !handset.holdingSilence) handset.keepSilentUntilIdle()
                    if (!interceptionChecked) {
                        if (!checkInterception()) return
                        interceptionChecked = true
                    }
                    if (record == null) {
                        stage = Stage.DOWNLINK_OPEN
                        openTelephonyDownlink()
                    }
                    if (record != null) {
                        stage = Stage.WAITING_RECEIVER
                        if (allowRedirect) return
                        stage = Stage.UPLINK_OPEN
                        if (track == null) openUplink()
                        if (track != null) {
                            stage = Stage.WAITING_RECEIVER
                            return
                        }
                    }
                }
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return
                // Poll mode quickly, but give a HAL that refused the streams time before reopening them.
                Thread.sleep(minOf(remaining, if (inCall) CALL_AUDIO_RETRY_MS else AUDIO_READY_POLL_MS))
            }
        }

        private fun checkInterception(): Boolean {
            val interceptable = canIntercept()
            if (interceptable == true) return true
            stage = Stage.INTERCEPT_UNAVAILABLE
            telephonyAudioUnavailable = AudioBridge.telephonyAudioUnavailable(interceptable, audio?.mode,
                hasTelephonyDevice(AudioManager.GET_DEVICES_OUTPUTS))
            return false
        }

        fun begin() {
            record?.let { input -> workers += thread(name = "xcall-downlink") { capture(input) } }
            workers += thread(name = "xcall-uplink") { inject() }
        }

        fun play(expected: Int, pcm: ByteArray, wifi: Boolean) {
            if (pcm.isEmpty() || pcm.size % 2 != 0 || (wifi && (!fastCapture || pcm.size != AudioBridge.FRAME_BYTES))) return
            val frame = AudioBridge.QueuedPcm(pcm, SystemClock.elapsedRealtime(), wifi)
            synchronized(this@CallAudioServer) {
                if (media !== this || !running || readiness == 0 || readiness != expected) return
                // Wi-Fi microphone callbacks can arrive in batches larger than the Bluetooth queue.
                val limit = AudioBridge.uplinkQueueFrames(wifi, extraUplinkFrames)
                while (uplink.size >= limit) if (uplink.poll() != null) uplinkOverflow.incrementAndGet()
                uplink.add(frame)
            }
        }

        fun queueDtmf(digit: Char) {
            synchronized(this@CallAudioServer) {
                if (media === this && running && receiverReady) dtmf.offer(digit)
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
                val mode = handset.activate(allowRedirect, redirectDeadline)
                // Open the redirect track after switching modes so audio policy selects the new route.
                if (track == null) {
                    stage = Stage.UPLINK_OPEN
                    openUplink()
                    while (allowRedirect && track == null && waitForAudio(redirectDeadline)) openUplink()
                }
                val sink = checkNotNull(track) { "Couldn't open telephony uplink in ${modeName(mode)} mode" }
                stage = Stage.ACTIVATE
                sink.play()
                val silence = ByteArray(AudioBridge.FRAME_BYTES * 2)
                val primed = sink.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                if (primed < 0) writeError = primed
                check(primed >= 0) { "Uplink priming failed: $primed" }
                val deadline = SystemClock.elapsedRealtime() + 250
                while (streamFailure(activating = true) != null && waitForAudio(deadline)) Unit
                checkTelephonyOutput(sink)
                streamFailure(activating = true)?.let { error(it) }
                check(probeMode() == mode) { "Call audio mode changed during activation" }
                val muteMic = requireIsolation || (isolateHandset && (fastCapture ||
                    !firmware.keepsHandsetMicState(allowRedirect, guidedTrial = trialId != null)))
                activeRoute = if (mode == AudioBridge.MODE_REDIRECT) "redirect" else "normal"
                stage = Stage.ISOLATION
                muteRequested = muteMic || holdHandsetSilence
                if (requireIsolation || holdHandsetSilence) handset.keepSilentUntilIdle()
                else if (isolateHandset) handset.silence(muteMic)
                stage = Stage.ENDED
                send(AudioBridge.ROUTE_ACTIVE, AudioBridge.tagged(next, byteArrayOf(mode.toByte())))
                readyAt = SystemClock.elapsedRealtime()
                readiness = next
                watch = routeChecks.scheduleWithFixedDelay({
                    synchronized(this@CallAudioServer) {
                        if (readiness == next) {
                            if ((requireIsolation || holdHandsetSilence) && !handset.isSilent()) {
                                val isolation = runCatching {
                                    handset.keepSilentUntilIdle()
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
                            } else if (SystemClock.elapsedRealtime() - maxOf(lastDownlinkAt, readyAt) >= DOWNLINK_GAP_MS) {
                                mediaFailed(Stage.CAPTURE_STALLED, "Android stopped delivering call audio frames.",
                                    IOException("Downlink capture stalled"), routeFailed = false)
                            }
                        }
                    }
                }, 500, 500, TimeUnit.MILLISECONDS)
                log("Call audio relay active in ${modeName(mode)} mode; Receiver ready ${acknowledgedAt - openedAt}ms after offer")
                startCheck()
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
            val route = sink.routedDevice?.type
            outputType = route
            return when {
                !running || failed -> "Telephony streams are closed"
                input.recordingState != AudioRecord.RECORDSTATE_RECORDING -> "Telephony capture stopped"
                // Once active, the capture worker waits for persistent silencing before giving up.
                activating && input.activeRecordingConfiguration?.isClientSilenced == true -> "Android silenced telephony capture"
                sink.playState != AudioTrack.PLAYSTATE_PLAYING -> "Telephony playback stopped"
                route != null && route != AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony playback moved to device type $route"
                else -> null
            }
        }

        fun close() {
            if (!running) return
            running = false
            val evidence = collectEvidence()
            pauseRelay()
            runCatching { record?.stop() }
            runCatching { track?.stop() }
            try {
                workers.forEach { it.join(500) }
                monitor?.join(500)
            } finally {
                runCatching { record?.release() }
                runCatching { track?.release() }
            }
            sendEvidence(evidence)
        }

        private fun pauseRelay() {
            if (receiverReady) microphoneMuted = runCatching { audio?.isMicrophoneMute }.getOrNull()
            readiness = 0
            watch?.cancel(false)
            watch = null
            uplinkGeneration++
            uplink.clear()
            dtmf.clear()
            runCatching {
                track?.pause()
                track?.flush()
            }
            handset.pauseRelay()
        }

        private fun collectEvidence(): String? {
            if (reported) return null
            reported = true
            if (receiverReady || stage == Stage.ISOLATION) {
                microphoneMuted = runCatching { audio?.isMicrophoneMute }.getOrNull()
            }
            val voicedTime = voicedMs.get()
            return AudioDiagnostics.encode(
                "attempt" to attempt, "trial" to trialId, "stage" to stage.name.lowercase(),
                "route" to if (allowRedirect) "redirect" else "normal", "active_route" to activeRoute,
                "duration_ms" to SystemClock.elapsedRealtime() - startedAt,
                "received_ms" to receivedMs.get(), "voiced_ms" to voicedTime, "missing_ms" to missingMs.get(),
                "downlink_ms" to downlinkMs.get(), "written_receiver_bytes" to writtenReceiverBytes.get(),
                "expired_frames" to expiredFrames.get(), "overflow_frames" to uplinkOverflow.get(),
                "underruns" to runCatching { track?.underrunCount }.getOrNull(),
                "first_pcm_ms" to firstPcmMs, "output_type" to outputType, "open_error" to openError,
                "read_error" to readError, "write_error" to writeError,
                "mute_requested" to muteRequested, "microphone_muted" to microphoneMuted
            )
        }

        private fun sendEvidence(detail: String?) {
            if (detail != null) runCatching { send(AudioBridge.AUDIO_EVIDENCE, detail.toByteArray(Charsets.UTF_8)) }
        }

        private fun mediaFailed(stage: Stage, message: String, error: Throwable, routeFailed: Boolean = true,
                                expectedReadiness: Int? = null) {
            if (!running) return
            val evidence = synchronized(this@CallAudioServer) {
                if (!running || failed || expectedReadiness != null && readiness != expectedReadiness) return
                failed = true
                this.stage = stage
                val detail = collectEvidence()
                pauseRelay()
                detail
            }
            log("$message: ${error.javaClass.simpleName}")
            sendEvidence(evidence)
            runCatching { send(if (routeFailed) AudioBridge.ROUTE_FAILED else AudioBridge.ERROR, message.toByteArray()) }
        }

        private fun capture(input: AudioRecord) {
            val frame = ByteArray(if (fastCapture) LanPcm.FRAME_BYTES else AudioBridge.FRAME_BYTES)
            val captureClock = PcmCaptureClock()
            var checkCaptureAt = 0L
            val captureSilence = CaptureSilence()
            var lastTrialMode: Int? = null
            var echoLogged = false
            val frameMs = frame.size * 500L / AudioBridge.SAMPLE_RATE
            val stats = AudioStats("Far-end audio", "captured", frameMs)
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                while (running) {
                    var filled = 0
                    while (running && filled < frame.size) {
                        val count = input.read(frame, filled, frame.size - filled)
                        if (count < 0) {
                            readError = count
                            throw IOException("Audio read failed: $count")
                        }
                        filled += count
                    }
                    if (!running) break
                    val capturedAt = captureClock.read(input, filled)
                    lastDownlinkAt = SystemClock.elapsedRealtime()
                    val activeReadiness = readiness
                    if (!running || activeReadiness == 0) {
                        captureSilence.reset()
                        stats.flush()
                        continue
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now >= checkCaptureAt) {
                        checkCaptureAt = now + 250
                        if (captureSilence.failed(activeReadiness, input.activeRecordingConfiguration?.isClientSilenced == true, now)) {
                            mediaFailed(Stage.CAPTURE, "Android stopped capturing call audio.",
                                IllegalStateException("PSTN capture silenced"), expectedReadiness = activeReadiness)
                            continue
                        }
                        if (trialId != null && now - readyAt >= CHECK_SETTLE_MS) {
                            val mode = probeMode()
                            if (mode != null && mode != lastTrialMode && relaying()) {
                                send(AudioBridge.TRIAL_MODE, AudioBridge.trialPayload(trialId, mode))
                                lastTrialMode = mode
                            }
                        }
                    }
                    if (readiness == activeReadiness && captureClock.isStale(capturedAt, now)) {
                        if (captureClock.isStalled(now)) {
                            mediaFailed(Stage.CAPTURE_STALLED, "Android could not keep telephony capture current.",
                                IOException("Downlink capture delivered stale audio"), routeFailed = false,
                                expectedReadiness = activeReadiness)
                        }
                        continue
                    }
                    if (readiness == activeReadiness) {
                        if (echoFilter?.suppress(uplinkGeneration, frame) == true && !echoLogged) {
                            echoLogged = true
                            log("Normal call: suppressed injected audio in the downlink")
                        }
                        stats.add(frame)
                        send(AudioBridge.PCM, AudioBridge.tagged(activeReadiness, frame))
                        downlinkMs.addAndGet(frameMs.toInt())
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
            var voice = AudioBridge.UplinkPcm(extraUplinkFrames)
            var tone: ByteArray? = null
            var toneOffset = 0
            var firstFrame = true
            val stats = AudioStats("Receiver audio", "received") {
                ", PCM expired=${voice.expiredFrames}, overflow in stream=${uplinkOverflow.get()}, " +
                    "track underruns=${runCatching { track?.underrunCount }.getOrNull()}"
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
                    if (generation != uplinkGeneration) {
                        stats.flush()
                        generation = uplinkGeneration
                        voice = AudioBridge.UplinkPcm(extraUplinkFrames)
                        tone = null
                        firstFrame = true
                    }
                    if (tone == null) {
                        tone = dtmf.poll()?.let(AudioBridge::dtmfPcm)
                        toneOffset = 0
                    }
                    val signal = tone
                    // The blocking track write paces the stream even while Bluetooth supplies no PCM.
                    val expiredBefore = voice.expiredFrames
                    val received = voice.poll(uplink, SystemClock.elapsedRealtime())
                    val expired = voice.expiredFrames - expiredBefore
                    if (expired > 0) expiredFrames.addAndGet(expired)
                    val voiced = stats.add(received)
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
                    val pcm = voice.frame(received, boost = !handset.isRedirected())
                    if (signal != null) {
                        AudioBridge.mixDtmf(pcm, signal, toneOffset)
                        toneOffset += pcm.size
                        if (toneOffset >= signal.size) tone = null
                    }
                    check?.injected(SystemClock.elapsedRealtime(), UplinkCheck.rms(pcm))
                    echoFilter?.remember(generation, pcm)
                    var offset = 0
                    var writeProgressAt = SystemClock.elapsedRealtime()
                    while (running && receiverReady && generation == uplinkGeneration && offset < pcm.size) {
                        checkTelephonyOutput(sink)
                        val written = sink.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        if (!receiverReady || generation != uplinkGeneration) break
                        if (written < 0) {
                            writeError = written
                            throw IOException("Call audio injection failed: $written")
                        }
                        if (written == 0) {
                            if (SystemClock.elapsedRealtime() - writeProgressAt >= PcmCaptureClock.MAX_DELAY_MS) {
                                mediaFailed(Stage.INJECT_STALLED, "Android could not keep telephony playback current.",
                                    IOException("Uplink playback stalled"), routeFailed = false)
                                return
                            }
                            Thread.sleep(3)
                            continue
                        }
                        writeProgressAt = SystemClock.elapsedRealtime()
                        offset += written
                        if (received != null) writtenReceiverBytes.addAndGet(written.toLong())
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
            if (!calibration && trialId == null) return
            if (checkDone || monitor != null || !running) return
            val worker = thread(start = false, name = "xcall-uplink-check", isDaemon = true) {
                try {
                    watchUplink()
                } finally {
                    check = null
                    monitor = null
                }
            }
            monitor = worker
            worker.start()
        }

        private fun watchUplink() {
            // Let the handset redirect settle first, so the check measures the mode the call stays in.
            if (!settle()) return stoppedEarly("before uplink capture opened")
            val mode = probeMode() ?: return stoppedEarly("call audio mode unavailable")
            log("Uplink check starting in ${modeName(mode)} mode")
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
                while (running && receiverReady && !failed) {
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
                        if (!relaying()) return stoppedEarly("receiver stopped relaying during check")
                        return if (probeMode() == mode) {
                            finishCheck(mode, AudioBridge.CHECK_REACHED, "receiver voice reached the call")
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

        private fun settle(): Boolean {
            val until = if (calibration) readyAt + CallAudioCalibration.SPEAK_AT_MS
                else SystemClock.elapsedRealtime() + CHECK_SETTLE_MS
            while (running && receiverReady && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            return running && receiverReady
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
            if (checkDone) return
            lastCheck = "stopped early, $reason (${modeName()} mode); ${check?.summary() ?: "no audio measured"}"
            log("Uplink check $lastCheck")
        }

        private fun finishCheck(mode: Int, result: Int, detail: String) {
            if (checkDone) return
            checkDone = true
            lastCheck = "$detail (${modeName(mode)} mode)" + (check?.let { "; ${it.summary()}" } ?: "")
            log("Uplink check: $lastCheck")
            runCatching { send(AudioBridge.UPLINK_CHECK, byteArrayOf(result.toByte(), mode.toByte())) }
        }

        private fun openUplinkMonitor(): AudioRecord? {
            if (Build.VERSION.SDK_INT < 33) return null
            for (rate in intArrayOf(AudioBridge.SAMPLE_RATE, 16_000, 8_000)) {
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

        private fun checkTelephonyOutput(sink: AudioTrack) {
            // Some HALs only report the route after playback starts.
            val route = sink.routedDevice?.type
            outputType = route
            check(route == null || route == AudioDeviceInfo.TYPE_TELEPHONY) {
                "Uplink left the modem route (device type=$route, mode=${modeName()})"
            }
        }

        private fun downlinkFormat() = AudioFormat.Builder().setSampleRate(AudioBridge.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()

        private fun openTelephonyDownlink() {
            val intercepted = runCatching {
                hidden("getCallDownlinkExtractionAudioRecord", downlinkFormat()) as? AudioRecord
            }.getOrElse { error ->
                openError = openErrorCode(error)
                return
            }
            val initialized = intercepted?.state == AudioRecord.STATE_INITIALIZED
            if (intercepted != null && started(intercepted)) {
                record = intercepted
                openError = null
            } else {
                openError = if (initialized) "not_recording" else "not_initialized"
            }
        }

        private fun openUplink() {
            val format = AudioFormat.Builder().setSampleRate(AudioBridge.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val candidate = runCatching { hidden("getCallUplinkInjectionAudioTrack", format) as? AudioTrack }.getOrElse { error ->
                openError = openErrorCode(error)
                return
            }
            if (candidate?.state == AudioTrack.STATE_INITIALIZED) {
                audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.filter { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
                    ?.singleOrNull()
                    ?.let { candidate.setPreferredDevice(it) }
                runCatching {
                    candidate.setBufferSizeInFrames(AudioBridge.FRAME_SAMPLES * 3)
                    candidate.setStartThresholdInFrames(AudioBridge.FRAME_SAMPLES * 2)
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
        private var mutedByRelay = false
        private var micMutedByRelay = false
        private var idleCheck: ScheduledFuture<*>? = null
        val holdingSilence get() = idleCheck != null

        @Suppress("DEPRECATION") // The helper observes carrier call state independently of Wi-Fi routing.
        fun keepSilentUntilIdle() = runCatching {
            val telephony = checkNotNull(AudioProcessContext.context.getSystemService(TelephonyManager::class.java))
            check(telephony.callState != TelephonyManager.CALL_STATE_IDLE) { "The cellular call already ended" }
            if (idleCheck == null) {
                idleCheck = routeChecks.scheduleWithFixedDelay({
                    synchronized(this@CallAudioServer) {
                        if (runCatching { telephony.callState == TelephonyManager.CALL_STATE_IDLE }.getOrDefault(false)) {
                            resumeHandset()
                        }
                    }
                }, 400, 400, TimeUnit.MILLISECONDS)
            }
            isolate()
        }.getOrElse { throw HandsetIsolationException(it) }

        fun isSilent() = microphoneMuted() && playbackMuted()

        fun isolate() = runCatching {
            silence(muteMic = true)
            check(playbackMuted()) { "Couldn't verify handset call playback was muted" }
        }.getOrElse { throw HandsetIsolationException(it) }

        fun resumeHandset() {
            idleCheck?.cancel(false)
            idleCheck = null
            restore()
        }

        fun pauseRelay() {
            if (idleCheck == null) {
                resumeHandset()
            } else {
                audio?.let(::releaseRedirect)
                runCatching { silence(muteMic = true) }
                    .onFailure { log("Could not keep handset silent: ${it.javaClass.simpleName}") }
            }
        }

        fun activate(redirect: Boolean, deadline: Long): Int {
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
            val manager = checkNotNull(audio)
            mutePlayback()
            if (muteMic) {
                if (!manager.isMicrophoneMute) {
                    manager.isMicrophoneMute = true
                    micMutedByRelay = true
                }
                check(microphoneMuted()) { "Handset microphone mute did not take effect" }
            } else restoreMicrophone(manager)
            log(if (muteMic) "Handset microphone muted during call relay"
                else "In-call audio: left handset microphone state unchanged")
        }

        fun isRedirected() = redirected
        fun microphoneMuted() = runCatching { audio?.isMicrophoneMute == true }.getOrDefault(false)
        fun playbackMuted() = runCatching {
            audio?.let { it.isStreamMute(CALL_STREAM) || it.getStreamVolume(CALL_STREAM) == 0 } == true
        }.getOrDefault(false)

        fun restore() {
            val manager = audio ?: return
            restoreMicrophone(manager)
            releaseRedirect(manager)
            if (mutedByRelay) {
                runCatching {
                    manager.adjustStreamVolume(CALL_STREAM, AudioManager.ADJUST_UNMUTE, 0)
                    check(!manager.isStreamMute(CALL_STREAM)) { "Call stream still muted" }
                    mutedByRelay = false
                    log("Handset call playback unmuted")
                }.onFailure { log("Couldn't unmute handset call playback: ${it.javaClass.simpleName}") }
            }
            val saved = savedVolume ?: return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
            runCatching {
                // Leave the volume alone if the user changed it during the call.
                if (manager.getStreamVolume(CALL_STREAM) == manager.getStreamMinVolume(CALL_STREAM)) {
                    manager.setStreamVolume(CALL_STREAM, saved, 0)
                    log("Handset call volume restored to $saved")
                }
                savedVolume = null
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
                manager.adjustStreamVolume(CALL_STREAM, AudioManager.ADJUST_MUTE, 0)
                if (manager.isStreamMute(CALL_STREAM)) {
                    mutedByRelay = true
                    log("Handset call playback muted")
                    return
                }
            }.onFailure { log("Couldn't mute handset call playback: ${it.javaClass.simpleName}") }
            if (savedVolume == null) lowerVolume()
        }

        private fun restoreMicrophone(manager: AudioManager) {
            if (!micMutedByRelay) return
            runCatching {
                manager.isMicrophoneMute = false
                check(!manager.isMicrophoneMute) { "Microphone is still muted" }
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
                    manager.setStreamVolume(CALL_STREAM, lowest, 0)
                    savedVolume = current
                }
                log("Handset call volume lowered ($current -> $lowest)")
            }.onFailure { log("Couldn't lower handset call volume: ${it.javaClass.simpleName}") }
        }

    }

    // Android 13 system APIs route call audio through the HAL's telephony RX and TX devices when the phone has them.
    private fun canIntercept(): Boolean? {
        if (!supportsPstnCallAudio()) return false
        return runCatching {
            AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(audio) as? Boolean
        }.getOrNull()
    }

    private fun hasTelephonyDevice(flag: Int) = runCatching {
        audio?.getDevices(flag)?.any { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }.getOrNull()

    private fun diagnostics(): ByteArray {
        val manager = audio
        val tx = hasTelephonyDevice(AudioManager.GET_DEVICES_OUTPUTS)
        val rx = hasTelephonyDevice(AudioManager.GET_DEVICES_INPUTS)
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
        private const val CALL_AUDIO_OPEN_TIMEOUT_MS = 1_500L
        private const val CALL_AUDIO_RETRY_MS = 150L
        private const val REDIRECT_READY_TIMEOUT_MS = 400L
        private const val CHECK_SETTLE_MS = 1_500L
        private const val CHECK_TIMEOUT_MS = 45_000L
        private const val PROGRESS_MS = 5_000L
        private const val NO_CAPTURE_MS = 3_000L
        private const val DOWNLINK_GAP_MS = 3_000L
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
