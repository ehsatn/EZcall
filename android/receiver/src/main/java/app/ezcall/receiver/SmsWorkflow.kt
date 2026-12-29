package app.ezcall.receiver

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import app.ezcall.android.SmsGuardPolicyStore
import app.ezcall.android.SmsGuardText
import app.ezcall.android.SnapshotSmsGuardPolicyStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

internal data class SmsLocal(
    val read: Map<String, Boolean> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val deleted: Set<String> = emptySet(),
    val starred: Set<String> = emptySet(),
    val muted: Set<String> = emptySet(),
    val blocked: Set<String> = emptySet(),
    val folders: Map<String, String> = emptyMap(),
    val mirrorRead: Boolean = false,
    val pinned: Set<String> = emptySet(),
    val archived: Set<String> = emptySet(),
    val deletedRows: Map<String, Set<Long>> = emptyMap(),
    val readGeneration: String? = null,
    val guardBlacklist: Set<String> = emptySet(),
    val guardWhitelist: Set<String> = emptySet(),
    val guardAllowed: Set<String> = emptySet(),
    val quarantineSpam: Boolean = false,
) {
    private val guardPolicySnapshot by lazy {
        SnapshotSmsGuardPolicyStore(guardBlacklist, guardWhitelist)
    }

    fun withReadAccess(enabled: Boolean, generation: String?) = copy(
        mirrorRead = enabled, readGeneration = generation,
        pending = if (enabled && generation == readGeneration) pending else emptySet()
    )

    /** Builds the normalized policy snapshot at most once per local state instance. */
    internal fun guardPolicy(): SmsGuardPolicyStore = guardPolicySnapshot

    fun normalizedThreads(country: String): SmsLocal {
        fun key(value: String) = iranianThreadKey(value, country) ?: value
        val mergedFolders = folders.entries.sortedBy { it.key }.associate { key(it.key) to it.value }.toMutableMap()
        for ((address, folder) in folders) if (key(address) == address) mergedFolders[address] = folder
        return copy(muted = muted.mapTo(mutableSetOf(), ::key), blocked = blocked.mapTo(mutableSetOf(), ::key),
            pinned = pinned.mapTo(mutableSetOf(), ::key), archived = archived.mapTo(mutableSetOf(), ::key),
            folders = mergedFolders,
            guardBlacklist = normalizeGuardSenders(guardBlacklist),
            guardWhitelist = normalizeGuardSenders(guardWhitelist))
    }

    fun allowGuardSender(address: String): SmsLocal {
        val key = SmsGuardText.normalizeSender(address)
        if (key.isEmpty()) return this
        fun matches(value: String) = SmsGuardText.normalizeSender(value) == key
        return copy(
            guardWhitelist = guardWhitelist.filterNot(::matches).toSet() + key,
            guardBlacklist = guardBlacklist.filterNot(::matches).toSet(),
        )
    }

    fun blockGuardSender(address: String): SmsLocal {
        val key = SmsGuardText.normalizeSender(address)
        if (key.isEmpty()) return this
        fun matches(value: String) = SmsGuardText.normalizeSender(value) == key
        return copy(
            guardWhitelist = guardWhitelist.filterNot(::matches).toSet(),
            guardBlacklist = guardBlacklist.filterNot(::matches).toSet() + key,
        )
    }

    fun unread(sms: ReceivedSms) = sms.direction == "in" && !(read[sms.id] ?: sms.read ?: true)
    fun isDeleted(sms: ReceivedSms) = sms.id in deleted || sms.row?.let { deletedRows[sms.id]?.contains(it) } == true

    fun deleting(ids: Set<String>) = copy(read = read - ids, pending = pending - ids,
        deleted = deleted + ids, starred = starred - ids, guardAllowed = guardAllowed - ids)

    fun encode() = JSONObject().put("read", JSONObject(read)).put("pending", JSONArray(pending))
        .put("deleted", JSONArray(deleted)).put("starred", JSONArray(starred))
        .put("muted", JSONArray(muted)).put("blocked", JSONArray(blocked))
        .put("folders", JSONObject(folders)).put("mirrorRead", mirrorRead).put("readGeneration", readGeneration)
        .put("pinned", JSONArray(pinned)).put("archived", JSONArray(archived))
        .put("deletedRows", JSONObject(deletedRows.mapValues { JSONArray(it.value) }))
        .put("guardBlacklist", JSONArray(guardBlacklist)).put("guardWhitelist", JSONArray(guardWhitelist))
        .put("guardAllowed", JSONArray(guardAllowed)).put("quarantineSpam", quarantineSpam)

    companion object {
        fun decode(json: JSONObject?): SmsLocal {
            if (json == null) return SmsLocal()
            fun set(key: String) = json.optJSONArray(key)?.let { values ->
                (0 until values.length()).mapNotNull { values.opt(it) as? String }.toSet()
            }.orEmpty()
            fun <T> map(key: String, cast: (Any?) -> T?): Map<String, T> {
                val objectValue = json.optJSONObject(key) ?: return emptyMap()
                return objectValue.keys().asSequence().mapNotNull { id -> cast(objectValue.opt(id))?.let { id to it } }.toMap()
            }
            return SmsLocal(map("read") { it as? Boolean }, set("pending"), set("deleted"), set("starred"),
                set("muted"), set("blocked"), map("folders") { it as? String }, json.optBoolean("mirrorRead"),
                set("pinned"), set("archived"), map("deletedRows") { value ->
                    (value as? JSONArray)?.let { rows ->
                        (0 until rows.length()).mapNotNull { rows.optLong(it, -1).takeIf { row -> row > 0 } }.toSet()
                    }
                }, json.opt("readGeneration") as? String,
                normalizeGuardSenders(set("guardBlacklist")),
                normalizeGuardSenders(set("guardWhitelist")),
                set("guardAllowed"), json.optBoolean("quarantineSpam"))
        }
    }
}

