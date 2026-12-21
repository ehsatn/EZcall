package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MicrophoneUplinkQueueTest {
    @Test
    fun sealsAndSendsFramesInCaptureOrder() {
        val processed = mutableListOf<Int>()
        val done = CountDownLatch(12)
        val queue = MicrophoneUplinkQueue<Int>(16, { _, item ->
            processed += item
            done.countDown()
        })
        try {
            for (item in 0 until 12) assertTrue(queue.offer(item) != null)
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals((0 until 12).toList(), processed)
        } finally {
            queue.close()
        }
    }

    @Test
    fun invalidationDropsQueuedFramesBeforeProcessingAndMintsAFreshToken() {
        val executor = ManualExecutor()
        val processed = mutableListOf<Pair<Long, Int>>()
        val queue = MicrophoneUplinkQueue<Int>(8, { token, item -> processed += token to item }, executor)
        try {
            val firstToken = requireNotNull(queue.offer(0))
            assertEquals(firstToken, requireNotNull(queue.offer(1)))
            assertTrue(processed.isEmpty())

            queue.invalidateAnd()
            executor.runAll()
            assertTrue("Queued stale frames must not reach the seal step", processed.isEmpty())
            assertNull(queue.ifCurrent(firstToken) { true })

            val freshToken = requireNotNull(queue.offer(2))
            assertNotEquals(firstToken, freshToken)
            executor.runAll()
            assertEquals(listOf(freshToken to 2), processed)
            assertEquals(true, queue.ifCurrent(freshToken) { true })
        } finally {
            queue.close()
        }
    }

    @Test
    fun muteAndStopInvalidateQueuedFramesBeforeTheyAreSealed() {
        val executor = ManualExecutor()
        val mute = MicrophoneMute()
        val sealed = mutableListOf<Int>()
        val queue = MicrophoneUplinkQueue<Pair<Int, MicrophoneMute.State>>(8, { _, item ->
            if (mute.accepts(item.second)) sealed += item.first
        }, executor)
        try {
            val beforeMute = mute.state
            queue.offer(0 to beforeMute)
            mute.setMuted(true)
            queue.invalidateAnd()
            executor.runAll()
            assertTrue("Mute must discard frames that have not been sealed", sealed.isEmpty())

            mute.setMuted(false)
            val fresh = mute.state
            queue.offer(1 to fresh)
            executor.runAll()
            assertEquals(listOf(1), sealed)

            // Stop/close also discards pending frames before the worker can seal them.
            queue.offer(2 to fresh)
            queue.close()
            executor.runAll()
            assertEquals(listOf(1), sealed)
            assertNull(queue.offer(3 to fresh))
        } finally {
            queue.close()
        }
    }

    @Test
    fun invalidationWaitsForAnInFlightFrameAndRejectsItsStaleToken() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val processed = mutableListOf<Int>()
        val executor = Executors.newSingleThreadExecutor()
        val queue = MicrophoneUplinkQueue<Int>(4, { _, item ->
            processed += item
            if (item == 0) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }, executor)
        val invalidated = CountDownLatch(1)
        val attempting = CountDownLatch(1)
        var invalidator: Thread? = null
        try {
            val staleToken = requireNotNull(queue.offer(0))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            invalidator = thread(name = "test-invalidator") {
                attempting.countDown()
                queue.invalidateAnd { invalidated.countDown() }
            }
            assertTrue(attempting.await(5, TimeUnit.SECONDS))
            assertFalse("Invalidation must wait for the in-flight sealed send", invalidated.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(invalidated.await(5, TimeUnit.SECONDS))
            invalidator.join(5_000)
            assertEquals(listOf(0), processed)
            assertNull(queue.ifCurrent(staleToken) { true })
        } finally {
            release.countDown()
            queue.close()
            executor.shutdownNow()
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
