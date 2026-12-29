package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class UplinkPaceTest {
    @Test fun a71DetectsSustainedOverflowEvenWhenTheWriterBlocksBetweenWindows() {
        val watch = UplinkOverflowWatch(0, 15)
        assertFalse(watch.stalled(500, 35))
        assertFalse(watch.stalled(1000, 55))
        assertFalse(watch.stalled(2000, 55))
        assertFalse(watch.stalled(3000, 89))
        assertTrue(watch.stalled(4000, 122))
        val resumed = UplinkOverflowWatch(4000, 122)
        assertFalse(resumed.stalled(5000, 122))
        assertFalse(resumed.stalled(6000, 127))
    }

    @Test fun boundedChannelRetry() {
        assertEquals(listOf(1L, 2L, 5L, 10L, 30L, 60L, 60L), (0..6).map { cocDelay(it) / 1000 })
    }

    @Test fun aPauseSeparatesSlowWindows() {
        val probe = UplinkPace()
        repeat(2) { burst ->
            repeat(140) { assertFalse(probe.slow(5000L * burst + 22L * it, 320, 16000, 18)) }
        }
    }

    @Test fun requiresPersistentBackpressure() {
        fun trips(ms: Long, blocked: Long, n: Int = 300): Boolean {
            val probe = UplinkPace()
            return (0..n).any { probe.slow(it * ms, 320, 16000, blocked) }
        }
        assertFalse(trips(20, 18))
        assertFalse(trips(22, 18, 200))
        assertFalse(trips(23, 3))
        assertTrue(trips(22, 18))
        val start = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, true, true, monitorRate = true)
        assertEquals(start, AudioBridge.CallStart.decode(start.encode()))
    }
}
