package app.ezcall.receiver

import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * Serializes microphone sealing and sending on one bounded worker in capture order.
 * [invalidateAnd] advances the session token and discards queued frames under the same lock
 * used to validate and process a frame, so stale audio is dropped before it is sealed or sent.
 */
internal class MicrophoneUplinkQueue<T>(
    private val capacity: Int,
    process: (token: Long, item: T) -> Unit,
    executor: Executor? = null
) {
    private val lock = Any()
    private val runner = executor ?: Executors.newSingleThreadExecutor { task ->
        Thread(task, "ezcall-microphone-send").apply { isDaemon = true }
    }
    private val ownsRunner = executor == null
    private val process = process
    private val pending = ArrayDeque<Pair<Long, T>>()
    private var generation = 0L
    private var scheduled = false
    private var closed = false

    fun offer(item: T): Long? = synchronized(lock) {
        if (closed) return null
        if (pending.size >= capacity) pending.removeFirst()
        val token = generation
        pending.addLast(token to item)
        if (!scheduled) {
            scheduled = true
            try {
                runner.execute(::drain)
            } catch (_: RejectedExecutionException) {
                scheduled = false
                pending.clear()
                return null
            }
        }
        token
    }

    fun invalidateAnd(action: () -> Unit = {}) {
        synchronized(lock) {
            generation++
            pending.clear()
            action()
        }
    }

    fun <R> ifCurrent(token: Long, action: () -> R): R? = synchronized(lock) {
        if (closed || token != generation) null else action()
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            pending.clear()
        }
        if (ownsRunner) (runner as ExecutorService).shutdownNow()
    }

    private fun drain() {
        while (true) {
            val next = synchronized(lock) {
                if (pending.isEmpty()) {
                    scheduled = false
                    return
                }
                pending.removeFirst()
            }
            val (token, item) = next
            synchronized(lock) {
                if (!closed && token == generation) process(token, item)
            }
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
