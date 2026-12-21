package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class OrderedPacketGateTest {
    @Test
    fun directFallbackPacketIsDroppedWhenALaterPacketAlreadySentDirectly() {
        val sent = mutableListOf<String>()
        val gate = DirectLanAudioGate<String>()
        gate.publish("wifi")
        val order = OrderedPacketGate()
        val handlerTasks = ArrayDeque<Runnable>()
        val fallback = BoundedHandlerQueue(8, { task -> handlerTasks.addLast(task); true })

        fun submit(item: String, directAttempt: (() -> Boolean)?): OrderedPacketGate.Result? {
            val sequence = order.nextSubmission()
            if (directAttempt != null) {
                when (order.trySend(sequence, directAttempt)) {
                    OrderedPacketGate.Result.SENT -> {
                        sent += item
                        return OrderedPacketGate.Result.SENT
                    }
                    OrderedPacketGate.Result.STALE -> return OrderedPacketGate.Result.STALE
                    OrderedPacketGate.Result.FAILED -> Unit
                }
            }
            fallback.submit {
                order.trySend(sequence) { sent += item; true }
                Unit
            }
            return null
        }

        try {
            // A's direct path fails, so it is posted to the handler. The handler has not run yet.
            val snapshot = requireNotNull(gate.snapshot())
            submit("A") { gate.sendIfCurrent(snapshot) { false } }
            assertTrue(handlerTasks.isNotEmpty())
            assertEquals(emptyList<String>(), sent)

            // B arrives on the audio thread and its direct send succeeds before the handler runs A.
            val current = requireNotNull(gate.snapshot())
            submit("B") { gate.sendIfCurrent(current) { true } }
            assertEquals(listOf("B"), sent)

            while (handlerTasks.isNotEmpty()) handlerTasks.removeFirst().run()
            assertEquals("Deferred A must not be sent after B", listOf("B"), sent)
            assertEquals(1L, order.staleCount)
        } finally {
            fallback.close()
        }
    }

    @Test
    fun failedDirectAttemptsStayInOrderThroughTheHandlerFallback() {
        val sent = mutableListOf<String>()
        val gate = DirectLanAudioGate<String>()
        gate.publish("wifi")
        val order = OrderedPacketGate()
        val handlerTasks = ArrayDeque<Runnable>()
        val fallback = BoundedHandlerQueue(8, { task -> handlerTasks.addLast(task); true })

        fun submit(item: String) {
            val sequence = order.nextSubmission()
            val snapshot = requireNotNull(gate.snapshot())
            if (order.trySend(sequence) { gate.sendIfCurrent(snapshot) { false } } == OrderedPacketGate.Result.SENT) {
                sent += item
                return
            }
            fallback.submit {
                order.trySend(sequence) { sent += item; true }
                Unit
            }
        }

        try {
            submit("A")
            submit("B")
            while (handlerTasks.isNotEmpty()) handlerTasks.removeFirst().run()
            assertEquals(listOf("A", "B"), sent)
            assertEquals(0L, order.staleCount)
        } finally {
            fallback.close()
        }
    }

    @Test
    fun gateRejectsOlderSequenceAfterNewerSendAndAllowsGaps() {
        val order = OrderedPacketGate()
        val first = order.nextSubmission()
        val second = order.nextSubmission()
        assertEquals(OrderedPacketGate.Result.SENT, order.trySend(second) { true })
        assertEquals(OrderedPacketGate.Result.STALE, order.trySend(first) { true })
        val third = order.nextSubmission()
        assertEquals(OrderedPacketGate.Result.SENT, order.trySend(third) { true })
        assertEquals(1L, order.staleCount)
        assertEquals(third, order.highestSent)
    }
}
