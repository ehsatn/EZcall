package app.ezcall.android

import android.media.AudioRecord
import android.media.AudioTimestamp
import android.os.SystemClock

/** Maps the end of each PCM read onto elapsed realtime, before encoding and transport queues. */
class PcmCaptureClock(private val sampleRate: Int = Opus.SAMPLE_RATE) {
    private val timestamp by lazy { AudioTimestamp() }
    private var nextPoll = 0L
    private var position = 0L
    private var capturedAt = 0L
    private var framesRead = 0L
    private var staleSince: Long? = null

    fun read(record: AudioRecord, bytes: Int): Long {
        framesRead += bytes / 2
        val now = SystemClock.elapsedRealtimeNanos()
        if (now >= nextPoll) {
            nextPoll = now + 250_000_000L
            if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                position = timestamp.framePosition
                capturedAt = timestamp.nanoTime
            }
        }
        return frameEndNanos(framesRead, position, capturedAt, now, sampleRate) / 1_000_000L
    }

    fun isStale(capturedAt: Long, now: Long): Boolean {
        val stale = now - capturedAt >= MAX_DELAY_MS
        staleSince = if (stale) staleSince ?: now else null
        return stale
    }

    fun isStalled(now: Long): Boolean = staleSince?.let { now - it >= 500 } == true

    companion object {
        const val MAX_DELAY_MS = 160L

        fun frameEndNanos(read: Long, position: Long, captured: Long, now: Long, sampleRate: Int = Opus.SAMPLE_RATE): Long {
            if (captured <= 0 || captured > now || now - captured > 1_000_000_000L) return now
            val end = captured + (read - position) * 1_000_000_000L / sampleRate
            return if (end > 0) minOf(end, now) else now
        }
    }
}