private fun normalizeGuardSenders(values: Iterable<String>): Set<String> =
    values.mapNotNullTo(mutableSetOf()) { value ->
        SmsGuardText.normalizeSender(value).takeIf(String::isNotEmpty)
    }

internal fun matchingSms(messages: List<ReceivedSms>, name: String, query: String): ReceivedSms? =
    messages.firstOrNull { it.body.contains(query, ignoreCase = true) }
        ?: messages.firstOrNull { name.contains(query, ignoreCase = true) || it.address.matchesReceiverNumber(query) }

internal fun ReceiverData.newSyncedSmsAlerts(previous: ReceiverData, rows: Collection<ReceivedSms>, now: Long,
                                            importStarted: Long? = null): List<ReceivedSms> {
    val earliest = if (importStarted == null && previous.smsImportComplete) now - 180_000
        else maxOf(now - 180_000, importStarted ?: return emptyList())
    val known = previous.messages.mapTo(mutableSetOf()) { it.id }
    val knownRows = previous.messages.mapNotNullTo(mutableSetOf()) { it.row }
    val fresh = rows.filter { it.direction == "in" && it.read != true && it.date in earliest..(now + 60_000) &&
        it.id !in known && it.row?.let(knownRows::contains) != true }
        .mapTo(mutableSetOf()) { it.id }
    return messages.filter { it.id in fresh && it.read != true && smsLocal.unread(it) }
}

internal data class ScheduledMessage(val id: String, val at: Long, val address: String, val state: String)

internal data class SmsReadRequest(val id: String, val read: Boolean, val ids: Set<String>) {
    fun applyTo(data: ReceiverData, applied: Set<String>): Pair<ReceiverData, Boolean> {
        val local = data.smsLocal
        val acknowledged = ids.filter { local.read[it] == read }.toSet()
        val accepted = acknowledged.intersect(applied)
        val messages = data.messages.map { if (it.id in accepted) it.copy(read = read) else it }
        val next = data.copy(messages = messages, smsLocal = local.copy(
            read = local.read - accepted, pending = local.pending - acknowledged))
        return next to (accepted != acknowledged)
    }
}

// Keep these patterns in sync with iPhone's SMSCode.
private val otpKeyword = Regex("""(?<![\p{L}\p{M}])(?:code|passcode|otp|pin|verification|کد(?:[‌ ]?(?:ورود|تأیید|تایید))?|رمز(?:[‌ ]?عبور)?|تحقق)(?![\p{L}\p{M}])""",
    RegexOption.IGNORE_CASE)
