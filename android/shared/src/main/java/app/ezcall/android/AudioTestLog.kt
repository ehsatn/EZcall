package app.ezcall.android

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.util.BitSet

internal enum class AudioTestMetric {
    UPLINK_ENCODED, UPLINK_QUEUED, UPLINK_QUEUE_DROPPED, UPLINK_QUEUE_REJECTED, UPLINK_STALE,
    UPLINK_WRITE_SUBMITTED, UPLINK_WRITE_COMPLETED, UPLINK_WRITE_FAILED,
    DOWNLINK_QUEUE_DROPPED, DOWNLINK_NOTIFY_SUBMITTED, DOWNLINK_NOTIFY_COMPLETED, DOWNLINK_NOTIFY_FAILED
}

internal class AudioTestLog(private val role: String, val testID: String? = null, private val now: () -> Long) {
    private val startedAt = now()
    private val entries = ArrayDeque<String>()
    private val counts = IntArray(AudioTestMetric.entries.size)
    private val sequences = mutableMapOf<AudioTestMetric, BitSet>()
    private var device = ""

    fun elapsedMs() = now() - startedAt

    @Synchronized
    fun add(detail: String) {
        if (entries.size == 160) entries.removeFirst()
        val line = "+${elapsedMs()} ms  $detail"
        entries.addLast(line)
        if (testID != null) Log.i("EzcallTestCall", "$role $testID $line")
    }

    @Synchronized
    @Suppress("DEPRECATION")
    fun describeDevice(context: Context) {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val description = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), app ${version ?: "unknown"}"
        device = description
        runCatching { Log.i("EzcallTestCall", "$role $testID $description") }
    }

    @Synchronized
    fun count(metric: AudioTestMetric): Int = ++counts[metric.ordinal]

    @Synchronized
    fun count(metric: AudioTestMetric, amount: Int) {
        counts[metric.ordinal] += amount
    }

    fun track(metric: AudioTestMetric, sequence: Long) {
        // shortcut: ranges cover the 45-second test; raise the cap if longer tests need more sequences.
        if (sequence !in 0L..16_383L) return
        synchronized(sequences) { sequences.getOrPut(metric, ::BitSet).set(sequence.toInt()) }
    }

    fun controlLabel(message: JSONObject): String? {
        if (testID == null || message.optString("id") != testID) return null
        return when (val type = message.optString("type")) {
            "call" -> when (val state = message.optString("state")) {
                "ringing", "active", "ended" -> "call/$state"
                else -> null
            }
            "call_answer", "call_end", "call_resume", "call_resumed", "call_error", "audio_start", "audio_stop" -> type
            else -> null
        }
    }

    val bleUplinkQueue = BleAudioQueueDelay()

    @Synchronized
    fun text(title: String = "EasyCall audio test · $role") = buildString {
        appendLine(title)
        testID?.let { appendLine("Test ID: $it") }
        if (device.isNotEmpty()) appendLine(device)
        append(entries.joinToString("\n"))
        val uplinkQueue = bleUplinkQueue.report()
        if (uplinkQueue != "queueSamples=0") append("\nBLE uplink TX: $uplinkQueue")
        val metrics = AudioTestMetric.entries.filter { counts[it.ordinal] != 0 }
        if (metrics.isNotEmpty()) {
            append("\n\nPacket and frame totals (nonzero)")
            metrics.forEach { append("\n${it.name}=${counts[it.ordinal]}") }
        }
        synchronized(sequences) {
            if (sequences.isNotEmpty()) append("\n\nAudio packet sequences by stage")
            AudioTestMetric.entries.forEach { metric ->
                val packets = sequences[metric] ?: return@forEach
                var start = packets.nextSetBit(0)
                val ranges = mutableListOf<String>()
                while (start >= 0 && ranges.size < 24) {
                    val end = packets.nextClearBit(start) - 1
                    ranges.add(if (start == end) "$start" else "$start-$end")
                    start = packets.nextSetBit(end + 1)
                }
                append("\n${metric.name} (${packets.cardinality()}): ${ranges.joinToString(", ")}")
                if (start >= 0) append(", … (${packets.length() - 1} last)")
            }
        }
    }

}
