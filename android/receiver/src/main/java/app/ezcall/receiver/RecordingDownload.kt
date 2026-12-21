package app.ezcall.receiver

import app.ezcall.android.RecordingMeta
import java.util.concurrent.atomic.AtomicLong

/**
 * One local recording import driven by the Receiver LAN download.
 *
 * Cancellation only flips flags and closes the network client, so it is safe to call from the
 * main thread without waiting for disk encryption or the store lock. Append runs on the LAN
 * worker, while [finish] and [dispose] perform blocking store I/O and must run on the recording
 * I/O worker. All three share [lock] so a timeout/abort can never delete a file while the worker
 * is appending or after a successful finalize.
 */
internal class RecordingDownload(
    val generation: Long,
    val requestId: String,
    val meta: RecordingMeta,
    val totalBytes: Long,
    private val cancelClient: () -> Unit,
    private val appendImport: (ByteArray) -> Unit,
    private val finishImport: () -> RecordingMeta?,
    private val abortImport: () -> Unit,
    private val elapsed: () -> Long,
    val startedAt: Long = elapsed(),
    initialProgressAt: Long = elapsed(),
) {
    val progressAt = AtomicLong(initialProgressAt)
    private val lock = Any()
    @Volatile private var cancelled = false
    @Volatile private var finished = false

    /** Marks cancellation and stops the network client; never waits for disk I/O or the store lock. */
    fun cancel() {
        cancelled = true
        runCatching { cancelClient() }
    }

    fun append(chunk: ByteArray): Boolean {
        if (cancelled || finished) return false
        return synchronized(lock) {
            if (cancelled || finished) return false
            val result = runCatching { appendImport(chunk) }
            if (result.isFailure) {
                cancelled = true
                runCatching { cancelClient() }
                false
            } else {
                progressAt.set(elapsed())
                true
            }
        }
    }

    /** Blocking finalize; must run on the recording I/O worker. Returns null on failure/abort. */
    fun finish(ok: Boolean): RecordingMeta? {
        return synchronized(lock) {
            if (finished) return@synchronized null
            finished = true
            if (cancelled || !ok) {
                cancelled = true
                runCatching { abortImport() }
                return@synchronized null
            }
            val meta = runCatching { finishImport() }.getOrNull()
            if (meta == null) {
                cancelled = true
                runCatching { abortImport() }
                null
            } else meta
        }
    }

    /** Blocking local abort; must run on the recording I/O worker, never the main thread. */
    fun dispose() {
        synchronized(lock) {
            if (finished) return
            finished = true
            cancelled = true
            runCatching { abortImport() }
        }
    }

    fun abort() = dispose()
}
