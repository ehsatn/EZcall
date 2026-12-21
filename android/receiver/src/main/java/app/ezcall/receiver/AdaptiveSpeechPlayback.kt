package app.ezcall.receiver

import app.ezcall.android.Opus
import app.ezcall.android.LanPcm
import app.ezcall.android.PcmCaptureClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Frame numbers count decoded frames within the active transport format. */
internal sealed interface SpeechTick {
    data class Frame(val bytes: ByteArray, val number: Long, val receivedAt: Long, val raw: Boolean) : SpeechTick
    data object Missing : SpeechTick
    data object Waiting : SpeechTick
}

/** Offers run on the BLE handler. The AudioTrack worker takes one tick when its native queue needs audio. */
internal class AdaptiveSpeechPlayback(paired: Boolean) {
    private val frames = ArrayDeque<SpeechTick.Frame>(RAW_CAPACITY)
    private val opusMinimum = if (paired) 4 else 3
    private var rawMode = false
    private var minimum = opusMinimum
    private var target = minimum
    private var primed = false
    private var nextNumber = 0L
    private var lastOffered = -1L
    private var missing = 0
    private var steady = 0
    private var rebuffered = 0
    private var concealed = 0
    private var late = 0
    private var trimmed = 0
    private var expired = 0

    private val capacity get() = if (rawMode) RAW_CAPACITY else OPUS_CAPACITY
    private val maxTarget get() = if (rawMode) RAW_MAX_TARGET else OPUS_CAPACITY
    private val maxAge get() = if (rawMode) RAW_MAX_AGE_MS else PcmCaptureClock.MAX_DELAY_MS

    @Synchronized
    fun offer(bytes: ByteArray, number: Long?, receivedAt: Long = 0, raw: Boolean = false): Boolean {
        if (raw != rawMode) {
            clear()
            rawMode = raw
            minimum = if (raw) 2 else opusMinimum
            target = minimum
            lastOffered = -1
        }
        val frame = number ?: (lastOffered + 1)
        if (frame <= lastOffered || (primed && frame < nextNumber)) {
            late++
            return true
        }
        lastOffered = frame
        val overflow = frames.size >= capacity
        if (overflow) {
            frames.removeFirst()
            trimmed++
            // Move the playout clock past frames deliberately dropped to keep latency bounded.
            if (primed) nextNumber = maxOf(nextNumber, frames.first.number)
        }
        frames.addLast(SpeechTick.Frame(bytes, frame, receivedAt, raw))
        return overflow
    }

    @Synchronized
    fun next(atDeadline: Boolean = true, now: Long = 0): SpeechTick? {
        while (frames.peekFirst()?.let { now - it.receivedAt >= maxAge } == true) {
            frames.removeFirst()
            expired++
            primed = false
            steady = 0
        }
        val head = frames.peekFirst()
        if (!primed) {
            if (head == null || frames.size < target) return null
            nextNumber = head.number
            primed = true
            missing = 0
        }
        if (head?.number == nextNumber) {
            val frame = frames.removeFirst()
            nextNumber++
            missing = 0
            if (target > minimum && ++steady == STEADY_FRAMES) {
                target--
                steady = 0
                if (frames.size >= target && frames.first.number == nextNumber) {
                    frames.removeFirst()
                    nextNumber++
                    trimmed++
                }
            }
            return frame
        }
        if (head == null && !atDeadline) return SpeechTick.Waiting
        steady = 0
        if (missing < MAX_GAP && (head == null || head.number - nextNumber <= MAX_GAP)) {
            nextNumber++
            missing++
            concealed++
            return SpeechTick.Missing
        }
        primed = false
        rebuffered++
        target = minOf(maxTarget, target + 1)
        return null
    }

    @Synchronized
    fun clear() {
        frames.clear()
        primed = false
        missing = 0
        steady = 0
    }

    @Synchronized
    fun report() = "Call playout: target=${target * if (rawMode) RAW_FRAME_MS else OPUS_FRAME_MS}ms shortGaps=$concealed refills=$rebuffered late=$late trimmed=$trimmed expired=$expired"

    companion object {
        const val MAX_GAP = 2
        private const val OPUS_CAPACITY = 5
        // Wi-Fi power-save can hold 10 ms PCM frames in ~100 ms bursts. Keep enough
        // bounded raw audio for those bursts, with a higher age cap, while Opus/BLE
        // retains its original five-frame latency budget. The Android Receiver does not
        // advertise LanPcm.CAPABILITY yet, so this retained raw profile is not active in
        // Android call diagnostics until a future lan_pcm_10 negotiation enables it.
        private const val RAW_CAPACITY = 16
        private const val RAW_MAX_TARGET = 12
        private const val RAW_MAX_AGE_MS = 180L
        private const val RAW_FRAME_MS = 10
        private const val OPUS_FRAME_MS = 20
        private const val STEADY_FRAMES = 150
    }
}

/** Short PCM continuation for the Android platform decoder, whose interface only accepts real Opus packets. */
internal class SpeechConcealment {
    private var last: ByteArray? = null
    private var missing = 0
    private var edge = 0
    private val scratch = ByteArray(Opus.FRAME_BYTES)
    private val shortScratch = ByteArray(LanPcm.FRAME_BYTES)

    fun audio(pcm: ByteArray): ByteArray {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        if (missing > 0) {
            val fade = minOf(FADE_SAMPLES, samples.limit())
            for (index in 0 until fade) {
                val sample = samples[index].toInt()
                samples.put(index, blend(edge, sample, index + 1, fade).toShort())
            }
        }
        last = pcm
        edge = samples[samples.limit() - 1].toInt()
        missing = 0
        return pcm
    }

    fun gap(): ByteArray? {
        val pcm = last ?: return null
        if (missing >= AdaptiveSpeechPlayback.MAX_GAP) return null
        val output = if (pcm.size == LanPcm.FRAME_BYTES) shortScratch else scratch
        val source = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val target = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val length = minOf(source.limit(), target.limit())
        val offset = source.limit() - length
        val fade = minOf(FADE_SAMPLES, length)
        val startGain = if (missing++ == 0) 70 else 35
        for (index in 0 until target.limit()) {
            val gain = startGain * 2 - 70 * (index + 1) / target.limit()
            val sample = source[offset + index % length] * gain / 200
            target.put(index, (if (index < fade) blend(edge, sample, index + 1, fade) else sample).toShort())
        }
        edge = target[target.limit() - 1].toInt()
        return output
    }

    fun reset() {
        last = null
        missing = 0
        edge = 0
    }

    private fun blend(from: Int, to: Int, at: Int, count: Int) = (from * (count - at) + to * at) / count

    private companion object {
        const val FADE_SAMPLES = Opus.SAMPLE_RATE / 250
    }
}
