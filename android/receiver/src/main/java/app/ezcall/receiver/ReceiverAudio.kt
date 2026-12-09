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
import app.ezcall.android.AudioTestLog
import app.ezcall.android.NativeCallOpus
import app.ezcall.android.Opus
import app.ezcall.android.LanPcm
import app.ezcall.android.PcmLevel
import app.ezcall.android.PcmCaptureClock
import app.ezcall.android.ReceiverTestStep
import app.ezcall.android.TestSignal
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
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

@SuppressLint("MissingPermission") // The service enables microphone capture only after a visible, granted request.
internal class ReceiverAudio(
    private val routing: Future<*>,
    private val onPlaying: () -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onTestStep: ((ReceiverTestStep) -> Unit)? = null,
    private val onTestDetail: ((String) -> Unit)? = null,
    private val onTestPlayedPacket: ((Long) -> Unit)? = null,
    private val onCalibrationSpeech: (() -> Unit)? = null,
    private val testLog: AudioTestLog? = null,
    private val echoSequence: Long? = null,
    paired: Boolean = false,
    private val directOpus: Boolean = false
) {
    private data class Packet(val bytes: ByteArray, val sequence: Long?)

    // Give the finite test cue room to arrive while Android opens the audio route.
    private val testDownlink = if (echoSequence != null || testLog != null)
        ArrayBlockingQueue<Packet>(if (echoSequence != null) 16 else 5) else null
    private val live = if (testDownlink == null) AdaptiveSpeechPlayback(paired) else null
    private val devices = Any()
    private var playbackDevice: AudioTrack? = null
    private var recordingDevice: AudioRecord? = null
    @Volatile private var running = true
    val microphoneMute = MicrophoneMute()

    init {
        thread(name = "ezcall-playback") { runCatching { play() }.onFailure { if (running) onError(it) } }
    }

    fun startMicrophone(payloadLimit: Int, sendRaw: ((ByteArray, Long, MicrophoneMute.State) -> Boolean)?,
                        send: (ByteArray, Long, MicrophoneMute.State) -> Unit, onRecording: () -> Unit,
                        onInterrupted: () -> Unit, onError: (Throwable) -> Unit) {
        thread(name = "ezcall-microphone") {
            runCatching { record(payloadLimit, sendRaw, send, onRecording, onInterrupted) }
                .onFailure { if (running) onError(it) }
        }
    }

    fun offer(bytes: ByteArray, sequence: Long?, receivedAt: Long, raw: Boolean = false): Boolean {
        live?.let { return it.offer(bytes, sequence, receivedAt, raw) }
        val queue = checkNotNull(testDownlink)
        val packet = Packet(bytes, sequence)
        if (queue.offer(packet)) return false
        val dropped = queue.poll() != null
        queue.offer(packet)
        return dropped
    }

    fun close() {
        synchronized(devices) {
            if (!running) return
            running = false
            runCatching { playbackDevice?.pause() }
            runCatching { recordingDevice?.stop() }
        }
        testDownlink?.clear()
        live?.clear()
    }

    fun discardPlayback() { live?.clear() }

    fun playbackSummary() = live?.report()

    private fun play() {
        routing.get()
        if (!running) return
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val format = AudioFormat.Builder().setSampleRate(Opus.SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(Opus.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val sink = AudioTrack.Builder().setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        ).setAudioFormat(format).setBufferSizeInBytes(maxOf(minimum, Opus.FRAME_BYTES * 3)).build()
        var decodedFrames = 0
        var emptyDecodes = 0
        var writtenFrames = 0
        var playbackPeak = 0
        var silentPlaybackFrames = 0
        val toneSignal = TestSignal()
        val echoSignal = TestSignal()
        var cueEnd = Long.MAX_VALUE
        var echoEnd = Long.MAX_VALUE
        var samplesWritten = 0L
        var usingEchoDecoder = false
        try {
            val nativeDecoder = if (live != null && directOpus) NativeCallOpus.Decoder.openOrNull() else null
            var decoder: Opus.CallDecoder? = nativeDecoder ?: Opus.Decoder()
            try {
                val startFrames = if (live == null) 3 else 1
                val startThreshold = if (Build.VERSION.SDK_INT >= 31) {
                    sink.setStartThresholdInFrames(minOf(sink.bufferSizeInFrames, Opus.FRAME_SAMPLES * startFrames))
                } else sink.bufferSizeInFrames
                synchronized(devices) {
                    if (!running) return
                    sink.play()
                    check(sink.playState == AudioTrack.PLAYSTATE_PLAYING)
                    playbackDevice = sink
                }
                onTestDetail?.invoke("AudioTrack: rate=${sink.sampleRate} Hz buffer=${sink.bufferSizeInFrames} frames threshold=$startThreshold frames")
                val codec = if (nativeDecoder != null) "libopus" else "system"
                Log.i("EzcallReceiver", "Downlink codec: $codec")
                onTestDetail?.invoke("Downlink codec: $codec")
                onPlaying()
                if (live != null) {
                    playLive(sink, checkNotNull(decoder), live, startThreshold)
                    return
                }
                val downlink = checkNotNull(testDownlink)
                var pcmWritten = false
                while (running) {
                    if (testLog != null) {
                        val played = sink.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                        if (played >= cueEnd) {
                            onTestStep?.invoke(ReceiverTestStep.CUE_PLAYED)
                            cueEnd = Long.MAX_VALUE
                        }
                        if (played >= echoEnd) {
                            onTestStep?.invoke(ReceiverTestStep.ECHO_PLAYED)
                            echoEnd = Long.MAX_VALUE
                        }
                    }
                    val packet = downlink.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val isEcho = echoSequence != null && packet.sequence != null && packet.sequence >= echoSequence
                    if (isEcho && !usingEchoDecoder) {
                        // The tones and returned microphone packets come from different Opus encoders.
                        val oldDecoder = decoder
                        decoder = null
                        oldDecoder?.release()
                        decoder = Opus.Decoder()
                        usingEchoDecoder = true
                    }
                    val pcm = try {
                        checkNotNull(decoder).decode(packet.bytes)
                    } catch (error: Exception) {
                        onTestStep?.invoke(ReceiverTestStep.DECODE_REJECTED)
                        throw error
                    }
                    if (pcm == null) {
                        emptyDecodes++
                        continue
                    }
                    decodedFrames++
                    var offset = 0
                    while (running && offset < pcm.size) {
                        val written = sink.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (written <= 0) onTestDetail?.invoke("AudioTrack write failed: code=$written")
                        check(written > 0) { "Call playback write failed ($written)" }
                        offset += written
                    }
                    if (offset == pcm.size) {
                        writtenFrames++
                        if (testLog != null) {
                            val level = PcmLevel.read(pcm)
                            testLog.remoteWaveform.add(level)
                            playbackPeak = maxOf(playbackPeak, level.peak)
                            if (level.peak == 0) silentPlaybackFrames++
                            samplesWritten += pcm.size / 2
                            if (isEcho) {
                                if (echoSignal.observe(level)) echoEnd = samplesWritten
                            } else if (echoSequence != null && toneSignal.observe(level)) cueEnd = samplesWritten
                        }
                        packet.sequence?.let { onTestPlayedPacket?.invoke(it) }
                        if (!pcmWritten && onTestStep != null) {
                            pcmWritten = true
                            onTestDetail?.invoke("AudioTrack first write: routed device type=${sink.routedDevice?.type ?: "unknown"}")
                            onTestStep.invoke(ReceiverTestStep.PCM_WRITTEN)
                        }
                    }
                }
            } finally {
                decoder?.release()
            }
        } finally {
            if (onTestDetail != null) {
                val underruns = runCatching { sink.underrunCount }.getOrDefault(-1)
                if (live == null) {
                    onTestDetail.invoke("AudioTrack totals: decoded=$decodedFrames emptyDecodes=$emptyDecodes PCM writes=$writtenFrames underruns=$underruns silent=$silentPlaybackFrames peak=$playbackPeak/32768")
                } else {
                    onTestDetail.invoke("AudioTrack totals: underruns=$underruns")
                }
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
        val nativeReserve = maxOf(Opus.FRAME_SAMPLES, startThreshold - 1)
        var decoded = 0
        var empty = 0
        var patched = 0
        var previousRaw = false
        var nextCalibrationReport = 0L
        try {
            while (running) {
                val head = sink.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
                val now = SystemClock.elapsedRealtime()
                if (head != previousHead) {
                    previousHead = head
                    headAdvancedAt = now
                }
                // Pull from the Bluetooth queue close to the playout deadline, using the device's audio clock.
                val pending = (writtenSamples - head) and 0xFFFF_FFFFL
                if (pending > nativeReserve) {
                    if (now - headAdvancedAt >= 500) {
                        sink.pause()
                        sink.flush()
                        buffer.clear()
                        concealment.reset()
                        writtenSamples = 0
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
                            empty++
                            concealment.gap()?.also { patched++ }
                        } else {
                            decoded++
                            decodedAudio = true
                            concealment.audio(real)
                        }
                    }
                    SpeechTick.Missing -> concealment.gap()?.also { patched++ }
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
                    check(count >= 0) { "Call playback write failed ($count)" }
                    if (count == 0) {
                        check(SystemClock.elapsedRealtime() < writeDeadline) { "Call playback stopped accepting audio" }
                        Thread.sleep(3)
                    }
                    offset += count
                }
                writtenSamples += offset / 2
                if (onCalibrationSpeech != null && decodedAudio && offset == pcm.size &&
                    now >= nextCalibrationReport && PcmLevel.read(pcm).rms >= 240) {
                    nextCalibrationReport = now + 1_000
                    onCalibrationSpeech()
                }
            }
        } finally {
            onTestDetail?.invoke("Live AudioTrack: decoded=$decoded empty=$empty repaired=$patched samples=$writtenSamples")
        }
    }

    private fun record(payloadLimit: Int, sendRaw: ((ByteArray, Long, MicrophoneMute.State) -> Boolean)?,
                       send: (ByteArray, Long, MicrophoneMute.State) -> Unit, onRecording: () -> Unit,
                       onInterrupted: () -> Unit) {
        routing.get()
        if (!running) return
        var capture = microphoneMute.state
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ByteArray(if (sendRaw == null) Opus.FRAME_BYTES else LanPcm.FRAME_BYTES)
        val halves = LanPcm.Pair()
        val minimum = AudioRecord.getMinBufferSize(Opus.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, Opus.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, buffer.size * 3))
        var recordedFrames = 0
        var encodedPackets = 0
        var microphonePeak = 0
        var silentMicrophoneFrames = 0
        val micSignal = TestSignal()
        val interruption = MicrophoneInterruption()
        var encoder: Opus.Encoder? = null
        fun discardCapturedAudio() {
            halves.clear()
            val previous = encoder
            encoder = null
            previous?.release()
        }
        try {
            encoder = Opus.Encoder(payloadLimit)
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
                    if (testLog != null) {
                        val level = PcmLevel.read(buffer)
                        testLog.localWaveform.add(level)
                        microphonePeak = maxOf(microphonePeak, level.peak)
                        if (level.peak == 0) silentMicrophoneFrames++
                        if (micSignal.observe(level)) onTestStep?.invoke(ReceiverTestStep.MIC_SIGNAL)
                    }
                    if (sendRaw?.invoke(buffer, capturedAt, capture) == true) {
                        halves.clear()
                        continue
                    }
                    val frame = if (sendRaw == null) buffer else halves.collect(buffer) ?: continue
                    val codec = encoder ?: Opus.Encoder(payloadLimit).also { encoder = it }
                    val packets = codec.encode(frame)
                    encodedPackets += packets.size
                    packets.forEach { send(it, capturedAt, capture) }
                }
            } finally {
                discardCapturedAudio()
            }
        } finally {
            val totals = "AudioRecord totals: recordedFrames=$recordedFrames encodedPackets=$encodedPackets"
            onTestDetail?.invoke(if (testLog == null) totals else "$totals silent=$silentMicrophoneFrames peak=$microphonePeak/32768")
            synchronized(devices) {
                recordingDevice = null
                source.release()
            }
        }
    }
}
