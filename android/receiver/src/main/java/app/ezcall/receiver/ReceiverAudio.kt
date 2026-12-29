package app.ezcall.receiver

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.ezcall.android.NativeCallOpus
import app.ezcall.android.Opus
import app.ezcall.android.LanPcm
import app.ezcall.android.PcmLevel
import app.ezcall.android.PcmCaptureClock
import java.util.concurrent.Future
import kotlin.concurrent.thread

internal class MicrophoneMute {
    class State(val muted: Boolean)

    @Volatile var state = State(false)
        private set

    fun setMuted(muted: Boolean) {
        if (state.muted != muted) state = State(muted)
    }

    fun accepts(capture: State) = !capture.muted && state === capture
}

internal class MicrophoneInterruption {
    private var deadline: Long? = null

    fun waiting(silenced: Boolean, now: Long, onInterrupted: () -> Unit): Boolean {
        val until = deadline
        check(until == null || now < until) { "Microphone silenced by Android" }
        if (!silenced) {
            deadline = null
            return false
        }
        if (until == null) {
            deadline = now + 5_000
            onInterrupted()
        }
        return true
    }
}

internal class AudioDeviceLost(message: String) : IllegalStateException(message)

/**
 * Counts real decoded frames separately from bounded synthetic PCM continuation frames.
 * Android's platform decoder exposes no packet-loss concealment here, so missing frames
 * are filled by SpeechConcealment.gap() and both concealed/repaired count those synthetic
 * gap frames (at most two consecutive frames per gap until real decoded audio resets them).
 */
internal class PlaybackCounters(private val maxConsecutiveConceal: Int = AdaptiveSpeechPlayback.MAX_GAP) {
    var decoded = 0
        private set
    var concealed = 0
        private set
    var empty = 0
        private set
    var repaired = 0
        private set
    private var consecutiveConceal = 0

    fun decodedFrame() {
        decoded++
        consecutiveConceal = 0
    }

    fun failedDecode() {
        empty++
    }

    fun concealedFrame() {
        if (consecutiveConceal < maxConsecutiveConceal) {
            concealed++
            repaired++
        }
        consecutiveConceal++
    }

    fun summary(samples: Long) =
        "Live AudioTrack: decoded=$decoded concealed=$concealed empty=$empty repaired=$repaired samples=$samples"
}

// A healthy interval gives a later, unrelated route change its own repair budget.
internal class DeviceRepairs(private val limit: Int = 2) {
    private var failures = 0
    private var last: Long? = null
    fun reserve(now: Long): Boolean {
        if (last?.let { now - it >= 60_000L } == true) failures = 0
        last = now
        if (failures >= limit) return false
        failures++
        return true
    }
}

// A route switch may invalidate just one Android audio handle. Reopen it without replacing the call session.
internal fun runAudioDevice(active: () -> Boolean, wait: () -> Unit, run: () -> Unit) {
    val repairs = DeviceRepairs()
    while (active()) {
        try {
            run()
            return
        } catch (error: AudioDeviceLost) {
            if (!active()) return
            if (!repairs.reserve(System.nanoTime() / 1_000_000L)) throw error
            wait()
        }
    }
}