private val otpDigits = Regex("""(?<![\p{L}\p{M}\p{Nd}])([\p{Nd}]{4,8})(?![\p{L}\p{M}\p{Nd}])""")
private val otpAdjacent = Regex("""^\s*(?:is\b\s*)?[:：=–-]?\s*([A-Za-z0-9]{4,10})(?![\p{L}\p{M}\p{Nd}])""",
    RegexOption.IGNORE_CASE)
private val otpFormatting = Regex("""[\p{Cf}\u064B-\u065F]""")
private val persianOtp = Regex("""(?<![\p{L}\p{M}])(?:کد[ \t]*[:：]|(?:کد[ \t]*(?:ورود|ت[اأ]یید|تصدیق|احراز[ \t]*هویت|فعال[ \t]*سازی|اعتبار[ \t]*سنجی|امنیتی|یک[ \t]*بار[ \t]*مصرف)|رمز[ \t]*(?:ورود|پویا|موقت|یک[ \t]*بار[ \t]*مصرف))(?![\p{L}\p{M}])(?:[^\p{Nd}:：\r\n]{0,60}[:：]|[ \t]*(?:شما[ \t]*)?[-–=]?))\s*([\p{Nd}]{4,8})(?![\p{L}\p{M}\p{Nd}])""")
private val serviceOtp = Regex("""\A\s*(?:<#>\s*)?(?:(?:دیجی[ \t]*کالا|digikala|اسنپ!?|snapp!?)\s*[:：]?\s*\R[ \t]*([\p{Nd}]{4,8})|([\p{Nd}]{4,8})[ \t]*\R[ \t]*(?:دیجی[ \t]*کالا|digikala|اسنپ!?|snapp!?))\s*\z""",
    RegexOption.IGNORE_CASE)
private val nonLoginCode = Regex("""(?<![\p{L}\p{M}])کد[ \t]*(?:تخفیف|سفارش|رهگیری|پیگیری|مرسوله|پستی|معرفی|کالا)(?![\p{L}\p{M}])""")

private fun String.asciiOtpDigits() = codePoints().toArray().joinToString("") {
    val digit = Character.digit(it, 10)
    if (digit >= 0) digit.toString() else String(Character.toChars(it))
}

private fun smsNumbers(text: String) =
    otpDigits.findAll(text).filter { match ->
        val prefix = text.substring(0, match.range.first).trimEnd()
        prefix.isEmpty() || (prefix.last() != '+' &&
            Character.getType(prefix.codePointBefore(prefix.length)) != Character.CURRENCY_SYMBOL.toInt())
    }.map { it.groupValues[1].asciiOtpDigits() }

internal fun smsCode(text: String, allowAlphanumeric: Boolean = false): String? {
    if (SmsReaction.parse(text) != null) return null
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFC).replace(otpFormatting, "")
        .replace('ي', 'ی').replace('ك', 'ک')
    val labeled = persianOtp.findAll(normalized).map { it.groupValues[1].asciiOtpDigits() }.distinct().toList()
    if (labeled.isNotEmpty()) return labeled.singleOrNull()
    serviceOtp.matchEntire(normalized)?.let { return it.groupValues[1].ifEmpty { it.groupValues[2] }.asciiOtpDigits() }
    if (nonLoginCode.containsMatchIn(normalized)) return null
    val keywords = otpKeyword.findAll(normalized)
    if (keywords.firstOrNull() == null) return null
    val numbers = smsNumbers(normalized)
    if (!allowAlphanumeric) return numbers.distinct().toList().singleOrNull()
    val alphanumeric = keywords.mapNotNull { keyword ->
        otpAdjacent.find(normalized.substring(keyword.range.last + 1))?.groupValues?.get(1)
            ?.takeIf { it.any(Char::isLetter) && it.any(Char::isDigit) }
    }
    return (numbers + alphanumeric).distinct().toList().singleOrNull()
}

internal data class DomainSmsCode(val code: String, val domain: String, val embedded: Boolean)

internal fun String.smsCodeOriginLine() = lineSequence().filter(String::isNotBlank).lastOrNull()?.trim()
    ?.takeIf { it.startsWith("@") }

