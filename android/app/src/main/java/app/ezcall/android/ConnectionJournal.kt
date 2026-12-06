package app.ezcall.android

import android.content.Context
import android.provider.Settings
import java.io.File
import java.util.concurrent.Executors

/**
 * Connection and call audio events with fixed codes, kept on the phone for support reports and the ADB probe.
 * Details are short developer-written tokens and numbers. Never pass addresses, phone numbers, names or message text.
 */
internal object ConnectionJournal {
    enum class Code {
        RELAY_START, RELAY_STOP, RELAY_UNCLEAN_RESTART, BLUETOOTH_OFF,
        BLE_ADVERTISE_FAILED, BLE_UNSUPPORTED, BLE_SERVER_RESTART,
        BLE_CONNECTED, BLE_AUTHENTICATED, BLE_HANDSHAKE_TIMEOUT, BLE_DROPPED,
        AUDIO_COMPONENT, AUDIO_OFFERED, AUDIO_ACTIVE, AUDIO_FAILED, AUDIO_ROUTE_SWITCH, AUDIO_ENDED, UPLINK_CHECK
    }

    data class Entry(val at: Long, val code: Code, val detail: String = "")

    data class Summary(
        val since: Long?, val events: Int, val relayStarts: Int, val uncleanRestarts: Int, val reboots: Int,
        val authenticated: Int, val drops: Int, val handshakeTimeouts: Int, val serverRestarts: Int,
        val bluetoothOff: Int, val connectedMs: Long, val audioOffered: Int, val audioActive: Int,
        val audioFailed: Int, val routeSwitches: Int, val dropReasons: List<Pair<String, Int>>,
        val audioFailures: List<Pair<String, Int>>
    ) {
        /** Authenticated links lost per hour of connected time, or null before a minute of connection. */
        val dropsPerHour: Double? get() = if (connectedMs < 60_000) null else drops * 3_600_000.0 / connectedMs
    }

    const val LIMIT = 400
    private const val FILE = "connection-journal.tsv"
    private const val PREFS = "connection_journal"
    private const val RUNNING_BOOT = "running_boot"
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "ezcall-journal").apply { isDaemon = true } }
    private val lock = Any()

    fun clean(detail: String) = detail.filter { it.isLetterOrDigit() || it in " =,._:/()-" }.trim().take(96)

    fun encode(entry: Entry) = "${entry.at}\t${entry.code.name}\t${clean(entry.detail)}"

    fun decode(line: String): Entry? {
        val parts = line.split('\t', limit = 3)
        val at = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val code = Code.entries.find { it.name == parts.getOrNull(1) } ?: return null
        return Entry(at, code, parts.getOrNull(2).orEmpty())
    }

    fun record(context: Context, code: Code, detail: String = "") {
        val file = file(context)
        val line = encode(Entry(System.currentTimeMillis(), code, detail))
        writer.execute {
            synchronized(lock) {
                runCatching {
                    file.appendText(line + "\n")
                    // Trim in batches so the file stays small without rewriting it on every event.
                    if (file.length() > LIMIT * 160L) {
                        val kept = file.readLines().takeLast(LIMIT)
                        file.writeText(kept.joinToString("\n", postfix = "\n"))
                    }
                }
            }
        }
    }

    fun entries(context: Context): List<Entry> = synchronized(lock) {
        runCatching { file(context).takeIf { it.exists() }?.readLines() }.getOrNull().orEmpty()
            .takeLast(LIMIT).mapNotNull(::decode)
    }

    /** Marks a relay run. A run that never reached [relayStopped] ended without Android stopping the service. */
    fun relayStarted(context: Context) {
        val boot = bootCount(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = prefs.getInt(RUNNING_BOOT, NOT_RUNNING)
        if (previous != NOT_RUNNING) {
            record(context, Code.RELAY_UNCLEAN_RESTART, if (boot != null && previous != boot) "after reboot" else "process ended")
        }
        prefs.edit().putInt(RUNNING_BOOT, boot ?: 0).apply()
        record(context, Code.RELAY_START)
    }

    fun relayStopped(context: Context, reason: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(RUNNING_BOOT).apply()
        record(context, Code.RELAY_STOP, reason ?: "stopped")
    }

    fun summarize(entries: List<Entry>): Summary {
        var openLinks = 0
        var openedAt = 0L
        var connectedMs = 0L
        fun closeAll(at: Long) {
            if (openLinks > 0) connectedMs += (at - openedAt).coerceAtLeast(0)
            openLinks = 0
        }
        val drops = mutableMapOf<String, Int>()
        val failures = mutableMapOf<String, Int>()
        entries.forEach { entry ->
            when (entry.code) {
                Code.BLE_AUTHENTICATED -> if (openLinks++ == 0) openedAt = entry.at
                Code.BLE_DROPPED -> {
                    drops.merge(reasonKey(entry.detail), 1, Int::plus)
                    if (openLinks == 1) closeAll(entry.at) else if (openLinks > 1) openLinks--
                }
                Code.RELAY_STOP, Code.RELAY_START, Code.RELAY_UNCLEAN_RESTART, Code.BLE_SERVER_RESTART,
                Code.BLUETOOTH_OFF -> closeAll(entry.at)
                Code.AUDIO_FAILED -> failures.merge(reasonKey(entry.detail), 1, Int::plus)
                else -> Unit
            }
        }
        entries.lastOrNull()?.let { closeAll(it.at) }
        fun count(code: Code) = entries.count { it.code == code }
        fun top(map: Map<String, Int>) = map.entries.sortedByDescending { it.value }.take(5).map { it.key to it.value }
        return Summary(
            since = entries.firstOrNull()?.at, events = entries.size, relayStarts = count(Code.RELAY_START),
            uncleanRestarts = entries.count { it.code == Code.RELAY_UNCLEAN_RESTART && it.detail != "after reboot" },
            reboots = entries.count { it.code == Code.RELAY_UNCLEAN_RESTART && it.detail == "after reboot" },
            authenticated = count(Code.BLE_AUTHENTICATED), drops = count(Code.BLE_DROPPED),
            handshakeTimeouts = count(Code.BLE_HANDSHAKE_TIMEOUT), serverRestarts = count(Code.BLE_SERVER_RESTART),
            bluetoothOff = count(Code.BLUETOOTH_OFF), connectedMs = connectedMs,
            audioOffered = count(Code.AUDIO_OFFERED), audioActive = count(Code.AUDIO_ACTIVE),
            audioFailed = count(Code.AUDIO_FAILED), routeSwitches = count(Code.AUDIO_ROUTE_SWITCH),
            dropReasons = top(drops), audioFailures = top(failures)
        )
    }

    /** Groups details by their first clause, so "status=8" and "status=19" stay apart but counters do not split. */
    internal fun reasonKey(detail: String) = detail.substringBefore(',').trim().ifEmpty { "unspecified" }

    private const val NOT_RUNNING = -1

    private fun bootCount(context: Context) =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()

    private fun file(context: Context) = File(context.noBackupFilesDir, FILE)
}
