package app.ezcall.android

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

// Android 12 supports two experimental paths, direct root and the system call recorder.
internal fun android12Audio(sdk: Int = Build.VERSION.SDK_INT) = sdk in 31..32

internal fun legacyRecorderSdk(sdk: Int = Build.VERSION.SDK_INT) = sdk in 30..32

internal fun supportsPstnCallAudio(sdk: Int = Build.VERSION.SDK_INT) =
    sdk >= 30 || (sdk == 27 && HanoferAudio.matchesDevice())

internal fun supportsHandsetAudioIsolation(sdk: Int = Build.VERSION.SDK_INT) = sdk > Build.VERSION_CODES.TIRAMISU

/** True only when call recording is both allowed and actively attached to [callId]. */
internal fun recordsCallAudio(recordable: Boolean, tapCallId: String?, callId: String): Boolean =
    recordable && tapCallId == callId

/**
 * Relay side of live call audio. The privileged component captures the far end of the SIM call and injects the
 * receiving phone microphone into it. This class encodes and decodes Opus and seals each packet for the BLE audio channel.
 */
internal class CallAudio(private val context: Context, private val events: Events) {
    /** Optional non-blocking tee for call recording. Implementations must never block the call path. */
    interface PcmTap {
        fun downlink(pcm: ByteArray)
        fun uplink(pcm: ByteArray)
    }

    private data class RecordingTap(val callId: String, val sink: PcmTap)
    @Volatile private var recordingTap: RecordingTap? = null

    /** Enables the recording tee for one active call, or clears it with a null call id. */
    fun setRecordingTap(callId: String?, sink: PcmTap?) {
        val next = if (callId != null && sink != null) RecordingTap(callId, sink) else null
        if (recordingTap == next) return
        recordingTap = next
        // A half-frame buffered under the previous tap must never pair with the new recording.
        stream?.let { current -> synchronized(current) { current.recordingHalves.clear() } }
    }

    interface Events {
        fun onNumberSpoken(attempt: Int, readiness: Int, probe: GuidedNumber, value: Int?, available: Boolean)
        fun onAudioStatus(status: Status)
        fun onAutomaticSetupIssue(issue: AudioSetupDiagnostics.ShizukuIssue)
        fun onAudioStarted(attempt: Int, key: ByteArray, uplink: Boolean, pairedDownlink: Boolean, lanPcm: Boolean, directOpus: Boolean)
        fun onRouteActive(attempt: Int, readiness: Int, mode: Int)
        fun onAudioStopped(attempt: Int, reason: String?, routeFailed: Boolean, uplinkReception: String? = null)
        fun lanPcmReady(): Boolean
        fun onAudioPacket(attempt: Int, readiness: Int, packet: ByteArray, lanPcm: Boolean)
        fun onUplinkCheck(attempt: Int, readiness: Int, result: Int, mode: Int, paths: DirectCallPaths)
    }

    enum class Status(val wire: String) { NONE("none"), LISTEN("listen"), TWO_WAY("two_way") }

