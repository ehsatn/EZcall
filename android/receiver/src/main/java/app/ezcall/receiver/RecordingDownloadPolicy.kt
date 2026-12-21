package app.ezcall.receiver

/** Time budget for a recording download from request offer through LAN bytes. */
internal object RecordingDownloadPolicy {
    /** Waiting for the Sender's LAN offer (or a transfer error) after the fetch request. */
    const val WAIT_TIMEOUT_MS = 50_000L

    /** A transfer that makes no byte progress for this long is abandoned. */
    const val IDLE_TIMEOUT_MS = 30_000L

    /** Generous base allowance once LAN transfer begins. */
    const val BASE_TRANSFER_MS = 50_000L

    /** Additional allowance scaled by recording size at roughly 512 KiB/s. */
    const val PER_MIB_MS = 2_000L

    /** Upper bound for any single download, regardless of progress or size. */
    const val MAX_TRANSFER_MS = 15 * 60_000L

    private const val MIB = 1024L * 1024L

    fun overallTimeoutMs(totalBytes: Long?): Long {
        if (totalBytes == null) return WAIT_TIMEOUT_MS
        val extra = (totalBytes.coerceAtLeast(0L) / MIB) * PER_MIB_MS
        return (BASE_TRANSFER_MS + extra).coerceAtMost(MAX_TRANSFER_MS)
    }
}

/**
 * Deadline state for one download stage. Progress extends the idle window, while the overall
 * deadline remains fixed from [startedAt] so a slow-but-active transfer is still bounded.
 */
internal data class RecordingDownloadClock(
    val startedAt: Long,
    val totalBytes: Long?,
    val lastProgressAt: Long = startedAt,
) {
    val idleWindowMs: Long
        get() = if (totalBytes == null) RecordingDownloadPolicy.WAIT_TIMEOUT_MS
        else RecordingDownloadPolicy.IDLE_TIMEOUT_MS

    val overallDeadline: Long get() = startedAt + RecordingDownloadPolicy.overallTimeoutMs(totalBytes)

    val nextDeadline: Long get() = minOf(overallDeadline, lastProgressAt + idleWindowMs)

    fun expired(now: Long): Boolean =
        now >= overallDeadline || now - lastProgressAt >= idleWindowMs

    fun nextDelay(now: Long): Long = (nextDeadline - now).coerceAtLeast(1L)

    fun withProgress(now: Long): RecordingDownloadClock =
        copy(lastProgressAt = maxOf(lastProgressAt, now))
}
