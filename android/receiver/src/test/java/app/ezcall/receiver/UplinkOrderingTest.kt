package app.ezcall.receiver

import app.ezcall.android.BoundedHandlerQueue
import app.ezcall.android.OrderedPacketGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor

class UplinkOrderingTest {
    @Test
    fun deferredHandlerFrameCannotReachWireAfterLaterDirectFrame() {
        val worker = ManualExecutor()
        val handler = ManualExecutor()
        val order = OrderedPacketGate()
        val fallback = BoundedHandlerQueue(8, { task -> handler.execute(task); true })
        val sent = mutableListOf<Int>()
        var directSucceeds = false
        lateinit var queue: MicrophoneUplinkQueue<Int>
        queue = MicrophoneUplinkQueue<Int>(8, { token, item ->
            val sequence = order.nextSubmission()
            var handled = false
            if (directSucceeds) {
                handled = when (order.trySend(sequence) { sent += item; true }) {
                    OrderedPacketGate.Result.SENT -> true
                    OrderedPacketGate.Result.FAILED -> false
                    OrderedPacketGate.Result.STALE -> true
                }
            }
            if (!handled) {
                fallback.submit {
                    queue.ifCurrent(token) {
                        order.trySend(sequence) { sent += item; true }
                        Unit
                    }
                }
            }
        }, worker)
        try {
            // Frame A fails its direct attempt and is deferred to the handler.
            queue.offer(0)
            worker.runAll()
            assertTrue(handler.hasTasks())
            assertEquals(emptyList<Int>(), sent)

            // Frame B is sent directly before the stalled handler runs frame A.
            directSucceeds = true
            queue.offer(1)
            worker.runAll()
            assertEquals(listOf(1), sent)

            handler.runAll()
            assertEquals("Stale deferred A must be dropped after B was sent", listOf(1), sent)
            assertEquals(1L, order.staleCount)
        } finally {
            fallback.close()
            queue.close()
        }
    }

    @Test
    fun deferredFallbackFramesStayInSubmissionOrder() {
        val worker = ManualExecutor()
        val handler = ManualExecutor()
        val order = OrderedPacketGate()
        val fallback = BoundedHandlerQueue(8, { task -> handler.execute(task); true })
        val sent = mutableListOf<Int>()
        lateinit var queue: MicrophoneUplinkQueue<Int>
        queue = MicrophoneUplinkQueue<Int>(8, { token, item ->
            val sequence = order.nextSubmission()
            fallback.submit {
                queue.ifCurrent(token) {
                    order.trySend(sequence) { sent += item; true }
                    Unit
                }
            }
        }, worker)
        try {
            queue.offer(0)
            worker.runAll()
            queue.offer(1)
            worker.runAll()
            handler.runAll()
            assertEquals(listOf(0, 1), sent)
            assertEquals(0L, order.staleCount)
        } finally {
            fallback.close()
            queue.close()
        }
    }

    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }
        fun hasTasks() = tasks.isNotEmpty()
        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }
}