internal fun parseDomainSmsCode(line: String, localizedDigits: Boolean = false): DomainSmsCode? {
    val parts = line.split(Regex("""\s+"""))
    if (parts.size !in 2..3 || !parts[0].startsWith("@") || !parts[1].startsWith("#")) return null
    val dnsName = Regex("""(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?""")
    fun validHost(host: String) = host.length <= 253 && host.matches(dnsName)
    val host = parts[0].drop(1)
    val code = parts[1].drop(1).let { if (localizedDigits) it.asciiOtpDigits() else it }
    val embedded = parts.size == 3
    if (!validHost(host) || !code.matches(Regex("[A-Za-z0-9]{4,10}")) || code.none(Char::isDigit) ||
        (embedded && (parts[2].firstOrNull() !in listOf('%', '@') || !validHost(parts[2].drop(1))))) return null
    return DomainSmsCode(code, host.lowercase(), embedded)
}

internal fun smsCopyCode(text: String): String? {
    if (SmsReaction.parse(text) != null) return null
    text.smsCodeOriginLine()?.let {
        if (it.split(Regex("""\s+""")).drop(1).any { part -> part.startsWith("#") }) {
            return parseDomainSmsCode(it, localizedDigits = true)?.code
        }
    }
    return smsCode(text, allowAlphanumeric = true)
}

internal enum class SmsReaction(val phrase: String, val emoji: String, val label: Int) {
    LOVE("Loved", "❤️", R.string.sms_reaction_love),
    LIKE("Liked", "👍", R.string.sms_reaction_like),
    DISLIKE("Disliked", "👎", R.string.sms_reaction_dislike),
    LAUGH("Laughed at", "😂", R.string.sms_reaction_laugh),
    EMPHASIZE("Emphasized", "‼️", R.string.sms_reaction_emphasize),
    QUESTION("Questioned", "❓", R.string.sms_reaction_question);

    fun message(body: String) = "$phrase “$body”"

    companion object {
        fun parse(body: String): Pair<SmsReaction, String>? {
            for (reaction in entries) {
                val prefix = "${reaction.phrase} “"
                if (body.startsWith(prefix) && body.endsWith("”") && body.length > prefix.length + 1) {
                    return reaction to body.substring(prefix.length, body.length - 1)
                }
            }
            return null
        }
    }
}

