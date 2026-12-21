package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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

    @Test
    fun throwingProcessCallbackIsReportedAndLaterFramesStillSend() {
        val executor = ManualExecutor()
        val errors = CopyOnWriteArrayList<Throwable>()
        val processed = mutableListOf<Int>()
        val queue = MicrophoneUplinkQueue<Int>(8, { _, item ->
            if (item == 0) throw IllegalStateException("seal failed")
            processed += item
        }, executor, onError = { errors += it })
        try {
            assertNotNull(queue.offer(0))
            executor.runAll()
            assertEquals(1, errors.size)
            assertEquals(1L, queue.errorCount)
            assertTrue(processed.isEmpty())

            // The worker did not remain scheduled after the failure; a new frame starts a fresh drain.
            assertNotNull(queue.offer(1))
            executor.runAll()
            assertEquals(listOf(1), processed)

            // Remaining queued frames keep flowing in the same drain after a throwing frame.
            assertNotNull(queue.offer(0))
            assertNotNull(queue.offer(2))
            executor.runAll()
            assertEquals(listOf(1, 2), processed)
            assertEquals(2L, queue.errorCount)
        } finally {
            queue.close()
        }
    }

    @Test(timeout = 5_000)
    fun offerDoesNotHoldQueueStateLockDuringInFlightProcess() {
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
        try {
            assertNotNull(queue.offer(0))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            // offer() only takes the queue-state lock, so a blocked process callback must not wedge capture.
            assertNotNull(queue.offer(1))
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (processed.size < 2 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(listOf(0, 1), processed)
        } finally {
            release.countDown()
            queue.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun overflowDropsTheOldestFrameAndReportsItForDiagnostics() {
        val executor = ManualExecutor()
        val dropped = mutableListOf<Int>()
        val processed = mutableListOf<Int>()
        val queue = MicrophoneUplinkQueue<Int>(2, { _, item -> processed += item }, executor,
            onDrop = { count -> dropped += count })
        try {
            assertNotNull(queue.offer(0))
            assertNotNull(queue.offer(1))
            assertNotNull(queue.offer(2))
            assertEquals(listOf(1), dropped)
            assertEquals(1L, queue.droppedCount)
            executor.runAll()
            assertEquals(listOf(1, 2), processed)

            queue.close()
            assertNull("Closed queue rejects new frames", queue.offer(3))
            assertEquals(1L, queue.rejectedCount)
        } finally {
            queue.close()
        }
    }

    @Test
    fun workerThreadConfiguresAudioPriorityAndSurvivesSetupFailure() {
        val setupThread = AtomicReference<String>()
        val configured = CountDownLatch(1)
        val processed = CountDownLatch(1)
        val queue = MicrophoneUplinkQueue<Int>(2, { _, _ -> processed.countDown() }, threadSetup = {
            setupThread.set(Thread.currentThread().name)
            configured.countDown()
            throw IllegalStateException("priority unavailable")
        })
        try {
            assertNotNull(queue.offer(0))
            assertTrue(configured.await(5, TimeUnit.SECONDS))
            assertTrue(processed.await(5, TimeUnit.SECONDS))
            assertEquals("ezcall-microphone-send", setupThread.get())
            assertNotEquals(Thread.currentThread().name, setupThread.get())
        } finally {
            queue.close()
        }
    }

    @Test(timeout = 10_000)
    fun closeStopsOwnedWorkerAndANewQueueStartsAWorkingWorker() {
        val processed = CountDownLatch(1)
        val queue = MicrophoneUplinkQueue<Int>(4, { _, _ -> processed.countDown() })
        try {
            assertNotNull(queue.offer(0))
            assertTrue(processed.await(5, TimeUnit.SECONDS))
            assertTrue(queue.isWorkerAlive)
        } finally {
            queue.close()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (queue.isWorkerAlive && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse("close() must shut down the owned worker executor", queue.isWorkerAlive)
        assertNull(queue.offer(1))

        val recreated = CountDownLatch(1)
        val fresh = MicrophoneUplinkQueue<Int>(4, { _, _ -> recreated.countDown() })
        try {
            assertNotNull(fresh.offer(2))
            assertTrue(recreated.await(5, TimeUnit.SECONDS))
            assertTrue(fresh.isWorkerAlive)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun sessionReleaseClosesWorkerAndRejectsQueuedOrNewFrames() {
        val executor = ManualExecutor()
        val processed = mutableListOf<Int>()
        val queue = MicrophoneUplinkQueue<Int>(4, { _, item -> processed += item }, executor)
        val handlerTasks = ArrayDeque<Runnable>()
        val fallback = app.ezcall.android.BoundedHandlerQueue(2, { handlerTasks.addLast(it); true })
        val session = MicrophoneUplinkSession(queue, fallback)
        try {
            assertNotNull(queue.offer(0))
            assertTrue(fallback.submit { processed += 99 })
            session.close()
            executor.runAll()
            handlerTasks.forEach { it.run() }
            assertTrue("close discards pending worker and fallback frames", processed.isEmpty())
            assertNull(queue.offer(1))
            assertFalse("close stops accepting handler fallback work", fallback.submit { processed += 100 })
            handlerTasks.forEach { it.run() }
            assertTrue(processed.isEmpty())
        } finally {
            session.close()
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
