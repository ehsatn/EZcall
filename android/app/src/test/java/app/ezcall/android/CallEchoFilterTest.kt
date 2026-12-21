package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class CallEchoFilterTest {
    @Test fun removesDelayedMicrophoneAudioWhileKeepingIndependentFarEndSpeech() {
        val filter = CallEchoFilter()
        val injected = reference()
        feed(filter, injected)
        val start = injected.size - AudioBridge.FRAME_SAMPLES - 8_929
        val farEnd = ShortArray(AudioBridge.FRAME_SAMPLES) { (900 * sin(2 * PI * 233 * it / 48_000)).toInt().toShort() }
        val mixed = pcm(ShortArray(farEnd.size) { (farEnd[it] + injected[start + it] * 0.7).toInt().toShort() })
        assertTrue(filter.suppress(0, mixed))
        val samples = ByteBuffer.wrap(mixed).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val errorPower = farEnd.indices.sumOf {
            val error = samples[it].toDouble() - farEnd[it]
            error * error
        }
        val echoPower = farEnd.indices.sumOf {
            val echo = injected[start + it] * 0.7
            echo * echo
        }
        assertTrue("Residual echo power: ${errorPower / echoPower}", errorPower < echoPower / 8)
    }

    @Test fun leavesUnmatchedSpeechAndReconnectedCallsUntouched() {
        val filter = CallEchoFilter()
        val injected = reference()
        feed(filter, injected)
        val speech = pcm(ShortArray(AudioBridge.FRAME_SAMPLES) { (2_900 * sin(2 * PI * 173 * it / 48_000)).toInt().toShort() })
        val original = speech.copyOf()
        assertFalse(filter.suppress(0, speech))
        assertArrayEquals(original, speech)

        val oldEcho = pcm(injected.takeLast(AudioBridge.FRAME_SAMPLES).toShortArray())
        val oldEchoOriginal = oldEcho.copyOf()
        assertFalse(filter.suppress(1, oldEcho))
        assertArrayEquals(oldEchoOriginal, oldEcho)
    }

    @Test fun silentCaptureIsRejectedWithoutAnyReferenceHistory() {
        val filter = CallEchoFilter()
        val silence = ByteArray(Opus.FRAME_BYTES)
        assertFalse(filter.suppress(0, silence))
        assertArrayEquals(ByteArray(Opus.FRAME_BYTES), silence)
    }

    private fun reference(): ShortArray {
        val random = Random(19)
        val frame = AudioBridge.FRAME_SAMPLES
        val values = IntArray(32 * frame / 16 + 1) { random.nextInt(-7_000, 7_001) }
        return ShortArray(32 * frame) { i ->
            val fraction = i % 16
            ((values[i / 16] * (16 - fraction) + values[i / 16 + 1] * fraction) / 16).toShort()
        }
    }

    private fun feed(filter: CallEchoFilter, signal: ShortArray) {
        val frame = AudioBridge.FRAME_SAMPLES
        for (start in signal.indices step frame) filter.remember(0, pcm(signal.copyOfRange(start, start + frame)))
    }

    private fun pcm(samples: ShortArray): ByteArray = ByteArray(samples.size * 2).also {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
    }
}