internal fun Context.confirmSmsDeletion(ids: Set<String>, done: () -> Unit = {}) {
    if (!ReceiverState.canDeleteSms || !ReceiverState.connected) {
        android.widget.Toast.makeText(this, R.string.sms_delete_sender_setup, android.widget.Toast.LENGTH_LONG).show()
        return
    }
    if (ReceiverState.deletingSms) {
        android.widget.Toast.makeText(this, R.string.sms_delete_in_progress, android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val dialog = app.ezcall.android.ModalSheetBuilder(this).setTitle(R.string.sms_delete)
        .setMessage(R.string.sms_delete_sender_confirm)
        .setNegativeButton(android.R.string.cancel, null)
        .setDestructiveButton(R.string.sms_delete) { _, _ ->
            val started = ReceiverService.current?.deleteSms(ids) { success ->
                android.widget.Toast.makeText(this,
                    if (success) R.string.sms_deleted_sender else R.string.sms_delete_sender_failed,
                    android.widget.Toast.LENGTH_LONG).show()
                if (success) done()
            } == true
            if (!started) android.widget.Toast.makeText(this, R.string.sms_delete_sender_failed,
                android.widget.Toast.LENGTH_LONG).show()
        }
    dialog.show()
}

internal fun Context.copySms(text: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText(getString(R.string.r_messages), text)
    if (sensitive) clip.description.extras = android.os.PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}


internal class SmsNotificationAction : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val id = intent.getStringExtra("id") ?: return
        val service = ReceiverService.current
        if (!app.ezcall.android.PairKey(context).exists()) return
        if (intent.action == DECLINE) {
            val text = androidx.core.app.RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString() ?: return
            if (service?.declineWithSms(id, text) != true) {
                android.widget.Toast.makeText(context, R.string.r_decline_with_sms_failed, android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        if (service != null) {
            handle(context, intent, id, ReceiverState.data, service)
            return
        }
        // Without the service the vault must be read from disk; do it off the main thread.
        val app = context.applicationContext
        val pending = goAsync()
        ReceiverDiskIo.execute {
            try {
                val data = runCatching { ReceiverVault(app).load(removeScratch = false) }.getOrNull() ?: return@execute
                val sms = data.messages.firstOrNull { it.id == id && it.direction == "in" } ?: return@execute
                if (conversationKey(sms.address, data.country) in data.smsLocal.blocked) return@execute
                when (intent.action) {
                    READ -> {
                        val changed = app.saveSmsLocal { it.copy(read = it.read + (id to true),
                            pending = if (it.mirrorRead) it.pending + id else it.pending) }
                        if (changed != null) {
                            app.cancelSmsAlerts(setOf(id))
                            ReceiverDiskIo.onMain { publishOffline(changed) }
                        }
                    }
                    REPLY -> ReceiverDiskIo.onMain {
                        android.widget.Toast.makeText(app, R.string.sms_reply_unavailable, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun handle(context: Context, intent: android.content.Intent, id: String, data: ReceiverData, service: ReceiverService) {
        val sms = data.messages.firstOrNull { it.id == id && it.direction == "in" } ?: return
        if (conversationKey(sms.address, data.country) in data.smsLocal.blocked) return
        when (intent.action) {
            READ -> service.markSms(setOf(id), read = true)
            REPLY -> {
                val text = androidx.core.app.RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString() ?: return
                if (service.sendSms(sms.address, text, sim = sms.sim)) service.markSms(setOf(id), read = true)
                else android.widget.Toast.makeText(context, R.string.sms_reply_unavailable, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val READ = "app.ezcall.receiver.SMS_READ"
        const val REPLY = "app.ezcall.receiver.SMS_REPLY"
        const val DECLINE = "app.ezcall.receiver.CALL_DECLINE_SMS"
        const val TEXT = "smsReply"
    }
}

/** Shows data saved while the service is stopped, unless the service has since taken over. */
private fun publishOffline(data: ReceiverData) {
    if (ReceiverService.current != null) return
    ReceiverState.data = data
    ReceiverState.changed()
}

/**
 * Applies [transform] to the saved data on the calling thread and returns the saved result. Call it
 * only off the main thread and only while [ReceiverService] is stopped.
 */
internal fun Context.saveSmsLocal(transform: (SmsLocal) -> SmsLocal): ReceiverData? {
    val vault = ReceiverVault(this)
    return vault.locked {
        // Re-check under the vault lock: a queued offline write must not recreate files after unpair.
        if (!app.ezcall.android.PairKey(this).exists()) return@locked null
        val data = vault.load(removeScratch = false)
        if (!vault.writable) return@locked null
        val updated = transform(data.smsLocal)
        val suppressed = updated.suppressedSmsAlertIds(data.smsLocal, data.messages, data.country)
        val deleted = updated.deleted - data.smsLocal.deleted
        val changed = data.copy(smsLocal = updated, messages = data.messages.filterNot { it.id in deleted })
        val saved = runCatching { vault.save(changed) }.isSuccess
        if (saved) cancelSmsAlerts(suppressed + deleted)
        changed.takeIf { saved }
    }
}

internal fun Context.changeSmsLocal(transform: (SmsLocal) -> SmsLocal): Boolean {
    ReceiverService.current?.let { return it.editSmsLocal(transform) }
    if (!app.ezcall.android.PairKey(this).exists()) return false
    val app = applicationContext
    ReceiverDiskIo.execute {
        val changed = app.saveSmsLocal(transform)
        ReceiverDiskIo.onMain {
            if (changed != null) publishOffline(changed)
            else android.widget.Toast.makeText(app, R.string.r_save_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    return true
}

internal fun Context.markSmsLocal(ids: Set<String>, read: Boolean, manual: Boolean = true) {
    if (manual && !ReceiverState.data.smsLocal.mirrorRead) {
        android.widget.Toast.makeText(this, R.string.sms_read_local, android.widget.Toast.LENGTH_LONG).show()
    }
    ReceiverService.current?.let { it.markSms(ids, read, manual); return }
    val data = ReceiverState.data
    val changes = data.messages.filter { it.id in ids && it.direction == "in" &&
        (manual || data.smsLocal.unread(it) == read) }.associate { it.id to read }
    if (changes.isEmpty()) return
    changeSmsLocal { it.copy(read = it.read + changes, pending = if (it.mirrorRead) it.pending + changes.keys else it.pending) }
}
