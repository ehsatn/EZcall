package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor

class ReceiverMuteStateTest {
    @Test
    fun unchangedSystemMuteCallbackDoesNotDropQueuedFrames() {
        val executor = ManualExecutor()
        val processed = mutableListOf<Int>()
        val queue = MicrophoneUplinkQueue<Int>(8, { _, item -> processed += item }, executor)
        val state = ReceiverMuteState()
        val invalidate: (() -> Unit) -> Unit = { action -> queue.invalidateAnd(action) }
        try {
            assertFalse("Initial false callback is a no-op", state.setMuted(false, invalidate))
            assertTrue(queue.offer(1) != null)
            assertFalse("Repeated false callback must not invalidate pending audio", state.setMuted(false, invalidate))
            executor.runAll()
            assertEquals(listOf(1), processed)

            assertTrue(state.setMuted(true, invalidate))
            assertTrue(state.muted)
            assertTrue(queue.offer(2) != null)
            assertFalse("Repeated true callback must not invalidate pending audio", state.setMuted(true, invalidate))
            executor.runAll()
            assertEquals(listOf(1, 2), processed)

            assertTrue(queue.offer(3) != null)
            assertTrue(state.setMuted(false, invalidate))
            assertFalse(state.muted)
            executor.runAll()
            assertEquals("A real mute change still discards queued audio", listOf(1, 2), processed)
        } finally {
            queue.close()
        }
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }
        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }
}