@SuppressLint("MissingPermission") // The service enables microphone capture only after a visible, granted request.
internal class ReceiverAudio(
    private val routing: Future<*>,
    private val onPlaying: () -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onTestDetail: ((String) -> Unit)? = null,
    private val onCalibrationSpeech: (() -> Unit)? = null,
    paired: Boolean = false,
    private val directOpus: Boolean = false
) {
    private val live = AdaptiveSpeechPlayback(paired)
    private val devices = Any()
    private var playbackDevice: AudioTrack? = null
    private var recordingDevice: AudioRecord? = null
    @Volatile private var running = true
    val microphoneMute = MicrophoneMute()

    init {
        thread(name = "ezcall-playback") {
            runCatching { runAudioDevice({ running }, {
                live.clear()
                onTestDetail?.invoke("Reopening playback after device loss")
                Thread.sleep(100)
            }, ::play) }
                .onFailure { if (running) onError(it) }
        }
    }

    fun startMicrophone(payloadLimit: Int, sendRaw: ((ByteArray, Long, MicrophoneMute.State) -> Boolean)?,
                        send: (ByteArray, Long, MicrophoneMute.State) -> Boolean, onRecording: () -> Unit,
                        onInterrupted: () -> Unit, onError: (Throwable) -> Unit) {
        thread(name = "ezcall-microphone") {
            runCatching {
                runAudioDevice({ running }, { Thread.sleep(100) }) {
                    record(payloadLimit, sendRaw, send, onRecording, onInterrupted)
                }
            }.onFailure { if (running) onError(it) }
        }
    }

    fun offer(bytes: ByteArray, sequence: Long?, receivedAt: Long, raw: Boolean = false): Boolean =
        live.offer(bytes, sequence, receivedAt, raw)

    fun close() {
        synchronized(devices) {
            if (!running) return
            running = false
            runCatching { playbackDevice?.pause() }
            runCatching { recordingDevice?.stop() }
        }
        live.clear()
    }

    fun discardPlayback() { live.clear() }

    fun playbackSummary() = live.report()

    private fun play() {
        routing.get()
        if (!running) return
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val format = AudioFormat.Builder().setSampleRate(Opus.SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(Opus.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val sink = AudioTrack.Builder().setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        ).setAudioFormat(format).setBufferSizeInBytes(maxOf(minimum, Opus.FRAME_BYTES * 3)).build()
        try {
            val nativeDecoder = NativeCallOpus.Decoder.openOrNull()
            val decoder: Opus.CallDecoder = nativeDecoder ?: Opus.Decoder()
            try {
                val startThreshold = if (Build.VERSION.SDK_INT >= 31) {
                    sink.setStartThresholdInFrames(minOf(sink.bufferSizeInFrames, Opus.FRAME_SAMPLES))
                } else sink.bufferSizeInFrames
                synchronized(devices) {
                    if (!running) return
                    sink.play()
                    if (sink.playState != AudioTrack.PLAYSTATE_PLAYING) throw AudioDeviceLost("Playback did not start")
                    playbackDevice = sink
                }
                onTestDetail?.invoke("AudioTrack: rate=${sink.sampleRate} Hz buffer=${sink.bufferSizeInFrames} frames threshold=$startThreshold frames")
                val codec = if (nativeDecoder != null) "libopus" else "system"
                Log.i("EzcallReceiver", "Downlink codec: $codec (negotiated=$directOpus)")
                onTestDetail?.invoke("Downlink codec: $codec")
                onPlaying()
                playLive(sink, decoder, live, startThreshold)
            } finally {
                decoder.release()
            }
        } finally {
            if (onTestDetail != null) {
                val underruns = runCatching { sink.underrunCount }.getOrDefault(-1)
                onTestDetail.invoke("AudioTrack totals: underruns=$underruns")
            }
            synchronized(devices) {
                playbackDevice = null
                sink.release()
            }
        }
    }

    private fun playLive(sink: AudioTrack, decoder: Opus.CallDecoder, buffer: AdaptiveSpeechPlayback, startThreshold: Int) {
        val concealment = SpeechConcealment()
        var writtenSamples = 0L
        var headAdvancedAt = SystemClock.elapsedRealtime()
        var previousHead = 0L
        val reprime = DeviceRepairs(limit = 1)
        val nativeReserve = maxOf(Opus.FRAME_SAMPLES, startThreshold - 1)
        val counters = PlaybackCounters()
        val repaired = ByteArray(Opus.FRAME_BYTES)
        var previousRaw = false
        var nextCalibrationReport = 0L
        var speechEnd: Long? = null
        var nextReport = headAdvancedAt + 3000
        var peakRms = 0.0
        try {
            while (running) {
                val head = sink.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                val now = SystemClock.elapsedRealtime()
                if (BuildConfig.HANOFER_TEST && now >= nextReport) {
                    Log.i("EzcallReceiver", "Playback: device=${sink.routedDevice?.type} decoded=${counters.decoded} empty=${counters.empty} head=$head peakRms=${peakRms.toInt()} underruns=${sink.underrunCount}")
                    nextReport = now + 3000
                    peakRms = 0.0
                }
                if (speechEnd?.let { head >= it } == true) {
                    speechEnd = null
                    nextCalibrationReport = now + 1_000
                    onCalibrationSpeech?.invoke()
                }
                if (head != previousHead) {
                    previousHead = head
                    headAdvancedAt = now
                }
                // Pull from the Bluetooth queue close to the playout deadline, using the device's audio clock.
                val pending = (writtenSamples - head) and 0xFFFF_FFFFL
                if (pending > nativeReserve) {
                    if (now - headAdvancedAt >= 500) {
                        if (!reprime.reserve(now)) throw AudioDeviceLost("Playback head remained stalled")
                        sink.pause()
                        sink.flush()
                        buffer.clear()
                        concealment.reset()
                        writtenSamples = 0
                        speechEnd = null
                        previousHead = 0
                        headAdvancedAt = now
                        sink.play()
                        Log.i("EzcallReceiver", "Re-priming stalled call playback")
                        continue
                    }
                    val wait = (pending - nativeReserve) * 1_000 / Opus.SAMPLE_RATE
                    Thread.sleep(wait.coerceIn(2, 8))
                    continue
                }
                var decodedAudio = false
                val pcm = when (val tick = buffer.next(atDeadline = pending <= Opus.FRAME_SAMPLES / 4, now = now)) {
                    is SpeechTick.Frame -> {
                        if (tick.raw != previousRaw) concealment.reset()
                        previousRaw = tick.raw
                        val real = if (tick.raw) tick.bytes else decoder.decode(tick.bytes, outputWaitUs = 6_000)
                        if (real == null || real.isEmpty()) {
                            counters.failedDecode()
                            concealment.gap()?.also { counters.concealedFrame() }
                        } else {
                            counters.decodedFrame()
                            if (!tick.raw && onCalibrationSpeech == null && pending >= Opus.FRAME_SAMPLES / 2 &&
                                buffer.trimQuiet(real, now)) {
                                concealment.trimmed()
                                continue
                            }
                            decodedAudio = true
                            concealment.audio(real)
                        }
                    }
                    SpeechTick.Missing -> {
                        val recovered = !previousRaw && (
                            buffer.fecPacket()?.let { decoder.decodeInto(it, repaired, fec = true) } == true ||
                                decoder.concealInto(repaired))
                        val replacement = if (recovered) concealment.audio(repaired) else concealment.gap()
                        replacement?.also { counters.concealedFrame() }
                    }
                    SpeechTick.Waiting -> {
                        Thread.sleep(3)
                        continue
                    }
                    null -> {
                        concealment.reset()
                        headAdvancedAt = now
                        Thread.sleep(4)
                        continue
                    }
                } ?: continue
                var offset = 0
                val writeDeadline = SystemClock.elapsedRealtime() + PcmCaptureClock.MAX_DELAY_MS
                while (running && offset < pcm.size) {
                    val count = sink.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    if (count == AudioTrack.ERROR_DEAD_OBJECT || count == AudioTrack.ERROR_INVALID_OPERATION)
                        throw AudioDeviceLost("Playback route disconnected")
                    check(count >= 0) { "Call playback write failed ($count)" }
                    if (count == 0) {
                        if (SystemClock.elapsedRealtime() >= writeDeadline) throw AudioDeviceLost("Playback route stalled")
                        Thread.sleep(3)
                    }
                    offset += count
                }
                writtenSamples += offset / 2
                if (BuildConfig.HANOFER_TEST && decodedAudio) peakRms = maxOf(peakRms, PcmLevel.read(pcm).rms.toDouble())
                if (onCalibrationSpeech != null && decodedAudio && offset == pcm.size &&
                    speechEnd == null && now >= nextCalibrationReport && PcmLevel.read(pcm).rms >= 240) {
                    speechEnd = writtenSamples
                }
            }
        } finally {
            onTestDetail?.invoke(counters.summary(writtenSamples))
        }
    }

    private fun record(payloadLimit: Int, sendRaw: ((ByteArray, Long, MicrophoneMute.State) -> Boolean)?,
                       send: (ByteArray, Long, MicrophoneMute.State) -> Boolean, onRecording: () -> Unit,
                       onInterrupted: () -> Unit) {
        routing.get()
        if (!running) return
        var capture = microphoneMute.state
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val buffer = ByteArray(if (sendRaw == null) Opus.FRAME_BYTES else LanPcm.FRAME_BYTES)
        val halves = LanPcm.Pair()
        val minimum = AudioRecord.getMinBufferSize(Opus.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, Opus.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, buffer.size * 3))
        var recordedFrames = 0
        var encodedPackets = 0
        var rejectedPackets = 0
        val interruption = MicrophoneInterruption()
        var encoder: Opus.CallEncoder? = null
        fun newEncoder(): Opus.CallEncoder =
            NativeCallOpus.openEncoderOrNull(payloadLimit) ?: Opus.Encoder(payloadLimit)
        fun discardCapturedAudio() {
            halves.clear()
            val previous = encoder
            encoder = null
            previous?.release()
        }
        try {
            encoder = newEncoder()
            try {
                synchronized(devices) {
                    if (!running) return
                    source.startRecording()
                    check(source.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    recordingDevice = source
                }
                onTestDetail?.invoke("AudioRecord: rate=${source.sampleRate} Hz buffer=${source.bufferSizeInFrames} frames")
                var recording = false
                var filled = 0
                var framesUntilCheck = 0
                var silenced = false
                var restartedStaleCapture = false
                var lastFrameAt = SystemClock.elapsedRealtime()
                var captureClock = PcmCaptureClock()
                fun restartCapture(): Boolean {
                    synchronized(devices) {
                        if (!running) return false
                        source.stop()
                        source.startRecording()
                        check(source.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    }
                    filled = 0
                    captureClock = PcmCaptureClock()
                    framesUntilCheck = 0
                    lastFrameAt = SystemClock.elapsedRealtime()
                    return true
                }
                while (running) {
                    val current = microphoneMute.state
                    if (current !== capture) {
                        discardCapturedAudio()
                        // Restart after unmute to discard unread samples in Android's capture buffer.
                        if (!current.muted && !restartCapture()) return
                        capture = current
                    }
                    val length = source.read(buffer, filled, buffer.size - filled, AudioRecord.READ_BLOCKING)
                    if (length <= 0) onTestDetail?.invoke("AudioRecord read failed: code=$length")
                    if (length == AudioRecord.ERROR_DEAD_OBJECT || length == AudioRecord.ERROR_INVALID_OPERATION)
                        throw AudioDeviceLost("Microphone route disconnected")
                    check(length > 0) { "Microphone read failed ($length)" }
                    filled += length
                    if (!running || filled != buffer.size) continue
                    val capturedAt = captureClock.read(source, filled)
                    filled = 0
                    val frameAt = SystemClock.elapsedRealtime()
                    val gap = frameAt - lastFrameAt
                    if (recording && gap >= 60) {
                        val detail = "Microphone capture gap: ${gap}ms"
                        onTestDetail?.invoke(detail)
                        if (gap >= 150) Log.d("EzcallReceiver", detail)
                    }
                    lastFrameAt = frameAt
                    if (framesUntilCheck == 0) {
                        source.activeRecordingConfiguration?.let { silenced = it.isClientSilenced }
                        framesUntilCheck = if (silenced) 5 else 15
                    }
                    framesUntilCheck--
                    // Keep the recorder open so Android can restore its access during a short interruption.
                    if (interruption.waiting(silenced, frameAt) {
                        onTestDetail?.invoke("AudioRecord was silenced by Android")
                        recording = false
                        discardCapturedAudio()
                        onInterrupted()
                    }) continue
                    if (captureClock.isStale(capturedAt, frameAt)) {
                        halves.clear()
                        if (captureClock.isStalled(frameAt)) {
                            check(!restartedStaleCapture) { "Microphone capture is still delayed after reopening" }
                            restartedStaleCapture = true
                            discardCapturedAudio()
                            if (!restartCapture()) return
                            Log.i("EzcallReceiver", "Reopened delayed microphone capture")
                        }
                        continue
                    }
                    restartedStaleCapture = false
                    if (!recording) {
                        recording = true
                        onTestDetail?.invoke("AudioRecord first read: routed device type=${source.routedDevice?.type ?: "unknown"}")
                        onRecording()
                    }
                    if (!microphoneMute.accepts(capture)) continue
                    recordedFrames++
                    if (sendRaw?.invoke(buffer, capturedAt, capture) == true) {
                        halves.clear()
                        continue
                    }
                    val frame = if (sendRaw == null) buffer else halves.collect(buffer) ?: continue
                    val codec = encoder ?: newEncoder().also { encoder = it }
                    val packets = codec.encode(frame)
                    encodedPackets += packets.size
                    packets.forEach { if (!send(it, capturedAt, capture)) rejectedPackets++ }
                }
            } finally {
                discardCapturedAudio()
            }
        } finally {
            onTestDetail?.invoke("AudioRecord totals: recordedFrames=$recordedFrames encodedPackets=$encodedPackets rejectedPackets=$rejectedPackets")
            synchronized(devices) {
                recordingDevice = null
                source.release()
            }
        }
    }
}
