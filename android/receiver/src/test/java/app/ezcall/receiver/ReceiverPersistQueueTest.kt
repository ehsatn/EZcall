package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverPersistQueueTest {
    @Test
    fun callbacksRunAfterTheLatestCoalescedWriteInOfferOrder() {
        val queue = ReceiverPersistQueue()
        val events = mutableListOf<String>()
        val first = ReceiverData(country = "US")
        val second = ReceiverData(country = "CA")
        val third = ReceiverData(country = "GB")

        assertTrue(queue.offer(first, full = false) { events += "first" })
        assertFalse(queue.offer(second, full = true) { events += "second" })
        assertFalse(queue.offer(third, full = false) { events += "third" })

        queue.drain(write = { data, full ->
            events += "write:${data.country}:$full"
        }, failed = { throw it })

        assertEquals(listOf("write:GB:true", "first", "second", "third"), events)
    }

    @Test
    fun offersDuringAWriteAreDrainedOnTheSameScheduledPass() {
        val queue = ReceiverPersistQueue()
        val writes = mutableListOf<Pair<String, Boolean>>()
        val events = mutableListOf<String>()
        val first = ReceiverData(country = "US")
        val next = ReceiverData(country = "IR")
        var offeredDuringWrite = true

        assertTrue(queue.offer(first, full = true))
        queue.drain(write = { data, full ->
            writes += data.country to full
            if (offeredDuringWrite) {
                offeredDuringWrite = false
                // The drain loop is already scheduled, so the newer snapshot must not queue a second pass.
                assertFalse(queue.offer(next, full = false) { events += "next" })
            }
        }, failed = { throw it })

        assertEquals(listOf("US" to true, "IR" to false), writes)
        assertEquals(listOf("next"), events)
        assertTrue(queue.offer(next, full = false))
    }

    @Test
    fun failedWritesSkipCallbacksAndTheNextDrainStillRunsTheQueuedCallback() {
        val queue = ReceiverPersistQueue()
        val events = mutableListOf<String>()
        queue.offer(ReceiverData(country = "US"), full = true) { events += "first" }
        var failures = 0
        queue.drain(write = { _, _ -> error("disk full") }, failed = { failures++ })
        assertEquals(1, failures)
        assertTrue(events.isEmpty())

        queue.offer(ReceiverData(country = "CA"), full = false) { events += "second" }
        queue.drain(write = { data, full -> events += "write:${data.country}:$full" }, failed = { throw it })
        assertEquals(listOf("write:CA:false", "second"), events)
    }

    @Test
    fun clearDropsPendingCallbacksButANewOfferSchedulesAgain() {
        val queue = ReceiverPersistQueue()
        var called = false
        queue.offer(ReceiverData(), full = true) { called = true }
        queue.clear()
        var writes = 0
        queue.drain(write = { _, _ -> writes++ }, failed = { throw it })
        assertEquals(0, writes)
        assertFalse(called)

        assertTrue(queue.offer(ReceiverData(country = "IR"), full = true))
        queue.drain(write = { _, full -> assertTrue(full); writes++ }, failed = { throw it })
        assertEquals(1, writes)
    }
}