    private val control = Executors.newSingleThreadExecutor()
    private val decoding = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(AudioBridge.LIVE_QUEUE_FRAMES), ThreadFactory { task ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                task.run()
            }, "ezcall-decode").apply { isDaemon = true }
        }, ThreadPoolExecutor.DiscardOldestPolicy())
    @Volatile private var link: Link? = null
    @Volatile private var stream: Stream? = null
    @Volatile var status = Status.NONE
        private set

    internal class DownlinkPackets(payloadLimit: Int, supportsPairs: Boolean, media: CallMedia = CallMedia.GATT) {
        // Pair frames so each Bluetooth delivery can replenish 40 ms of playback.
        val paired = supportsPairs && payloadLimit >= 96
        val frameLimit = when {
            paired -> minOf(96, (payloadLimit - 2) / 2)
            media == CallMedia.COC -> minOf(96, payloadLimit)
            else -> payloadLimit
        }
        val maximumPayload get() = if (paired) 2 + 2 * frameLimit else frameLimit
        private var pending: ByteArray? = null

        fun pack(frames: List<ByteArray>): List<ByteArray> {
            if (!paired) return frames
            return frames.mapNotNull { frame ->
                val first = pending
                pending = if (first == null) frame else null
                first?.let { Wire.AudioSeal.pair(it, frame) }
            }
        }

        fun reset() {
            pending = null
        }
    }

    private class Stream(val callId: String, val attempt: Int, val downlink: DownlinkPackets, val lanPcm: Boolean,
                         val directOpus: Boolean, val preparedWifiReady: () -> Boolean, val liveGatt: Boolean,
                         val recordable: Boolean, val mailbox: Boolean) {
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val seal = Wire.AudioSeal(key, Wire.AudioSeal.ANDROID_TO_IPHONE, Wire.AudioSeal.IPHONE_TO_ANDROID)
        val recordingHalves = CallRecordingPcm.RecordingHalvesGate()
        @Volatile var number: GuidedNumber? = null
        @Volatile var playing: GuidedNumber? = null
        var numberBank: GuidedVoice? = null
        var guidedCall: GuidedCall? = null
        @Volatile var feedback: GuidedFeedback? = null
        val uplink = BleAudioReception()
        val capturedHalves = LanPcm.Pair()
        val receivedHalves = LanPcm.Pair()
        val decodedUplink = AudioBridge.UplinkFrames()
        val receivedUplink = AtomicInteger()
        val expiredUplink = AtomicInteger()
        var capturedDownlinkFrames = 0
        var encodedDownlinkFrames = 0
        var encoder: Opus.CallEncoder? = null
        var decoder: Opus.CallDecoder? = null
        @Volatile var readiness = 0
        @Volatile var activeReadiness = 0
        @Volatile var lastDecodedAt = 0L
        var open = true
    }

    fun connect(launch: Boolean) = post { ensureLink(launch) }

    fun requestHanoferEnd(ringing: Boolean): Boolean {
        val current = link ?: return false
        if (!HanoferAudio.matchesDevice() || current.status != Status.TWO_WAY) return false
        val request = java.nio.ByteBuffer.allocate(9).putLong(SystemClock.elapsedRealtime())
            .put(if (ringing) 1.toByte() else 2.toByte()).array()
        return runCatching {
            AudioBridge.write(current.output, AudioBridge.END_FOREGROUND, request)
            true
        }.getOrDefault(false)
    }

    fun begin(callId: String, attempt: Int, payloadLimit: Int, media: CallMedia, supportsPairs: Boolean, normal: Boolean,
              lanPcm: Boolean,
              calibration: Boolean = false, monitorRate: Boolean = false, micTrial: Boolean = false, acoustic: Boolean = false,
              digital: Boolean = false, guidedCall: GuidedCall? = null,
              isolateHandset: Boolean = false, directOpus: Boolean = false,
              method: HandsetMethod = HandsetMethod.DEFAULT, sim: SimPath = SimPath.SYSTEM,
              mailbox: Boolean = false, allowMinimumGatt: Boolean = false,
              preparedWifiReady: () -> Boolean = { false }) = post {
        endStream(null)
        val current = ensureLink(launch = true)
        if (current == null) {
            events.onAudioStopped(attempt, "Call audio isn't running on Android. Set it up in ezcall on Android.", false)
            return@post
        }
        val fastCapture = lanPcm
        val bank = if (guidedCall != null) runCatching {
            PersianDigits.prepare(context.applicationContext)
            guidedCall.prompts(context.resources)
        }.getOrElse {
            events.onAudioStopped(attempt, "Audio calibration timed out.", false)
            return@post
        } else null
        stream = Stream(callId, attempt, DownlinkPackets(payloadLimit, supportsPairs, media), fastCapture,
            directOpus, preparedWifiReady, mailbox = mailbox,
            // The two calibration handlers rewrite PCM or play prompts and must never reach a recording.
            recordable = !calibration && guidedCall == null && !digital && !acoustic,
            liveGatt = media == CallMedia.COC && !calibration && sim == SimPath.SYSTEM &&
                (!method.reduced || (method == HandsetMethod.LOW && allowMinimumGatt))).also {
                it.guidedCall = guidedCall
                it.numberBank = bank
            }
        try {
            val mode = if (normal) AudioBridge.MODE_IN_CALL else AudioBridge.MODE_REDIRECT
            val payload = AudioBridge.CallStart(mode, fastCapture, isolateHandset, micTrial, method, sim, monitorRate).encode()
            val command = when {
                calibration && digital -> AudioBridge.START_DIGITAL
                calibration && acoustic -> AudioBridge.START_ACOUSTIC
                calibration -> AudioBridge.START_CALIBRATION
                else -> AudioBridge.START
            }
            AudioBridge.write(current.output, command,
                AudioBridge.tagged(attempt, payload))
        } catch (_: IOException) {
            drop(current)
        }
    }

    fun end(reason: String? = null, restoreHandset: Boolean = false) = post {
        if (restoreHandset && link == null) ensureLink(launch = false)
        endStream(reason, restoreHandset = restoreHandset)
    }

    fun numberTest(attempt: Int, readiness: Int) =
        stream?.takeIf { it.attempt == attempt && it.activeReadiness == readiness }?.number

    fun playMailboxPrompt(token: Int, prompt: ByteArray, completed: (Boolean) -> Unit) {
        val audio = stream
        val current = link
        if (audio == null || !audio.mailbox || current == null || audio.attempt != token || audio.activeReadiness != token) {
            completed(false)
            return
        }
        thread(name = "ezcall-mailbox", isDaemon = true) {
            val ok = runCatching {
                var next = SystemClock.elapsedRealtime()
                for (offset in prompt.indices step AudioBridge.FRAME_BYTES) {
                    val now = SystemClock.elapsedRealtime()
                    if (next > now) Thread.sleep(next - now)
                    val frame = prompt.copyOfRange(offset, offset + AudioBridge.FRAME_BYTES)
                    synchronized(current.output) {
                        check(stream === audio && link === current && audio.activeReadiness == token)
                        AudioBridge.write(current.output, AudioBridge.PCM, AudioBridge.tagged(token, frame))
                    }
                    next = maxOf(next + AudioBridge.FRAME_MS, SystemClock.elapsedRealtime())
                }
            }.isSuccess
            completed(ok)
        }
    }

    // Start only once, after RelayService has committed this exact route to the Receiver.
    fun startNumberPlayback(attempt: Int, readiness: Int, probe: GuidedNumber) {
        val audio = stream ?: return
        val current = link ?: return
        synchronized(audio) {
            if (audio.attempt != attempt || audio.activeReadiness != readiness ||
                audio.number !== probe || audio.playing != null) return
            audio.playing = probe
        }
        thread(name = "ezcall-guided-voice", isDaemon = true) {
            fun active() = stream === audio && link === current && audio.activeReadiness == readiness &&
                audio.playing === probe
            try {
                probe.playToSim(SystemClock::elapsedRealtime, Thread::sleep, ::active, { audio.feedback }) { frame ->
                    synchronized(current.output) {
                        if (active() && (probe.microphone == null || audio.feedback != null))
                            AudioBridge.write(current.output, AudioBridge.PCM,
                            AudioBridge.tagged(readiness, frame))
                    }
                }
            } catch (_: IOException) {
                post { if (link === current && stream === audio) drop(current) }
            } finally {
                synchronized(audio) { if (audio.playing === probe) audio.playing = null }
            }
        }
    }

    fun numberFeedback(test: GuidedNumber, answer: GuidedNumber.Answer): Long {
        val audio = stream ?: return 0
        synchronized(audio) {
            if (audio.number !== test) return 0
            val bank = audio.numberBank ?: return 0
            val clip = when (answer) {
                GuidedNumber.Answer.CORRECT -> bank.success
                GuidedNumber.Answer.SPOKEN_WRONG -> bank.wrong
                GuidedNumber.Answer.UNCLEAR -> bank.unclear
                else -> return 0
            }
            val feedback = GuidedFeedback(clip, SystemClock.elapsedRealtime())
            audio.feedback = feedback
            test.discard()
            if (answer == GuidedNumber.Answer.CORRECT) {
                audio.numberBank = null
                audio.guidedCall = null
                audio.number = null
            }
            return feedback.duration
        }
    }

    fun gattSwitchPayload(attempt: Int, readiness: Int) =
        stream?.takeIf { it.liveGatt && it.attempt == attempt && it.activeReadiness == readiness }
            ?.downlink?.maximumPayload ?: 0

    fun lastDecodedAt(attempt: Int, readiness: Int) =
        stream?.takeIf { it.attempt == attempt && it.activeReadiness == readiness }?.lastDecodedAt ?: 0L

    fun setReceiverReady(readiness: Int, silenceHandset: Boolean = false) = post {
        val current = (link ?: if (silenceHandset) ensureLink(launch = true) else null) ?: return@post
        val audio = stream
        if (audio == null && !silenceHandset) return@post
        if (audio != null) synchronized(audio) {
            audio.readiness = readiness
            audio.activeReadiness = 0
            audio.playing = null
            audio.number?.discard()
            audio.number = null
            audio.feedback = null
            audio.lastDecodedAt = 0L
            audio.downlink.reset()
            audio.capturedHalves.clear()
            audio.receivedHalves.clear()
            audio.decodedUplink.clear()
            audio.recordingHalves.clear()
        }
        try {
            val payload = if (silenceHandset) byteArrayOf(AudioBridge.SILENCE_HANDSET_ON_PAUSE) else ByteArray(0)
            AudioBridge.write(current.output, AudioBridge.RECEIVER_READY, AudioBridge.tagged(readiness, payload))
        } catch (_: IOException) {
            drop(current)
        }
    }

    fun sendDtmf(callId: String, digit: Char) = post {
        val current = link ?: return@post
        if (stream?.let { it.callId == callId && it.activeReadiness > 0 } != true) return@post
        try {
            AudioBridge.write(current.output, AudioBridge.DTMF, byteArrayOf(digit.code.toByte()))
        } catch (_: IOException) {
            drop(current)
        }
    }

    fun receive(packet: ByteArray, receivedAt: Long = SystemClock.elapsedRealtime(), wifi: Boolean = false): Boolean {
        val current = stream ?: return false
        val readiness = current.activeReadiness.takeIf { it > 0 && current.decoder != null } ?: return false
        if (current.uplinkExpired(receivedAt)) return false
        val raw = wifi && current.lanPcm
        if (raw && packet.size != LanPcm.PACKET_BYTES) return false
        synchronized(current.seal) {
            val payload = current.seal.open(packet) ?: return false
            current.receivedUplink.incrementAndGet()
            val number = Wire.AudioSeal.sequence(packet)
            current.uplink.record(number)
            // Never mix or replay Receiver speech captured during a prompt, retry or closing clip.
            val mic = current.number?.microphone
            if ((current.number == null && current.playing == null) || mic?.transmitting(receivedAt) == true)
                decoding.execute { decode(current, readiness, payload, receivedAt, number, raw, mic) }
        }
        return true
    }

    fun close() {
        post {
            endStream(null, restoreHandset = true)
            link?.let(::drop)
        }
        control.shutdown()
        decoding.shutdown()
    }

    private fun ensureLink(launch: Boolean): Link? {
        link?.let { if (!it.socket.isClosed) return it }
        val opened = if (launch && Setup.enabled(context)) {
            runCatching { Setup.launch(context) }.onFailure { error ->
                if (Setup.method(context) == Setup.Method.SHIZUKU) {
                    val issue = ShizukuAudioLauncher.issue() ?: AudioSetupDiagnostics.launchIssue(error)
                    AudioSetupDiagnostics.shizukuAttempt(context, issue)
                    events.onAutomaticSetupIssue(issue)
                }
            }.getOrNull()
        } else Setup.open(context)
        link = opened
        setStatus(opened?.status ?: Status.NONE)
        if (opened != null) {
            thread(name = "xcall-audio-link", isDaemon = true) { read(opened) }
            // A user can send a report after Android has already stopped the helper.
            // Use a separate authenticated socket, never block call setup or start another helper.
            thread(name = "ezcall-audio-profile", isDaemon = true) {
                runCatching {
                    val method = Setup.method(context) ?: return@runCatching
                    if (link === opened) AudioSetupDiagnostics.remember(context, method, Setup.diagnostics(context))
                }
            }
        }
        return opened
    }

    private fun read(current: Link) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        try {
            while (true) {
                val (type, frame) = AudioBridge.read(current.input)
                val (attempt, payload) = AudioBridge.untag(frame) ?: continue
                if (type == AudioBridge.AUDIO_EVIDENCE) {
                    if (link === current && payload.size <= AudioDiagnostics.MAX_DETAIL) {
                        val detail = String(payload, Charsets.UTF_8)
                        if (AudioDiagnostics.attempt(detail)?.get("attempt") == attempt) {
                            ConnectionJournal.record(context, ConnectionJournal.Code.AUDIO_EVIDENCE, detail)
                        }
                    }
                    continue
                }
                val audio = stream?.takeIf { it.attempt == attempt && link === current } ?: continue
                when (type) {
                    AudioBridge.STARTED -> post { if (stream === audio) started(audio, payload) }
                    AudioBridge.PCM -> AudioBridge.untag(payload)?.let { (readiness, pcm) ->
                        encode(audio, readiness, pcm)
                    }
                    AudioBridge.ROUTE_ACTIVE -> {
                        val (readiness, mode) = AudioBridge.untag(payload) ?: continue
                        val route = mode.singleOrNull()?.toInt() ?: continue
                        if (route != AudioBridge.MODE_IN_CALL && route != AudioBridge.MODE_REDIRECT) continue
                        synchronized(audio) {
                            if (readiness == 0 || audio.readiness != readiness) return@synchronized
                            if (audio.activeReadiness == readiness) return@synchronized
                            audio.number = audio.numberBank?.let {
                                audio.guidedCall?.next(it.digits, it.retry, SystemClock.elapsedRealtime())
                            }
                            audio.activeReadiness = readiness
                            events.onRouteActive(attempt, readiness, route)
                        }
                    }
                    AudioBridge.UPLINK_CHECK -> {
                        val (revision, check) = AudioBridge.untag(payload) ?: continue
                        if (revision <= 0 || revision != audio.activeReadiness || check.size != 3) continue
                        val mode = check[1].toInt()
                        if (mode == AudioBridge.MODE_REDIRECT || mode == AudioBridge.MODE_IN_CALL) {
                            events.onUplinkCheck(attempt, revision, check[0].toInt(), mode, DirectCallPaths.decode(check[2]))
                        }
                    }
                    AudioBridge.ERROR, AudioBridge.ROUTE_FAILED -> post {
                        if (stream === audio) endStream(String(payload, Charsets.UTF_8).take(160),
                             routeFailed = type == AudioBridge.ROUTE_FAILED)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            post {
                if (link === current) drop(current)
            }
        }
    }

    private fun started(current: Stream, payload: ByteArray) {
        val active = payload.firstOrNull()?.toInt() ?: 0
        val injectionOpened = active and AudioBridge.UPLINK != 0
        if (current.mailbox) {
            if (!injectionOpened || active and AudioBridge.DOWNLINK == 0) {
                endStream("Voicemail requires two-way audio.")
                return
            }
            events.onAudioStarted(current.attempt, current.key.copyOf(), true, false, false, false)
            return
        }
        val directOpus = synchronized(current) {
            if (active and AudioBridge.DOWNLINK != 0) {
                current.encoder = NativeCallOpus.openEncoderOrNull(current.downlink.frameLimit)
                    ?: runCatching { Opus.Encoder(current.downlink.frameLimit) }.getOrNull()
            }
            if (injectionOpened) {
                current.decoder = NativeCallOpus.Decoder.openOrNull()
                    ?: runCatching { Opus.Decoder() }.getOrNull()
            }
            current.directOpus && !current.preparedWifiReady() && current.encoder is NativeCallOpus
        }
        if (current.encoder == null || current.decoder == null) {
            endStream("Android couldn't start the Opus codec.")
            return
        }
        events.onAudioStarted(current.attempt, current.key.copyOf(), uplink = injectionOpened,
            pairedDownlink = current.downlink.paired, lanPcm = current.lanPcm, directOpus = directOpus)
    }

    private fun encode(current: Stream, readiness: Int, pcm: ByteArray) {
        // Local voicemail never enters the receiver codec or transport. Until the greeting
        // ends there is no recording tap, so even pre-roll is discarded.
        if (current.mailbox) {
            if (stream === current && readiness > 0 && current.activeReadiness == readiness &&
                pcm.size == AudioBridge.FRAME_BYTES) {
                recordingTap?.takeIf { it.callId == current.callId }?.sink?.downlink(pcm)
            }
            return
        }
        val raw = current.lanPcm && events.lanPcmReady()
        var recordingFrame: ByteArray? = null
        val packets = synchronized(current) {
            if (!current.open || readiness == 0 || current.readiness != readiness) return
            val feedback = current.feedback
            if (feedback != null) {
                feedback.play(pcm, false, SystemClock.elapsedRealtime())
            } else if (current.numberBank != null) {
                val probe = current.number
                val mic = probe?.microphone
                if (probe == null || (mic == null && !probe.listening(SystemClock.elapsedRealtime()))) {
                    pcm.fill(0)
                } else (if (mic != null) mic.capture(pcm, SystemClock.elapsedRealtime()) else probe.capture(pcm))?.let { reply ->
                    PersianDigits.recognize(context.applicationContext, reply, {
                        stream === current && current.number === probe && current.activeReadiness == readiness
                    }) { value, available ->
                        events.onNumberSpoken(current.attempt, readiness, probe, value, available)
                    }
                }
            }
            val recording = recordsCallAudio(current.recordable, recordingTap?.callId, current.callId)
            // Leaving raw 10 ms mode discards any unmatched raw half-frame.
            current.recordingHalves.onRawMode(raw)
            if (raw) {
                current.capturedHalves.clear()
                current.downlink.reset()
                // Do not allocate half-pair copies unless a live recording tap owns this call.
                if (recording) recordingFrame = current.recordingHalves.push(pcm)
                listOf(pcm)
            } else {
                val frame = if (current.lanPcm) current.capturedHalves.collect(pcm) ?: return else pcm
                if (recording) recordingFrame = frame
                current.capturedDownlinkFrames++
                val frames = runCatching { current.encoder?.encode(frame) }.getOrNull() ?: return
                current.encodedDownlinkFrames += frames.size
                current.downlink.pack(frames)
            }
        }
        recordingFrame?.let { frame ->
            recordingTap?.takeIf { it.callId == current.callId }?.sink?.downlink(frame)
        }
        for (packet in packets) {
            val sealed = synchronized(current.seal) { current.seal.seal(packet) }
            events.onAudioPacket(current.attempt, readiness, sealed, raw)
        }
    }

    private fun decode(current: Stream, readiness: Int, payload: ByteArray, receivedAt: Long, number: Long, raw: Boolean,
                       mic: PezhvakMic?) {
        if (current.activeReadiness != readiness) return
        val frames = synchronized(current) {
            if (!current.open || current.activeReadiness != readiness || current.uplinkExpired(receivedAt)) return
            if (raw) {
                current.decodedUplink.clear()
                listOfNotNull(current.receivedHalves.collect(payload, number))
            } else {
                current.receivedHalves.clear()
                val pcm = runCatching { current.decoder?.decode(payload) }.getOrNull() ?: return
                // MediaCodec can drain several buffers at once, but the helper queues 20 ms frames.
                current.decodedUplink.append(pcm, receivedAt, SystemClock.elapsedRealtime())
            }
        }
        if (frames.isEmpty()) return
        if (recordsCallAudio(current.recordable, recordingTap?.callId, current.callId)) {
            recordingTap?.takeIf { it.callId == current.callId }?.sink?.let { sink ->
                for (frame in frames) sink.uplink(frame)
            }
        }
        val output = link?.output ?: return
        synchronized(output) {
            if (mic != null && (current.number?.microphone !== mic || !mic.transmitting(SystemClock.elapsedRealtime()))) return
            if (stream === current && current.activeReadiness == readiness && !current.uplinkExpired(receivedAt)) {
                val type = if (raw) AudioBridge.WIFI_UPLINK_PCM else AudioBridge.PCM
                runCatching {
                    for (pcm in frames) {
                        AudioBridge.write(output, type, AudioBridge.tagged(readiness, pcm))
                        mic?.sent(pcm, SystemClock.elapsedRealtime())
                    }
                    current.lastDecodedAt = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    private fun Stream.uplinkExpired(receivedAt: Long): Boolean {
        if (SystemClock.elapsedRealtime() - receivedAt < AudioBridge.LIVE_QUEUE_MS) return false
        expiredUplink.incrementAndGet()
        return true
    }

    private fun endStream(reason: String?, routeFailed: Boolean = false, restoreHandset: Boolean = false) {
        val current = stream
        stream = null
        if (current != null || restoreHandset) link?.let {
            val payload = if (restoreHandset) byteArrayOf(AudioBridge.RESTORE_HANDSET) else ByteArray(0)
            runCatching { AudioBridge.write(it.output, AudioBridge.STOP, payload) }
        }
        if (current == null) return
        synchronized(current) {
            current.open = false
            current.number?.discard()
            if (current.capturedDownlinkFrames > 0) {
                android.util.Log.i("EzcallRelay", "Downlink codec attempt=${current.attempt}: " +
                    "input=${current.capturedDownlinkFrames} encoded=${current.encodedDownlinkFrames}")
            }
            current.encoder?.release()
            current.decoder?.release()
            current.encoder = null
            current.decoder = null
        }
        ConnectionJournal.record(context, ConnectionJournal.Code.AUDIO_INPUT,
            "attempt=${current.attempt}, packets_received=${current.receivedUplink.get()}, expired_before_helper=${current.expiredUplink.get()}")
        events.onAudioStopped(current.attempt, reason, routeFailed,
            "Call uplink RX: ${current.uplink.report(20)}, expired before helper=${current.expiredUplink.get()}")
    }

    private fun drop(current: Link) {
        runCatching { current.socket.close() }
        if (link === current) {
            link = null
            endStream("Call audio stopped on Android.")
            setStatus(Status.NONE)
        }
    }

    private fun setStatus(next: Status) {
        if (status == next) return
        status = next
        events.onAudioStatus(next)
    }

    private fun post(task: () -> Unit) {
        try {
            control.execute(task)
        } catch (_: RejectedExecutionException) {
        }
    }

    class Link(val socket: Socket, val input: DataInputStream, val output: DataOutputStream, val status: Status,
               val networkControl: Boolean, val radioTools: Boolean)

    // Starting, finding and authenticating the shell-user component.
    object Setup {
        private const val PREFS = "call_audio"
        private const val USB_WINDOW_MS = 120_000L
        private const val STARTUP_MS = 7_000L
        private val usb = UsbAudioAuthorization(SystemClock::elapsedRealtime)

        // A previous network-only root grant is not consent to relay calls.
        private fun enabledKey(method: Method?) = when {
            android12Audio() && method == Method.ROOT -> "direct_root_audio"
            legacyRecorderSdk() -> "recorder_call_audio"
            else -> "enabled"
        }

        fun enabled(context: Context) = prefs(context).getBoolean(enabledKey(method(context)), false)

        /** Keeps the SIM call in Telecom's normal mode, for phones whose audio hardware drops the receiver's voice
         * in call redirect mode. Applies from the next call. */
        fun normalCallMode(context: Context) = prefs(context).getBoolean("normal_call_mode", false)

        fun setNormalCallMode(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean("normal_call_mode", enabled).apply()
        }

        fun mediaPreference(context: Context, calibrated: Boolean = false): CallMediaPreference {
            val saved = prefs(context).getString("call_media", null)
            return SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
                .defaultMedia(CallMediaPreference.entries.firstOrNull { it.name == saved }, calibrated)
        }

        fun setMediaPreference(context: Context, preference: CallMediaPreference) {
            prefs(context).edit().putString("call_media", preference.name).apply()
        }

        enum class Method {
            ROOT, SHIZUKU, WIRELESS, USB;

            companion object {
                fun restore(saved: String?, legacyShizuku: Boolean): Method? =
                    entries.firstOrNull { it.name == saved } ?: SHIZUKU.takeIf { saved == null && legacyShizuku }
            }
        }

        fun method(context: Context): Method? = prefs(context).let {
            Method.restore(it.getString("method", null), it.getBoolean("shizuku", false))
        }

        private fun rememberMethod(context: Context, method: Method, enableAudio: Boolean) {
            prefs(context).edit().putString("method", method.name).remove("shizuku").apply {
                if (legacyRecorderSdk()) {
                    remove("direct_root_audio")
                    remove("recorder_call_audio")
                }
                if (enableAudio) putBoolean(enabledKey(method), true)
            }.apply()
        }

        private fun su() = if (HanoferAudio.matchesDevice()) "/sbin/su"
            else listOf("/system/bin/su", "/system/xbin/su", "/system_ext/bin/su", "/sbin/su")
                .firstOrNull { File(it).let { file -> file.isFile && file.canExecute() } }

        // Detection never runs su. The launcher checks the granted UID again.
        private val availableRoot by lazy { su() != null }
        fun offersRoot() = availableRoot

        // Invoked only by the local SMS confirmation, independently of call audio setup.
        fun grantSmsWrite(context: Context) {
            val command = SenderSmsInbox.deleteAccessCommand(context.packageName, Process.myUid())
            runLauncher(su() ?: throw ComponentNotReady(),
                "export PATH=/system/bin; [ \"\$(id -u)\" = 0 ] || exit 1; $command", 45)
        }

        fun disable(context: Context) {
            prefs(context).edit().putBoolean(enabledKey(method(context)), false).apply()
        }

        fun requestUsb() = usb.begin(USB_WINDOW_MS)

        fun cancelUsb(request: UsbAudioAuthorization.Request) = usb.cancel(request)

        @Synchronized
        fun claimUsb(context: Context, uid: Int): String? {
            if (!usb.claim(uid)) return null
            reuseOrStop(context, Method.USB)?.let {
                it.socket.close()
                return "true\n"
            }
            val (port, token) = credentials(context)
            return launchCommand(context.applicationInfo.sourceDir, port, token) + "\n"
        }

        fun awaitUsb(context: Context, request: UsbAudioAuthorization.Request, enableAudio: Boolean): Status {
            try {
                while (usb.isPending(request, STARTUP_MS)) {
                    if (request.claimedAt != null) {
                        open(context)?.let { link ->
                            runCatching { link.socket.close() }
                            rememberMethod(context, Method.USB, enableAudio)
                            return link.status
                        }
                    }
                    Thread.sleep(250)
                }
                throw ComponentNotReady()
            } finally {
                usb.cancel(request)
            }
        }

        /** Starts or restarts the component for the setup screen and reports what this phone allows. */
        @Synchronized
        fun start(context: Context, connectPort: Int?, method: Method, enableAudio: Boolean,
                  onRootGranted: (() -> Unit)? = null): Status {
            return launch(context, connectPort, method, interactive = true, onRootGranted = onRootGranted).let {
                it.socket.use { _ ->
                    rememberMethod(context, method, enableAudio)
                    it.status
                }
            }
        }

        /** Starts the component using the selected method and waits for its authenticated response. */
        @Synchronized
        fun launch(context: Context): Link {
            val selected = method(context) ?: Method.WIRELESS
            if (selected == Method.USB) return open(context) ?: throw ComponentNotReady()
            return launch(context, null, selected)
        }

        private fun launch(context: Context, connectPort: Int?, method: Method, interactive: Boolean = false,
                           onRootGranted: (() -> Unit)? = null): Link {
            if (method != Method.WIRELESS) return startComponent(context, connectPort, method, interactive, onRootGranted)
            return try {
                startComponent(context, connectPort, method, interactive, onRootGranted).also {
                    AudioSetupDiagnostics.wirelessAttempt(context, null)
                }
            } catch (error: Exception) {
                AudioSetupDiagnostics.wirelessAttempt(context, error)
                throw error
            }
        }

        private fun startComponent(context: Context, connectPort: Int?, method: Method, interactive: Boolean,
                                   onRootGranted: (() -> Unit)?): Link {
            if (usb.hasRequest(STARTUP_MS)) {
                if (!interactive) open(context)?.let { return it }
                throw ComponentNotReady()
            }
            reuseOrStop(context, method, restart = interactive && method == Method.SHIZUKU,
                connectPort = connectPort)?.let { return it }
            val port = credentials(context).first
            val token = ByteArray(32).also(SecureRandom()::nextBytes)
            val apk = context.applicationInfo.sourceDir
            when (method) {
                Method.ROOT -> runLauncher(
                    su() ?: throw ComponentNotReady(), rootLaunchCommand(apk, port, token),
                    if (interactive) 45 else 5, onRootGranted
                )
                Method.SHIZUKU -> ShizukuAudioLauncher.launch(context, port, token, interactive)
                Method.WIRELESS -> {
                    if (connectPort == null && LocalAdb.wirelessEnabled(context) == false)
                        throw LocalAdb.WirelessDisabled()
                    LocalAdb.shell(context, launchCommand(apk, port, token), connectPort)
                }
                Method.USB -> error("USB requires external setup")
            }
            // Keep the previous token if the launcher rejects the request.
            check(prefs(context).edit().putString("token", hex(token)).commit())
            repeat(24) {
                Thread.sleep(250)
                open(context)?.let { return it }
            }
            throw ComponentNotReady()
        }

        private fun reuseOrStop(context: Context, requested: Method, restart: Boolean = false,
                                connectPort: Int? = null): Link? {
            val current = open(context) ?: return null
            if (connectPort != null) {
                try {
                    LocalAdb.verifyPort(context, connectPort)
                } catch (error: Exception) {
                    runCatching { current.socket.close() }
                    throw error
                }
            }
            if (!restart && (method(context) ?: Method.WIRELESS) == requested) return current
            current.socket.use {
                it.soTimeout = STARTUP_MS.toInt()
                AudioBridge.write(current.output, AudioBridge.SHUTDOWN)
                if (current.input.read() != -1) throw ComponentNotReady()
            }
            return null
        }

        private const val ROOT_GRANTED = "ezcall-root-granted"

        internal fun runLauncher(executable: String, command: String, timeoutSeconds: Long, onRootGranted: (() -> Unit)? = null) {
            val launcher = ProcessBuilder(executable, "-c", command).redirectError(File("/dev/null")).apply {
                if (onRootGranted == null) redirectOutput(File("/dev/null"))
            }.start()
            if (onRootGranted != null) thread(name = "ezcall-root-permission", isDaemon = true) {
                runCatching {
                    launcher.inputStream.bufferedReader().useLines { lines ->
                        if (lines.any { it == ROOT_GRANTED }) onRootGranted()
                    }
                }
            }
            try {
                if (!launcher.waitFor(timeoutSeconds, TimeUnit.SECONDS) || launcher.exitValue() != 0) {
                    throw ComponentNotReady()
                }
            } finally {
                launcher.destroyForcibly()
            }
        }

        internal fun rootLaunchCommand(apk: String, port: Int, token: ByteArray): String {
            require(apk.matches(Regex("/data/app/(?:~~[A-Za-z0-9_=+-]+/)?app\\.ezcall\\.android-[A-Za-z0-9_=+-]+/base\\.apk")))
            return "export PATH=/system/bin; [ \"\$(id -u)\" = 0 ] || exit 1; echo $ROOT_GRANTED; " +
                launchCommand(apk, port, token, root = true)
        }

        internal fun launchCommand(apk: String, port: Int, token: ByteArray): String {
            return launchCommand(apk, port, token, root = false)
        }

        private fun launchCommand(apk: String, port: Int, token: ByteArray, root: Boolean): String {
            require(port in 20_000..59_999 && token.size == 32)
            require(apk.matches(Regex("[A-Za-z0-9/._=~+-]+")))
            val name = CallAudioServer.PROCESS_NAME
            // Give app_process time to detach before the launcher shell exits.
            val cleanup = if (root) "" else "pkill -x $name; "
            val log = if (root) "/dev/null" else "/data/local/tmp/$name.log"
            return "trap '' HUP; ${cleanup}${CallAudioServer.TOKEN_ENV}=${hex(token)} CLASSPATH='$apk' " +
                "setsid app_process /system/bin --nice-name=$name ${CallAudioServer::class.java.name} $port " +
                "</dev/null >$log 2>&1 & sleep 0.4"
        }

        class ComponentNotReady : IOException("The call audio component didn't start")

        /** Opens an authenticated loopback link, or returns null when no current component is running. */
        fun open(context: Context): Link? {
            val (port, token) = credentials(context)
            val socket = Socket()
            return try {
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500)
                socket.tcpNoDelay = true
                socket.soTimeout = 3_000
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val client = AudioBridge.nonce()
                AudioBridge.write(output, AudioBridge.HELLO, byteArrayOf(AudioBridge.VERSION.toByte()) + client)
                val (type, hello) = AudioBridge.read(input)
                check(type == AudioBridge.SERVER_HELLO && hello.size == 50)
                val server = hello.copyOfRange(2, 18)
                check(AudioBridge.matches(AudioBridge.serverProof(token, client, server), hello.copyOfRange(18, 50)))
                AudioBridge.write(output, AudioBridge.AUTH, AudioBridge.clientProof(token, client, server))
                if (hello[0].toInt() != AudioBridge.VERSION) {
                    // An older component from a previous app version. Relaunching replaces it.
                    AudioBridge.write(output, AudioBridge.SHUTDOWN)
                    socket.close()
                    return null
                }
                socket.soTimeout = 0
                val status = if (hello[1].toInt() and AudioBridge.CAN_INJECT != 0) Status.TWO_WAY else Status.LISTEN
                val flags = hello[1].toInt()
                Link(socket, input, output, status, flags and AudioBridge.CAN_CONTROL_NETWORK != 0,
                    flags and AudioBridge.CAN_CONTROL_RADIO != 0)
            } catch (_: Exception) {
                runCatching { socket.close() }
                null
            }
        }

        /** Reads the running component's device details and recent log, or null when it isn't running. */
        fun diagnostics(context: Context): String? {
            val current = open(context) ?: return null
            return current.socket.use { socket ->
                runCatching {
                    socket.soTimeout = 3_000
                    AudioBridge.write(current.output, AudioBridge.DIAGNOSE)
                    var text: String? = null
                    while (text == null) {
                        val (type, payload) = AudioBridge.read(current.input)
                        if (type == AudioBridge.DIAGNOSTICS) text = String(payload, Charsets.UTF_8)
                    }
                    text
                }.getOrNull()
            }
        }

        fun awaitCellularAnswer(context: Context): Boolean {
            try {
                var opened: Link? = null
                repeat(8) {
                    if (opened == null && !Thread.currentThread().isInterrupted) {
                        opened = open(context)
                        if (opened == null) Thread.sleep(250)
                    }
                }
                val current = opened ?: return false
                return current.socket.use { socket ->
                    socket.soTimeout = 2_000
                    var unavailableReads = 0
                    while (!Thread.currentThread().isInterrupted) {
                        AudioBridge.write(current.output, AudioBridge.CALL_PROGRESS)
                        val (type, payload) = AudioBridge.read(current.input)
                        if (type != AudioBridge.CALL_PROGRESS) return@use false
                        when (payload.singleOrNull()?.toInt()) {
                            CellularCallProgress.ANSWERED.wire -> return@use true
                            CellularCallProgress.WAITING.wire -> unavailableReads = 0
                            else -> if (++unavailableReads == 4) return@use false
                        }
                        Thread.sleep(250)
                    }
                    false
                }
            } catch (_: IOException) {
                return false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }

        @Synchronized
        private fun credentials(context: Context): Pair<Int, ByteArray> {
            val preferences = prefs(context)
            var port = preferences.getInt("port", 0)
            var token = preferences.getString("token", null)?.let(CallAudioServer::decodeHex)
            if (port !in 20_000..59_999 || token?.size != 32) {
                val random = SecureRandom()
                port = 20_000 + random.nextInt(40_000)
                token = ByteArray(32).also(random::nextBytes)
                check(preferences.edit().putInt("port", port).putString("token", hex(token)).commit())
            }
            return port to token
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        private fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it) }
    }
}
