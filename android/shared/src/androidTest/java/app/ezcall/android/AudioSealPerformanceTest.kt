package app.ezcall.android

import android.util.Log
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSealPerformanceTest {
    @Test fun sealAndOpenStayWellInsideAFrameBudget() {
        val key = ByteArray(32) { it.toByte() }
        val sender = Wire.AudioSeal(key, Wire.AudioSeal.ANDROID_TO_IPHONE, Wire.AudioSeal.IPHONE_TO_ANDROID)
        val receiver = Wire.AudioSeal(key, Wire.AudioSeal.IPHONE_TO_ANDROID, Wire.AudioSeal.ANDROID_TO_IPHONE)
        val warmup = ByteArray(180) { it.toByte() }
        repeat(200) { assertArrayEquals(warmup, receiver.open(sender.seal(warmup))) }

        val samples = 2_000
        val latencies = LongArray(samples)
        for (size in intArrayOf(180, 960)) {
            val payload = ByteArray(size) { it.toByte() }
            repeat(samples) { index ->
                val start = System.nanoTime()
                val packet = sender.seal(payload)
                val opened = receiver.open(packet)
                latencies[index] = System.nanoTime() - start
                if (index == samples - 1) assertArrayEquals(payload, opened)
            }
            latencies.sort()
            val p50 = latencies[samples / 2]
            val p95 = latencies[(samples * 95) / 100]
            Log.i("EzcallAudioSealBench",
                "seal+open ${size}B: p50=${p50 / 1_000}us p95=${p95 / 1_000}us")
            // Generous emulator bound; the logged p50/p95 records the actual device cost.
            assertTrue("seal+open ${size}B p95 took ${p95 / 1_000}us", p95 < 5_000_000L)
        }
    }
}
