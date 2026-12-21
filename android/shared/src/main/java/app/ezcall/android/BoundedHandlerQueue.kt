package app.ezcall.android

import java.util.ArrayDeque

/**
 * Runs tasks in submission order on a single handler behind one scheduled drain runnable.
 * A stalled main thread can therefore retain at most [capacity] tasks instead of accumulating
 * one posted runnable per audio frame. Overflow drops the oldest task and reports the count via
 * [onDrop]; a throwing task is reported via [onError] and does not stop later tasks.
 */
internal class BoundedHandlerQueue(
    private val capacity: Int,
    private val post: (Runnable) -> Boolean,
    private val onDrop: (Int) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private val tasks = ArrayDeque<() -> Unit>()
    private var scheduled = false
    private var closed = false
    private var dropped = 0L
    private val drain = Runnable { drain() }

    val size: Int get() = synchronized(lock) { tasks.size }
    val droppedCount: Long get() = synchronized(lock) { dropped }
    val isScheduled: Boolean get() = synchronized(lock) { scheduled }

    fun submit(task: () -> Unit): Boolean {
        require(capacity > 0) { "capacity must be positive" }
        var droppedNow = 0
        var shouldPost = false
        var accepted = false
        synchronized(lock) {
            if (closed) return false
            if (tasks.size >= capacity) {
                tasks.removeFirst()
                dropped++
                droppedNow = 1
            }
            tasks.addLast(task)
            accepted = true
            if (!scheduled) {
                scheduled = true
                shouldPost = true
            }
        }
        if (droppedNow > 0) runCatching { onDrop(droppedNow) }
        if (shouldPost) {
            val posted = runCatching { post(drain) }.getOrDefault(false)
            if (!posted) {
                synchronized(lock) {
                    scheduled = false
                    tasks.clear()
                }
                return false
            }
        }
        return accepted
    }

    /** Drops queued tasks without closing the queue. */
    fun clear(): Int = synchronized(lock) {
        val cleared = tasks.size
        tasks.clear()
        cleared
    }

    fun close() {
        synchronized(lock) {
            closed = true
            tasks.clear()
        }
    }

    private fun drain() {
        while (true) {
            val task = synchronized(lock) {
                if (closed || tasks.isEmpty()) {
                    scheduled = false
                    return
                }
                tasks.removeFirst()
            }
            var failure: Throwable? = null
            try {
                task()
            } catch (error: Throwable) {
                failure = error
            }
            if (failure != null) runCatching { onError(failure) }
        }
    }
}
