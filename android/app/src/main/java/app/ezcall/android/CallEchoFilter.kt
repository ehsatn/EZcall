package app.ezcall.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Removes a delayed copy of the injected microphone signal from normal-mode call capture. */
internal class CallEchoFilter(private val modemMix: Boolean = false) {
    // shortcut: cancels one coherent echo within 500 ms, add a multi-tap filter if hardware produces several returns.
    private val history = ShortArray(AudioBridge.SAMPLE_RATE / 2 + AudioBridge.FRAME_SAMPLES)
    private val reference = ShortArray(history.size)
    private var captured = ShortArray(AudioBridge.FRAME_SAMPLES)
    private var generation = -1
    private var matchedGeneration = -1
    private var matchedDelay = -1
    private var end = 0
    private var size = 0

    @Synchronized
    fun remember(callGeneration: Int, pcm: ByteArray) {
        if (generation != callGeneration) {
            generation = callGeneration
            size = 0
            end = 0
        }
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = samples.remaining()
        val first = minOf(count, history.size - end)
        samples.get(history, end, first)
        samples.get(history, 0, count - first)
        end = (end + count) % history.size
        size = minOf(size + count, history.size)
    }

    @Synchronized
    private fun snapshot(callGeneration: Int): Int {
        if (generation != callGeneration) return 0
        val start = if (size == history.size) end else 0
        val first = minOf(size, history.size - start)
        history.copyInto(reference, 0, start, start + first)
        history.copyInto(reference, first, 0, size - first)
        return size
    }

    // Only the capture worker calls this. Neither search nor subtraction holds the uplink worker's lock.
    fun suppress(callGeneration: Int, pcm: ByteArray): Boolean {
        if (captured.size != pcm.size / 2) captured = ShortArray(pcm.size / 2)
        val pcmSamples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        pcmSamples.get(captured)
        val capturePower = captured.sumOf { it.toDouble() * it }
        // Gate quiet frames before copying the half-second reference history.
        if (capturePower < MIN_POWER * captured.size) return false
        val latest = snapshot(callGeneration) - captured.size
        if (latest < 0) return false

        var delayMatch = 0
        var best = 0.0
        for (start in 0..latest step SEARCH_STEP) {
            val score = match(start, 16)
            if (score > best) {
                best = score
                delayMatch = start
            }
        }
        // Include the previous lag at sample precision. A broadband echo can be
        // missed by the decimated search when the true lag lies between steps.
        if (matchedGeneration == callGeneration && matchedDelay in 0..latest) {
            val previous = latest - matchedDelay
            if (match(previous, 16) > best) delayMatch = previous
        }
        val coarseMatch = delayMatch
        best = 0.0
        for (start in maxOf(0, coarseMatch - SEARCH_STEP)..minOf(latest, coarseMatch + SEARCH_STEP)) {
            val score = match(start, 4)
            if (score > best) {
                best = score
                delayMatch = start
            }
        }

        var power = 0.0
        var product = 0.0
        for (index in captured.indices) {
            val injected = reference[delayMatch + index].toDouble()
            power += injected * injected
            product += injected * captured[index]
        }
        // Leave uncorrelated far-end speech alone, including speech in frames without a usable reference.
        if (power < MIN_POWER * captured.size || product * product < 0.45 * power * capturePower) return false
        matchedDelay = latest - delayMatch
        matchedGeneration = callGeneration
        val gain = (product / power).coerceIn(-2.0, 2.0)
        // The modem returns a digital copy even at frame boundaries. Keep the crossfade for double talk.
        val digitalCopy = modemMix && product * product > 0.94 * power * capturePower
        for (index in captured.indices) {
            val fade = if (digitalCopy) 1.0 else minOf(index, captured.lastIndex - index, FADE_SAMPLES).toDouble() / FADE_SAMPLES
            val residual = captured[index] - gain * fade * reference[delayMatch + index]
            pcmSamples.put(index, residual.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        return true
    }

    private fun match(start: Int, stride: Int): Double {
        var power = 0.0
        var product = 0.0
        for (index in captured.indices step stride) {
            val sample = reference[start + index].toDouble()
            power += sample * sample
            product += sample * captured[index]
        }
        return if (power >= MIN_POWER * (captured.size / stride)) product * product / power else 0.0
    }

    private companion object {
        const val MIN_POWER = 64.0 * 64.0
        const val SEARCH_STEP = 8
        const val FADE_SAMPLES = AudioBridge.SAMPLE_RATE / 1_000
    }
}
