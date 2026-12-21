package app.ezcall.receiver

import android.os.Process
import app.ezcall.android.BoundedHandlerQueue
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * Serializes microphone sealing and sending on one bounded worker in capture order.
 * [invalidateAnd] advances the session token and discards queued frames under the same
 * processing lock used to validate and process a frame, so stale audio is dropped before it
 * is sealed or sent. The queue-state lock is not held while [process] runs, and a throwing
 * callback is counted, reported, and skipped without wedging the worker.
 */
internal class MicrophoneUplinkQueue<T>(
    private val capacity: Int,
    process: (token: Long, item: T) -> Unit,
    executor: Executor? = null,
    private val onDrop: (Int) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val threadSetup: () -> Unit = { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
) {
    private val lock = Any()
    private val processingLock = Any()
    @Volatile private var workerThread: Thread? = null
    private val runner = executor ?: Executors.newSingleThreadExecutor { task ->
        Thread({
            workerThread = Thread.currentThread()
            runCatching { threadSetup() }
            task.run()
        }, "ezcall-microphone-send").apply { isDaemon = true }
    }
    private val ownsRunner = executor == null
    private val process = process
    private val pending = ArrayDeque<Pair<Long, T>>()
    private var generation = 0L
    private var scheduled = false
    private var closed = false
    private var dropped = 0L
    private var rejected = 0L
    private var errors = 0L

    val droppedCount: Long get() = synchronized(lock) { dropped }
    val rejectedCount: Long get() = synchronized(lock) { rejected }
    val errorCount: Long get() = synchronized(lock) { errors }
    internal val isWorkerAlive: Boolean get() = ownsRunner && workerThread?.isAlive == true

    fun offer(item: T): Long? {
        var droppedNow = 0
        var token: Long? = null
        synchronized(lock) {
            if (closed) {
                rejected++
                return null
            }
            if (pending.size >= capacity) {
                pending.removeFirst()
                dropped++
                droppedNow = 1
            }
            val current = generation
            pending.addLast(current to item)
            token = current
            if (!scheduled) {
                scheduled = true
                try {
                    runner.execute(::drain)
                } catch (_: RejectedExecutionException) {
                    scheduled = false
                    pending.clear()
                    rejected++
                    token = null
                }
            }
        }
        if (droppedNow > 0) runCatching { onDrop(droppedNow) }
        return token
    }

    fun invalidateAnd(action: () -> Unit = {}) {
        synchronized(processingLock) {
            synchronized(lock) {
                generation++
                pending.clear()
                action()
            }
        }
    }

    fun <R> ifCurrent(token: Long, action: () -> R): R? {
        synchronized(processingLock) {
            val current = synchronized(lock) { !closed && token == generation }
            if (!current) return null
            return action()
        }
    }

    fun close() {
        synchronized(processingLock) {
            synchronized(lock) {
                if (closed) return
                closed = true
                generation++
                pending.clear()
            }
        }
        if (ownsRunner) (runner as ExecutorService).shutdownNow()
    }

    private fun drain() {
        while (true) {
            val next = synchronized(lock) {
                if (closed || pending.isEmpty()) {
                    scheduled = false
                    return
                }
                pending.removeFirst()
            }
            val (token, item) = next
            var failure: Throwable? = null
            synchronized(processingLock) {
                val current = synchronized(lock) { !closed && token == generation }
                if (current) {
                    try {
                        process(token, item)
                    } catch (error: Throwable) {
                        synchronized(lock) { errors++ }
                        failure = error
                    }
                }
            }
            if (failure != null) runCatching { onError(failure) }
        }
    }
}

internal class MicrophoneUplinkFrame(
    val bytes: ByteArray,
    val raw: Boolean,
    val capturedAt: Long,
    val readyAt: Long,
    val expiresAt: Long,
    val capture: MicrophoneMute.State
)

/**
 * Owns the worker and the bounded main-thread fallback for one microphone capture session.
 * [close] invalidates queued frames, closes the handler fallback and shuts down the worker;
 * the next microphone start creates a fresh session.
 */
internal class MicrophoneUplinkSession<T>(
    val queue: MicrophoneUplinkQueue<T>,
    val fallback: BoundedHandlerQueue,
) {
    fun invalidate(action: () -> Unit = {}) {
        queue.invalidateAnd {
            fallback.clear()
            action()
        }
    }

    fun close(action: () -> Unit = {}) {
        queue.invalidateAnd {
            fallback.close()
            action()
            queue.close()
        }
    }
}
