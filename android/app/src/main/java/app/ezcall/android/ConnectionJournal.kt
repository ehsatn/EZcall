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
    // The WebRTC data channel reuses the GATT wire format. Keep the actual transport
    // in the local journal. Older upload schemas omit unknown path/media values.
    fun audioTransport(media: CallMedia, internet: Boolean): String =
        if (internet && media == CallMedia.GATT) "webrtc" else media.wire

    fun audioPath(media: CallMedia, internet: Boolean, stage: String): String {
        val transport = audioTransport(media, internet)
        val path = when (transport) {
            "webrtc" -> "internet"
            "wifi" -> "wifi"
            else -> "bluetooth"
        }
        val progress = if (internet && stage == "gatt_completed") "webrtc_queued" else stage
        return "path=$path, media=$transport, stage=$progress"
    }

    enum class Code {
        RELAY_START, RELAY_STOP, RELAY_UNCLEAN_RESTART, BLUETOOTH_OFF,
        BLE_ADVERTISE_FAILED, BLE_UNSUPPORTED, BLE_SERVER_RESTART,
        BLE_CONNECTED, BLE_AUTHENTICATED, BLE_HANDSHAKE_TIMEOUT, BLE_DROPPED, BLE_LINK_ENDED,
        AUDIO_COMPONENT, AUDIO_OFFERED, AUDIO_ACTIVE, AUDIO_FAILED, AUDIO_ROUTE_SWITCH, AUDIO_ENDED, UPLINK_CHECK,
        AUDIO_ATTEMPT, AUDIO_TRANSPORT, AUDIO_GUIDED_RESULT, AUDIO_INPUT, AUDIO_EVIDENCE, AUDIO_CALIBRATION,
        RECEIVER_END_REQUEST, CELLULAR_ENDED, LIVE_TEST_ACTION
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

    fun clean(detail: String, limit: Int = 96) =
        detail.filter { it.isLetterOrDigit() || it in " =,._:/()-" }.trim().take(limit)

    fun encode(entry: Entry): String {
        val limit = when (entry.code) {
            Code.AUDIO_EVIDENCE -> AudioDiagnostics.MAX_DETAIL
            Code.AUDIO_TRANSPORT -> 140
            Code.AUDIO_CALIBRATION, Code.AUDIO_FAILED -> 256
            else -> 96
        }
        return "${entry.at}\t${entry.code.name}\t${clean(entry.detail, limit)}"
    }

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

    fun reportEvents(entries: List<Entry>, since: Long?, localFile: Boolean = false): List<Map<String, Any>> {
        val recent = entries.takeLast(40)
        val start = since ?: return emptyList()
        var elapsed = 0L
        return recent.map { entry ->
            elapsed = (entry.at - start).coerceAtLeast(elapsed)
            val fields = mutableMapOf<String, Any>("code" to entry.code.name, "elapsed_ms" to elapsed)
            val values = entry.detail.split(", ").mapNotNull { part ->
                val key = part.substringBefore('=', "")
                if (key.isEmpty()) null else key to part.substringAfter('=')
            }.toMap()
            fun choice(field: String, allowed: Set<String>, vararg keys: String) {
                keys.firstNotNullOfOrNull { values[it]?.lowercase()?.takeIf(allowed::contains) }
                    ?.let { fields[field] = it }
            }
            fun flag(field: String, key: String = field) {
                values[key]?.toBooleanStrictOrNull()?.let { fields[field] = it }
            }
            when (entry.code) {
                Code.CELLULAR_ENDED -> values["disconnect_code"]?.toIntOrNull()?.takeIf { it in 0..255 }
                    ?.let { fields["disconnect_code"] = it }
                Code.LIVE_TEST_ACTION -> {
                    choice("action", setOf("next", "saved", "cancelled", "timeout", "failed", "ended"), "action")
                    values["attempt"]?.toIntOrNull()?.takeIf { it > 0 }?.let { fields["attempt"] = it }
                    choice("media", setOf("gatt", "coc", "wifi"), "media")
                }
                Code.BLE_DROPPED, Code.BLE_LINK_ENDED -> {
                    val reason = dropReason(entry.detail)
                    fields["reason"] = reason
                    if (localFile && reason == "frame_failed") {
                        fields["frame_direction"] = if (entry.detail.startsWith("Incoming")) "in" else "out"
                        val failure = entry.detail.substringAfter("frame failed: ", "").substringBefore(',')
                        fields["frame_error"] = when (failure) {
                            "SecurityException" -> "permission"
                            "IOException", "SocketException", "EOFException" -> "io"
                            "IllegalStateException" -> "state"
                            "IllegalArgumentException", "JSONException" -> "format"
                            else -> "other"
                        }
                    }
                    fields["source"] = when (reason) {
                        "stack_disconnected", "acl_disconnected" -> "stack"
                        "peer_unsubscribed" -> "peer"
                        "unknown" -> "unknown"
                        else -> "sender"
                    }
                    values["status"]?.toIntOrNull()?.takeIf { it in 0..65_535 }?.let { fields["status"] = it }
                    flag("screen_on")
                    flag("relay_running")
                }
                Code.BLE_ADVERTISE_FAILED, Code.BLE_UNSUPPORTED -> {
                    entry.detail.substringAfter("error=", "").toIntOrNull()?.takeIf { it in 0..65_535 }
                        ?.let { fields["status"] = it }
                }
                Code.BLE_HANDSHAKE_TIMEOUT -> {
                    flag("subscribed")
                    flag("hello")
                }
                else -> Unit
            }
            if (entry.code in audioCodes) {
                choice("route", setOf("normal", "redirect"), "route", "mode", "to")
                choice("path", setOf("wifi", "bluetooth"), "path")
                choice("media", setOf("wifi", "gatt", "coc"), "media")
                choice("direct", AudioDiagnostics.directValues, "direct")
                choice("direction", setOf("uplink_received", "downlink_sent"), "direction")
                if (localFile && entry.code == Code.AUDIO_ATTEMPT)
                    choice("call_direction", setOf("in", "out"), "call_dir")
                choice("result", setOf("both", "receiver_only", "third_phone_only", "neither", "unavailable", "reached", "unknown"), "result")
                flag("guided")
                flag("route_failed", "routeFailed")
                flag("fallback")
                if (entry.code == Code.AUDIO_TRANSPORT) {
                    choice("coc_close", BleAudioChannel.Failure.entries.map { it.wire }.toSet(), "coc_close")
                    choice("source", setOf("peer", "sender"), "source")
                    choice("handover", setOf("requested", "confirmed", "restart", "learned"), "handover")
                }
                choice("selection", setOf("calibration", "guided", "platform_normal", "manual_normal", "manual_redirect", "firmware_normal",
                    "saved_calibration", "learned", "automatic", "fallback"), "selection")
                for (number in listOf("attempt", "trial", "packets_received", "expired_before_helper")) {
                    val min = if (number == "attempt" || number == "trial") 1 else 0
                    values[number]?.toIntOrNull()?.takeIf { it >= min }?.let { fields[number] = it }
                }
            }
            fields
        }
    }

    fun reportAudioAttempts(entries: List<Entry>, since: Long?, limit: Int = AudioDiagnostics.RECENT_ATTEMPTS): List<Map<String, Any>> {
        val start = since ?: return emptyList()
        var elapsed = 0L
        return entries.filter { it.code == Code.AUDIO_EVIDENCE }
            .mapNotNull { entry -> AudioDiagnostics.attempt(entry.detail)?.let { entry.at to it } }
            .takeLast(limit)
            .map { (at, evidence) ->
                elapsed = (at - start).coerceAtLeast(elapsed)
                evidence + ("elapsed_ms" to elapsed)
            }
    }

    fun reportCalibration(entries: List<Entry>): List<Map<String, Any>> =
        entries.asReversed().asSequence().filter { it.code == Code.AUDIO_CALIBRATION }.mapNotNull { entry ->
            val fields = entry.detail.split(", ").associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val id = fields["diagnostic_id"]?.takeIf(DiagnosticReportWire::validId) ?: return@mapNotNull null
            val attempt = fields["attempt"]?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val mode = fields["mode"]?.takeIf { it in setOf("normal", "redirect") } ?: return@mapNotNull null
            val media = fields["media"]?.let(CallMedia::read) ?: return@mapNotNull null
            val state = fields["state"]?.takeIf { it in setOf("started", "active", "ended", "passed") } ?: return@mapNotNull null
            buildMap<String, Any> {
                put("diagnostic_id", id)
                put("attempt", attempt)
                put("mode", mode)
                put("selection", "calibration")
                put("media", media.wire)
                put("state", state)
                fields["active_mode"]?.takeIf { it in setOf("normal", "redirect") }?.let { put("active_mode", it) }
                for (key in listOf("downlink_played", "uplink_reached")) {
                    fields[key]?.toBooleanStrictOrNull()?.let { put(key, it) }
                }
            }
        }.groupBy { it["diagnostic_id"] }.values.take(6).map { entriesForTest ->
            // Older versions logged "ended" after a successful comparison step, too.
            entriesForTest.firstOrNull { it["state"] == "passed" } ?: entriesForTest.first()
        }.asReversed()

    val audioCodes = setOf(Code.AUDIO_ATTEMPT, Code.AUDIO_OFFERED, Code.AUDIO_ACTIVE, Code.AUDIO_FAILED,
        Code.AUDIO_ROUTE_SWITCH, Code.AUDIO_ENDED, Code.AUDIO_TRANSPORT, Code.AUDIO_GUIDED_RESULT, Code.AUDIO_INPUT,
        Code.UPLINK_CHECK)
    val audioCodeNames = audioCodes.map { it.name }.toSet()

    private fun dropReason(detail: String) = when {
        detail.startsWith("Gatt closed by stack") -> "stack_disconnected"
        detail.startsWith("Bluetooth link lost") -> "acl_disconnected"
        detail.startsWith("Peer unsubscribed") -> "peer_unsubscribed"
        detail.startsWith("Receiver disconnected") -> "receiver_disconnected"
        detail.startsWith("Handshake timed out") -> "handshake_timeout"
        detail.startsWith("Gatt subscription") -> "gatt_subscription"
        detail.startsWith("Gatt write") -> "gatt_write"
        detail.startsWith("Gatt indication timed out") -> "gatt_indication_timeout"
        detail.startsWith("Gatt audio notification timed out") -> "gatt_audio_timeout"
        detail.startsWith("Gatt indication") -> "gatt_indication"
        detail.startsWith("Incoming frame failed") || detail.startsWith("Outgoing frame failed") -> "frame_failed"
        detail.startsWith("Sharing changed") -> "sharing_changed"
        else -> "unknown"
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
