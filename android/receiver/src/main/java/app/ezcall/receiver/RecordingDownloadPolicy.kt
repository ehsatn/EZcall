package app.ezcall.receiver

import app.ezcall.android.RecordingTransferPolicy
import app.ezcall.android.saturatingAdd
import app.ezcall.android.saturatingSub

/** Time budget for a recording download from the fetch request through LAN bytes. */
internal object RecordingDownloadPolicy {
    /** Waiting for the Sender's LAN offer (or a transfer error) after the fetch request. */
    const val WAIT_TIMEOUT_MS = RecordingTransferPolicy.OFFER_WAIT_MS

    /** A transfer that makes no byte progress for this long is abandoned. */
    const val IDLE_TIMEOUT_MS = RecordingTransferPolicy.IDLE_STALL_MS

    /** Generous base allowance from the fetch request once LAN transfer begins. */
    const val BASE_TRANSFER_MS = RecordingTransferPolicy.BASE_TRANSFER_MS

    /** Additional allowance scaled by recording size at roughly 512 KiB/s. */
    const val PER_MIB_MS = RecordingTransferPolicy.PER_MIB_MS

    /** Upper bound for any single download from fetch through progress, regardless of size. */
    const val MAX_TRANSFER_MS = RecordingTransferPolicy.MAX_TRANSFER_MS

    private const val MIB = 1024L * 1024L

    fun overallTimeoutMs(totalBytes: Long?): Long {
        if (totalBytes == null) return WAIT_TIMEOUT_MS
        val mib = totalBytes.coerceAtLeast(0L) / MIB
        if (BASE_TRANSFER_MS >= MAX_TRANSFER_MS) return MAX_TRANSFER_MS
        if (PER_MIB_MS <= 0L) return BASE_TRANSFER_MS
        val allowance = MAX_TRANSFER_MS - BASE_TRANSFER_MS
        if (mib > allowance / PER_MIB_MS) return MAX_TRANSFER_MS
        return BASE_TRANSFER_MS + mib * PER_MIB_MS
    }
}

/**
 * Deadline state for one download stage. [startedAt] is the original `recording_fetch` time, so
 * the offer wait and transfer share one overall budget. Progress extends the idle window (which
 * starts when the offer/import becomes active), while the overall deadline stays fixed at
 * [startedAt] so a slow-but-active transfer is still bounded. All arithmetic saturates so extreme
 * clock values or negative elapsed time cannot wrap deadlines.
 */
internal data class RecordingDownloadClock(
    val startedAt: Long,
    val totalBytes: Long?,
    val lastProgressAt: Long = startedAt,
) {
    val idleWindowMs: Long
        get() = if (totalBytes == null) RecordingDownloadPolicy.WAIT_TIMEOUT_MS
        else RecordingDownloadPolicy.IDLE_TIMEOUT_MS

    val overallDeadline: Long
        get() = saturatingAdd(startedAt, RecordingDownloadPolicy.overallTimeoutMs(totalBytes))

    val idleDeadline: Long
        get() = saturatingAdd(lastProgressAt, idleWindowMs)

    val nextDeadline: Long get() = minOf(overallDeadline, idleDeadline)

    fun expired(now: Long): Boolean =
        now >= overallDeadline || saturatingSub(now, lastProgressAt) >= idleWindowMs

    fun nextDelay(now: Long): Long = saturatingSub(nextDeadline, now).coerceAtLeast(1L)

    fun withProgress(now: Long): RecordingDownloadClock =
        copy(lastProgressAt = maxOf(lastProgressAt, now))
}
