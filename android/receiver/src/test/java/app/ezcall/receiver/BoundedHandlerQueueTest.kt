package app.ezcall.receiver

import app.ezcall.android.BoundedHandlerQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class BoundedHandlerQueueTest {
    @Test
    fun overflowDropsOldestTaskCountsItAndKeepsPostingOneDrain() {
        val tasks = ArrayDeque<Runnable>()
        val dropped = mutableListOf<Int>()
        val executed = mutableListOf<Int>()
        val queue = BoundedHandlerQueue(2, { task -> tasks.addLast(task); true }, onDrop = { dropped += it })
        try {
            assertTrue(queue.submit { executed += 0 })
            assertTrue(queue.submit { executed += 1 })
            assertTrue(queue.submit { executed += 2 })
            assertEquals(listOf(1), dropped)
            assertEquals(1L, queue.droppedCount)
            assertEquals(2, queue.size)
            assertEquals("Only one drain runnable may be posted", 1, tasks.size)
            assertEquals("Later submissions coalesce into the existing drain", 1, tasks.size)
            tasks.removeFirst().run()
            assertEquals(listOf(1, 2), executed)
        } finally {
            queue.close()
        }
    }

    @Test
    fun throwingTaskIsReportedAndLaterTasksStillRun() {
        val tasks = ArrayDeque<Runnable>()
        val errors = mutableListOf<Throwable>()
        val executed = mutableListOf<Int>()
        val queue = BoundedHandlerQueue(3, { task -> tasks.addLast(task); true }, onError = { errors += it })
        try {
            queue.submit { throw IllegalStateException("handler failure") }
            queue.submit { executed += 1 }
            tasks.removeFirst().run()
            assertEquals(listOf(1), executed)
            assertEquals(1, errors.size)
            queue.submit { executed += 2 }
            tasks.removeFirst().run()
            assertEquals(listOf(1, 2), executed)
        } finally {
            queue.close()
        }
    }

    @Test
    fun failedPostRejectsSubmissionAndCloseStopsNewWork() {
        var acceptPosts = false
        val tasks = ArrayDeque<Runnable>()
        val executed = mutableListOf<Int>()
        val queue = BoundedHandlerQueue(2, { task ->
            if (!acceptPosts) return@BoundedHandlerQueue false
            tasks.addLast(task)
            true
        })
        try {
            assertFalse(queue.submit { executed += 0 })
            assertFalse(queue.isScheduled)
            assertTrue(queue.submit { executed += 1 }.not())
            acceptPosts = true
            assertTrue(queue.submit { executed += 2 })
            assertEquals(1, queue.size)
            queue.clear()
            assertEquals(0, queue.size)
            assertTrue(queue.submit { executed += 3 })
            tasks.removeFirst().run()
            assertEquals(listOf(3), executed)
            queue.close()
            assertFalse(queue.submit { executed += 4 })
        } finally {
            queue.close()
        }
    }
}
