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
    private var quietTrims = 0
    private var lastQuietTrim = Long.MIN_VALUE
    private var lastArrival = Long.MIN_VALUE
    private var jitterMs = 0L
    private var expired = 0

    private val capacity get() = if (rawMode) RAW_CAPACITY else OPUS_CAPACITY
    // A paired notification adds two frames atomically from the playout clock's
    // perspective. Waiting for five in a five-slot queue would drop the oldest.
    private val maxTarget get() = when {
        rawMode -> RAW_MAX_TARGET
        opusMinimum == 4 -> 4
        else -> OPUS_CAPACITY
    }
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
        // Paired BLE packets have one arrival timestamp per two decoded frames.
        val paired = opusMinimum == 4
        if (!raw && (!paired || frame % 2 == 0L)) {
            if (lastArrival != Long.MIN_VALUE && receivedAt >= lastArrival) {
                val expected = if (paired) 40L else 20L
                val deviation = kotlin.math.abs(receivedAt - lastArrival - expected)
                jitterMs = maxOf(jitterMs * 7 / 8, minOf(80L, deviation))
            }
            lastArrival = receivedAt
        }
        if (!raw && lastOffered >= 0 && frame != lastOffered + 1) jitterMs = 80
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
            // Reserve one additional frame only on variable links. Never wait beyond
            // the normal age budget or add latency to healthy or paired streams at capacity.
            val reserve = if (!rawMode && jitterMs > 12 && head != null && now > head.receivedAt &&
                now - head.receivedAt < target * OPUS_FRAME_MS) minOf(maxTarget, target + 1) else target
            if (head == null || frames.size < reserve) return null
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
                // Opus packets must be decoded in order. Only shorten a verified quiet interval.
                if (rawMode && frames.size >= target && frames.first.number == nextNumber) {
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

    // Never discard an encoded packet just because the reserve shrank. The decoded
    // PCM confirms a pause, and a continuous reserve must remain after the cut.
    @Synchronized
    fun trimQuiet(pcm: ByteArray, now: Long): Boolean {
        if (rawMode || !primed || missing != 0 || jitterMs > 12 || frames.size < target ||
            pcm.size != Opus.FRAME_BYTES || now < frames.first.receivedAt ||
            now - frames.first.receivedAt < (target - 1) * OPUS_FRAME_MS ||
            (lastQuietTrim != Long.MIN_VALUE && now - lastQuietTrim < 300L)) return false
        var expected = nextNumber
        for (frame in frames) if (frame.number != expected++) return false
        var i = 0
        while (i < pcm.size) {
            val value = (pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)
            if (value !in -96..96) return false
            i += 2
        }
        lastQuietTrim = now
        quietTrims++
        trimmed++
        return true
    }

    /** The next queued frame when its in-band FEC can recover the frame just returned as Missing. */
    @Synchronized
    fun fecPacket(): ByteArray? =
        frames.peekFirst()?.takeIf { !it.raw && it.number == nextNumber }?.bytes

    @Synchronized
    fun clear() {
        frames.clear()
        lastQuietTrim = Long.MIN_VALUE
        lastArrival = Long.MIN_VALUE
        jitterMs = 0
        primed = false
        missing = 0
        steady = 0
    }

    @Synchronized
    fun report() = "Call playout: target=${target * if (rawMode) RAW_FRAME_MS else OPUS_FRAME_MS}ms shortGaps=$concealed refills=$rebuffered late=$late trimmed=$trimmed quietTrims=$quietTrims jitterMs=$jitterMs expired=$expired"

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
    private var period = 0
    private var splice = false

    fun trimmed() { splice = true }

    // Match the last 4 ms to a preceding pitch cycle. Fall back for unvoiced
    // audio, DC or weak matches. Only runs on the first unrecovered gap.
    private fun pitch(samples: java.nio.ShortBuffer): Int {
        val end = samples.limit()
        val window = Opus.SAMPLE_RATE / 250
        var best = 0.72
        var lag = 0
        for (delay in Opus.SAMPLE_RATE / 400..minOf(end - window, Opus.SAMPLE_RATE / 70) step 2) {
            var xy = 0.0
            var xx = 0.0
            var yy = 0.0
            for (j in end - window until end step 4) {
                val x = samples[j].toDouble()
                val y = samples[j - delay].toDouble()
                xy += x * y
                xx += x * x
                yy += y * y
            }
            if (xy <= 0 || minOf(xx, yy) < window * 1024.0) continue
            val score = xy * xy / (xx * yy)
            if (score > best) {
                lag = delay
                best = score
            }
        }
        return lag
    }
    private val scratch = ByteArray(Opus.FRAME_BYTES)
    private val shortScratch = ByteArray(LanPcm.FRAME_BYTES)

    fun audio(pcm: ByteArray): ByteArray {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        if (missing > 0 || splice) {
            splice = false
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
        if (missing == 0) period = pitch(source)
        val cycle = if (period > 0) period else length
        val offset = source.limit() - cycle
        val elapsed = missing * target.limit()
        val fade = minOf(FADE_SAMPLES, length)
        val startGain = if (missing++ == 0) 70 else 35
        for (index in 0 until target.limit()) {
            val gain = startGain * 2 - 70 * (index + 1) / target.limit()
            val sample = if (period > 0) {
                val at = elapsed + index
                val hold = minOf(length / 2, Opus.SAMPLE_RATE / 100)
                source[offset + at % cycle] * minOf(length * 2 - hold, length * 2 - at - 1) / (length * 2 - hold)
            } else source[offset + index % length] * gain / 200
            target.put(index, (if (index < fade) blend(edge, sample, index + 1, fade) else sample).toShort())
        }
        edge = target[target.limit() - 1].toInt()
        return output
    }

    fun reset() {
        last = null
        splice = false
        missing = 0
        edge = 0
    }

    private fun blend(from: Int, to: Int, at: Int, count: Int) = (from * (count - at) + to * at) / count

    private companion object {
        const val FADE_SAMPLES = Opus.SAMPLE_RATE / 250
    }
}
