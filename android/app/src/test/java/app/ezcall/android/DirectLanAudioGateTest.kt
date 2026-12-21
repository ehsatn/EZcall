package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DirectLanAudioGateTest {
    @Test
    fun pauseReadyOrCloseInvalidatesAStaleSnapshotBeforeSend() {
        val gate = DirectLanAudioGate<String>()
        gate.publish("first")
        val first = requireNotNull(gate.snapshot())
        var sends = 0
        assertTrue(gate.sendIfCurrent(first) { sends++; true })
        assertEquals(1, sends)

        gate.invalidate()
        assertFalse(gate.sendIfCurrent(first) { sends++; true })
        assertEquals(1, sends)
        assertNull(gate.snapshot())

        gate.publish("second")
        assertFalse("Old token stays stale after a new publish", gate.sendIfCurrent(first) { sends++; true })
        val second = requireNotNull(gate.snapshot())
        assertFalse(second.value == "first")
        assertTrue(gate.sendIfCurrent(second) { sends++; true })
        assertEquals(2, sends)

        gate.publish("second")
        assertFalse("Republishing advances the token even for the same value", gate.sendIfCurrent(second) { sends++; true })
        assertEquals(2, sends)
    }

    @Test
    fun invalidationWaitsForAnInFlightSendAndBlocksOldPacketsAfterItReturns() {
        val gate = DirectLanAudioGate<String>()
        gate.publish("path")
        val snapshot = requireNotNull(gate.snapshot())
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val invalidated = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        val sender = thread(name = "test-gate-sender") {
            gate.sendIfCurrent(snapshot) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                true
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val invalidator = thread(name = "test-gate-invalidator") {
                attempting.countDown()
                gate.invalidate()
                invalidated.countDown()
            }
            assertTrue(attempting.await(5, TimeUnit.SECONDS))
            assertFalse("Invalidation must wait for the in-flight send", invalidated.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(invalidated.await(5, TimeUnit.SECONDS))
            invalidator.join(5_000)
            sender.join(5_000)
            assertFalse(gate.sendIfCurrent(snapshot) { true })
        } finally {
            release.countDown()
            sender.join(5_000)
        }
    }
}
