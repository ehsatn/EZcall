package app.ezcall.receiver

import app.ezcall.android.CALL_HISTORY_LIMIT
import app.ezcall.android.PairKey
import app.ezcall.android.RecordingStore
import app.ezcall.android.RecordingVault
import app.ezcall.android.SmsCursor
import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.telephony.PhoneNumberUtils
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

internal data class ReceivedCall(val id: String, val address: String, val date: Long, val state: String,
                                 val kind: CallKind? = null,
                                 val control: RemoteCallControl? = null, val sim: Int? = null,
                                 val controlOffered: Boolean? = null, val duration: Int? = null)
internal enum class CallKind { INCOMING, OUTGOING, MISSED, REJECTED, BLOCKED }
internal data class ReceivedSms(val id: String, val address: String, val body: String, val date: Long, val direction: String,
                                 val row: Long? = null, val read: Boolean? = null, val confirmedRequest: String? = null,
                                 val delivered: Boolean? = null,
                                 val guardDecision: String? = null, val guardCategory: String? = null,
                                 val guardScore: Int? = null, val guardReasons: String? = null, val sim: Int? = null) {
    fun matchesSentCopy(copy: ReceivedSms, country: String): Boolean =
        direction == "out" && copy.direction == "out" && body == copy.body &&
            conversationKey(address, country) == conversationKey(copy.address, country) &&
            date in (copy.date - 1_000)..(copy.date + 60_000)
}
internal data class ReceivedContact(val id: String, val name: String, val numbers: List<String>,
                                    val contactKey: String? = null, val revision: String? = null,
                                    val deviceFavorite: Boolean? = null, val photo: String? = null) {
    val favoriteKey get() = contactKey ?: id
}

internal fun retainContactFavorites(previous: List<ReceivedContact>, next: List<ReceivedContact>,
                                    favorites: Set<String>): Set<String> {
    if (favorites.isEmpty()) return favorites
    val legacy = previous.filter { it.contactKey == null && it.id in favorites }.associateBy { it.id }
    val local = favorites.filterTo(mutableSetOf()) { it.startsWith(DEVICE_CONTACT_PREFIX) }
    return next.mapNotNullTo(local) { contact ->
        val former = legacy[contact.id]
        contact.favoriteKey.takeIf { it in favorites ||
            former?.name == contact.name && former.numbers.toSet() == contact.numbers.toSet() }
    }
}

internal fun normalizedNumber(value: String) = value.trim().map {
    it.digitToIntOrNull()?.let { digit -> '0' + digit } ?: it
}.joinToString("")

private val dialNumber = Regex("[+]?[0-9*#][0-9*#,;]{0,63}")

internal fun receiverDialNumber(value: String): String? = normalizedNumber(value)
    .filterNot { Character.isSpaceChar(it) || it in "-()." }.takeIf {
        dialNumber.matches(it) && it.any(Char::isDigit) && (!it.startsWith('+') || it.count(Char::isDigit) >= 7)
    }

internal fun smsRecipient(address: String): String? = normalizedNumber(address)
    .filterNot { Character.isSpaceChar(it) || it in "-()." }.takeIf { smsNumber.matches(it) }
    ?.let { iranianInternationalMobile(it) ?: it }

private fun iranianInternationalMobile(number: String): String? {
    val national = when {
        number.startsWith("+98") -> number.drop(3)
        number.startsWith("0098") -> number.drop(4)
        else -> return null
    }.removePrefix("0")
    return if (national.length == 10 && national.startsWith('9')) "+98$national" else null
}

internal fun iranianThreadKey(number: String, country: String): String? {
    if ((country.isEmpty() || country.equals("IR", ignoreCase = true)) &&
        number.length == 11 && number.startsWith("09") && number.all { it in '0'..'9' }) {
        return "+98" + number.drop(1)
    }
    return iranianInternationalMobile(number)
}

private val smsNumber = Regex("\\+?[0-9]{7,15}")
internal fun conversationKey(address: String, country: String = ""): String {
    val number = smsRecipient(address) ?: return address.trim()
    if (number.startsWith('+')) return number
    iranianThreadKey(number, country)?.let { return it }
    if (country.isEmpty()) return number
    return PhoneNumberUtils.formatNumberToE164(number, country) ?: number
}

internal data class SmsAttempt(val sms: ReceivedSms, val detail: String, val syncedID: String? = null)
internal const val SMS_CHECKING = "Checking SMS status on the sending phone…"
internal const val SMS_UNCONFIRMED = "No SMS confirmation received. Check the sending phone before retrying."
internal const val SMS_NOT_SENT = "Not sent. Try again."

internal fun reconcileAttempts(attempts: List<SmsAttempt>, before: List<ReceivedSms>, after: List<ReceivedSms>,
                              country: String = ""): List<SmsAttempt> {
    if (attempts.isEmpty()) return attempts
    val known = before.mapTo(mutableSetOf()) { it.id }
    val added = after.filter { it.direction == "out" && it.id !in known }.sortedBy { it.date }.toMutableList()
    val confirmed = after.mapNotNull { sms -> sms.confirmedRequest?.let { it to sms.id } }.toMap()
    return attempts.map { attempt ->
        confirmed[attempt.sms.id]?.let { return@map attempt.copy(syncedID = it) }
        val awaitingCopy = attempt.detail == "Sending SMS…" || attempt.detail == "SMS sent." ||
            attempt.detail == SMS_CHECKING || attempt.detail == SMS_UNCONFIRMED
        val match = if (attempt.syncedID == null && awaitingCopy) added.firstOrNull {
            it.confirmedRequest == null && !it.id.startsWith("sent:") && it.matchesSentCopy(attempt.sms, country)
        } else null
        if (match == null) attempt else {
            added.remove(match)
            attempt.copy(syncedID = match.id)
        }
    }
}

internal fun mergeSms(latest: Collection<ReceivedSms>, earlier: Collection<ReceivedSms>, keepHistory: Boolean = false): List<ReceivedSms> {
    val byID = linkedMapOf<String, ReceivedSms>()
    for (sms in latest + earlier) {
        val first = byID[sms.id]
        if (first == null) {
            byID[sms.id] = sms
        } else {
            val chosen = if (first.row == null && sms.row != null) sms else first
            byID[sms.id] = chosen.copy(read = chosen.read ?: first.read ?: sms.read,
                delivered = first.delivered ?: sms.delivered,
                confirmedRequest = first.confirmedRequest ?: sms.confirmedRequest,
                guardDecision = chosen.guardDecision ?: first.guardDecision ?: sms.guardDecision,
                guardCategory = chosen.guardCategory ?: first.guardCategory ?: sms.guardCategory,
                guardScore = chosen.guardScore ?: first.guardScore ?: sms.guardScore,
                sim = chosen.sim ?: first.sim ?: sms.sim,
                guardReasons = chosen.guardReasons ?: first.guardReasons ?: sms.guardReasons)
        }
    }
    val messages = byID.values.sortedByDescending { it.date }
    return if (keepHistory) messages else messages.take(100)
}

private val smsDigest = Regex("[a-f0-9]{64}")

internal data class SmsDeletionReceipt(val id: String, val row: Long, val legacy: String?) {
    fun matches(sms: ReceivedSms): Boolean =
        (id == sms.id || legacy == sms.id) && (sms.row == null || row == sms.row)
}

internal fun JSONObject.smsDeletionReceipts(limit: Int): List<SmsDeletionReceipt>? {
    if (!has("rows")) return emptyList()
    val rows = optJSONArray("rows") ?: return null
    if (rows.length() > limit) return null
    return (0 until rows.length()).map { index ->
        val item = rows.optJSONObject(index) ?: return null
        val id = (item.opt("id") as? String)?.takeIf(smsDigest::matches) ?: return null
        val row = when (val value = item.opt("row")) {
            is Int -> value.toLong()
            is Long -> value
            else -> return null
        }
        val legacy = (item.opt("legacy") as? String)?.takeIf(smsDigest::matches)
        if (row <= 0 || !item.isNull("legacy") && legacy == null) return null
        SmsDeletionReceipt(id, row, legacy)
    }
}

internal fun JSONObject.smsDeletionIDs(): Set<String>? {
    val rows = optJSONArray("ids") ?: return null
    if (rows.length() !in 1..100) return null
    return buildSet {
        for (index in 0 until rows.length()) {
            val id = (rows.opt(index) as? String)?.takeIf(smsDigest::matches) ?: return null
            add(id)
        }
    }
}

internal data class ReceiverData(
    val calls: List<ReceivedCall> = emptyList(),
    val messages: List<ReceivedSms> = emptyList(),
    val contacts: List<ReceivedContact> = emptyList(),
    val country: String = "",
    val smsCursor: SmsCursor? = null,
    val contactsVersion: String? = null,
    val smsWorkflow: Boolean = false,
    val smsLocal: SmsLocal = SmsLocal(),
    val favoriteContacts: Set<String> = emptySet(),
    val importedCalls: List<ReceivedCall> = emptyList(),
    val smsImportComplete: Boolean = false,
    val callHistoryVersion: String? = null,
    val deviceContacts: List<ReceivedContact> = emptyList(),
) {
    val directory: List<ReceivedContact> get() = contacts + deviceContacts

    fun isFavorite(contact: ReceivedContact) = contact.deviceFavorite ?: (contact.favoriteKey in favoriteContacts)

    fun withDeviceContacts(contacts: List<ReceivedContact>): ReceiverData {
        val migrated = contacts.filter { it.deviceFavorite != null }.mapTo(mutableSetOf()) { it.id }
        return copy(deviceContacts = contacts, favoriteContacts = favoriteContacts - migrated)
    }

    val recentCalls: List<ReceivedCall> by lazy {
        val remaining = calls.toMutableList()
        for (history in importedCalls) {
            if (history.address.isBlank()) continue
            val number = conversationKey(history.address, country)
            val index = remaining.indices.filter {
                val live = remaining[it]
                live.state == "ended" && conversationKey(live.address, country) == number &&
                    (live.kind == null || (live.kind == CallKind.OUTGOING) == (history.kind == CallKind.OUTGOING)) &&
                    kotlin.math.abs(live.date - history.date) <= 15_000
            }.minByOrNull { kotlin.math.abs(remaining[it].date - history.date) }
            if (index != null) remaining.removeAt(index)
        }
        (remaining + importedCalls).sortedByDescending { it.date }
    }

    fun retainSharedData(texts: Boolean?, contacts: Boolean?): ReceiverData {
        var retained = this
        if (texts == false) {
            retained = retained.copy(messages = emptyList(), smsCursor = null, smsWorkflow = false, smsLocal = SmsLocal(),
                smsImportComplete = false)
        }
        if (contacts == false) {
            retained = retained.copy(contacts = emptyList(), contactsVersion = null,
                favoriteContacts = favoriteContacts.filterTo(mutableSetOf()) { it.startsWith(DEVICE_CONTACT_PREFIX) })
        }
        return retained
    }

    fun withoutRevokedData(revoked: Int): ReceiverData {
        val retained = retainSharedData(false.takeIf { revoked and REVOKE_SMS != 0 },
            false.takeIf { revoked and REVOKE_CONTACTS != 0 })
        return if (revoked and REVOKE_CALL_HISTORY != 0) {
            retained.copy(importedCalls = emptyList(), callHistoryVersion = null)
        } else retained
    }

    fun closeCallHistory(active: String = "", matching: String? = null): ReceiverData {
        fun shouldClose(call: ReceivedCall) =
            call.state != "ended" && call.id != active && (matching == null || call.id == matching)
        if (calls.none(::shouldClose)) return this
        return copy(calls = calls.map { if (shouldClose(it)) it.copy(state = "ended") else it })
    }

    fun deletingSms(ids: Set<String>, receipts: Collection<SmsDeletionReceipt> = emptyList()): ReceiverData {
        if (ids.isEmpty()) return this
        val exact = (ids - smsLocal.deletedRows.keys).toMutableSet()
        val cached = messages.associateBy { it.id }
        val qualified = smsLocal.deletedRows.toMutableMap()
        fun recordRow(id: String, row: Long) {
            qualified[id] = qualified[id].orEmpty() + row
        }
        for (receipt in receipts) {
            if (receipt.id !in ids) continue
            if (receipt.legacy == receipt.id || cached[receipt.id]?.row?.let { it != receipt.row } == true ||
                receipt.id in qualified) {
                exact.remove(receipt.id)
                recordRow(receipt.id, receipt.row)
            }
            if (receipt.legacy != null && receipt.legacy != receipt.id) recordRow(receipt.legacy, receipt.row)
        }
        val local = smsLocal.deleting(exact).copy(deletedRows = qualified)
        val removed = messages.filter(local::isDeleted).mapTo(mutableSetOf()) { it.id }
        if (removed.isEmpty() && local == smsLocal) return this
        return copy(messages = messages.filterNot(local::isDeleted), smsLocal = local.copy(
            read = local.read - removed, pending = local.pending - removed, starred = local.starred - removed,
            guardAllowed = local.guardAllowed - removed))
    }

    fun mergeSmsPage(messages: Collection<ReceivedSms>, cursor: SmsCursor?): ReceiverData {
        val incoming = messages.filterNot(smsLocal::isDeleted)
        val aliases = this.messages.filter { it.row != null && it.id in smsLocal.deletedRows }.associateBy { it.row }
        val replaced = mutableMapOf<String, ReceivedSms>()
        val updated = incoming.map { sms ->
            val old = aliases[sms.row]
            if (old == null || old.id == sms.id || old.date != sms.date || old.address != sms.address ||
                old.body != sms.body || old.direction != sms.direction) sms
            else {
                replaced[old.id] = sms
                sms.copy(confirmedRequest = sms.confirmedRequest ?: old.confirmedRequest, read = sms.read ?: old.read,
                    guardDecision = sms.guardDecision ?: old.guardDecision,
                    guardCategory = sms.guardCategory ?: old.guardCategory,
                    guardScore = sms.guardScore ?: old.guardScore,
                    sim = sms.sim ?: old.sim,
                    guardReasons = sms.guardReasons ?: old.guardReasons)
            }
        }
        val merged = mergeSms(updated, this.messages.filterNot { it.id in replaced || smsLocal.isDeleted(it) }, keepHistory = true)
        var local = smsLocal
        for ((old, replacement) in replaced) {
            val id = replacement.id
            val read = local.read[old]?.takeIf { id !in local.read }?.let { mapOf(id to it) }.orEmpty()
            val allowed = if (old in local.guardAllowed) local.guardAllowed - old + id else local.guardAllowed
            local = local.copy(read = (local.read - old) + read,
                pending = if (old in local.pending) local.pending - old + id else local.pending,
                starred = if (old in local.starred) local.starred - old + id else local.starred,
                guardAllowed = allowed)
        }
        val keepAll = cursor != null || smsWorkflow
        val provisional = merged.asReversed().filter { it.direction == "out" && it.id.startsWith("sent:") }
        if (provisional.isEmpty()) {
            val retained = if (keepAll) merged else merged.take(100)
            val allowed = if (keepAll) local.guardAllowed
            else pruneGuardAllowed(local.guardAllowed, retained, local)
            return copy(messages = retained, smsCursor = cursor,
                smsLocal = if (allowed == local.guardAllowed) local else local.copy(guardAllowed = allowed))
        }

        val copiesByID = mutableMapOf<String, String>()
        val matchedRequests = mutableMapOf<String, String>()
        val available = merged.filter {
            it.direction == "out" && (it.row != null || it.read != null) &&
                it.confirmedRequest == null && !it.id.startsWith("sent:")
        }.toMutableList()
        for (copy in provisional) {
            val match = available.filter { it.matchesSentCopy(copy, country) }
                .minByOrNull { kotlin.math.abs(it.date - copy.date) } ?: continue
            available.remove(match)
            copiesByID[copy.id] = match.id
            matchedRequests[match.id] = copy.confirmedRequest ?: copy.id.removePrefix("sent:")
        }

        val reconciled = merged.filterNot { it.id in copiesByID }.map { sms ->
            matchedRequests[sms.id]?.let { sms.copy(confirmedRequest = it) } ?: sms
        }
        val retained = if (keepAll) reconciled else reconciled.take(100)
        val starred = local.starred.mapTo(mutableSetOf()) { copiesByID[it] ?: it }
        val mappedAllowed = local.guardAllowed.mapTo(mutableSetOf()) { copiesByID[it] ?: it }
        val allowed = if (keepAll) mappedAllowed else pruneGuardAllowed(mappedAllowed, retained, local)
        return copy(messages = retained, smsCursor = cursor,
            smsLocal = local.copy(starred = starred, guardAllowed = allowed))
    }

    /**
     * Drops IDs that are no longer present after an unpaged merge trims to the newest 100 messages,
     * while carrying an allowed old ID over to a retained message that shares its deleted row alias.
     */
    private fun pruneGuardAllowed(
        allowed: Set<String>,
        retained: List<ReceivedSms>,
        local: SmsLocal,
    ): Set<String> {
        if (allowed.isEmpty()) return allowed
        val retainedIds = retained.mapTo(HashSet()) { it.id }
        if (retainedIds.containsAll(allowed)) return allowed
        val rowIds = HashMap<Long, String>()
        for (sms in retained) {
            val row = sms.row ?: continue
            rowIds.putIfAbsent(row, sms.id)
        }
        val result = HashSet<String>(minOf(allowed.size, retainedIds.size))
        for (id in allowed) {
            if (id in retainedIds) {
                result.add(id)
                continue
            }
            val aliases = local.deletedRows[id] ?: continue
            for (row in aliases) {
                val mapped = rowIds[row]
                if (mapped != null) {
                    result.add(mapped)
                    break
                }
            }
        }
        return result
    }

    private val contactsByNumber by lazy {
        buildMap {
            for (contact in directory) if (contact.name.isNotBlank()) {
                for (number in contact.numbers) putIfAbsent(conversationKey(number, country), contact)
            }
        }
    }

    fun photo(number: String) = contactsByNumber[conversationKey(number, country)]?.photo

    fun name(number: String, unknown: String): String {
        if (number.isBlank()) return unknown
        return contactsByNumber[conversationKey(number, country)]?.name?.takeIf(String::isNotBlank) ?: number
    }
}

internal fun JSONObject.call(saved: Boolean = false): ReceivedCall? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val state = optString("state").takeIf { it in setOf("ringing", "dialing", "active", "held", "ended") } ?: return null
    // Older Senders can still offer a simulated test call. It is no longer supported, so it is ignored.
    if (optBoolean("simulated")) return null
    return ReceivedCall(id, optString("address").take(128), optLong("date"), state,
        when {
            saved -> CallKind.entries.firstOrNull { it.name == optString("kind") }
            optString("direction") == "in" && optString("disposition") == "rejected" -> CallKind.REJECTED
            optString("direction") == "in" && optString("disposition") == "blocked" -> CallKind.BLOCKED
            optBoolean("missed") -> CallKind.MISSED
            optString("direction") == "in" -> CallKind.INCOMING
            optString("direction") == "out" -> CallKind.OUTGOING
            else -> null
        },
        if (!saved && optBoolean("managed")) {
            val owner = optString("owner").takeIf { it in setOf("sender", "receiver", "other") } ?: return null
            RemoteCallControl(owner, optBoolean("hold"), optBoolean("take"), optBoolean("incoming"))
        } else null, if (!saved) app.ezcall.android.SimRoutes.subscriptionID(opt("sim")) else null,
        if (saved) null else opt("call_control") as? Boolean, optInt("duration", -1).takeIf { it in 0..604_800 })
}

internal fun JSONObject.sms(): ReceivedSms? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val direction = optString("direction").takeIf { it == "in" || it == "out" } ?: return null
    return ReceivedSms(id, optString("address").take(128), optString("body").take(16_384), optLong("date"), direction,
        optLong("row", -1).takeIf { it > 0 }, opt("read") as? Boolean,
        delivered = opt("delivered") as? Boolean,
        guardDecision = (opt("guardDecision") as? String)?.takeIf { it in setOf("HAM", "SPAM", "REVIEW") },
        guardCategory = (opt("guardCategory") as? String)?.takeIf { it.length in 1..32 },
        guardScore = (opt("guardScore") as? Number)?.toInt()?.takeIf { it in 0..100 },
        sim = app.ezcall.android.SimRoutes.subscriptionID(opt("sim")),
        guardReasons = (opt("guardReasons") as? String)?.take(256))
}

internal fun JSONObject.contact(): ReceivedContact? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val values = optJSONArray("numbers") ?: return null
    val numbers = (0 until minOf(values.length(), 32)).mapNotNull {
        (values.opt(it) as? String)?.take(128)?.takeIf(String::isNotBlank)
    }
    return ReceivedContact(id, optString("name").take(256), numbers, digest("contactKey"), digest("revision"),
        photo = (opt("photo") as? String)?.takeIf { it.length in 4..2048 })
}

private fun JSONObject.digest(field: String) = (opt(field) as? String)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }

internal fun <T> JSONArray.read(limit: Int, parse: (JSONObject) -> T?): List<T> =
    (0 until minOf(limit, length())).mapNotNull { optJSONObject(it)?.let(parse) }

/**
 * Coalesces vault writes so that only the newest snapshot is written. A full save supersedes a queued
 * call-journal update, and completion callbacks run only after a successful write.
 */
internal class ReceiverPersistQueue {
    private var pending: ReceiverData? = null
    private var full = false
    private var scheduled = false
    private val callbacks = mutableListOf<() -> Unit>()

    /** Stores [data] as the next write. Returns true when the caller must schedule [drain]. */
    @Synchronized
    fun offer(data: ReceiverData, full: Boolean, afterSaved: (() -> Unit)? = null): Boolean {
        pending = data
        this.full = this.full || full
        afterSaved?.let(callbacks::add)
        if (scheduled) return false
        scheduled = true
        return true
    }

    fun drain(write: (ReceiverData, Boolean) -> Unit, failed: (Exception) -> Unit) {
        while (true) {
            val next: Triple<ReceiverData, Boolean, List<() -> Unit>> = synchronized(this) {
                val data = pending
                if (data == null) {
                    scheduled = false
                    return
                }
                pending = null
                val wantsFull = full
                full = false
                val done = callbacks.toList()
                callbacks.clear()
                Triple(data, wantsFull, done)
            }
            try {
                next.first.let { write(it, next.second) }
                next.third.forEach { runCatching(it) }
            } catch (error: Exception) {
                failed(error)
            }
        }
    }

    @Synchronized
    fun clear() {
        pending = null
        full = false
        callbacks.clear()
    }
}

internal class ReceiverVault(private val context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("relay.json"))
    private val callJournal = AtomicFile(context.noBackupFilesDir.resolve("relay-live-calls.json"))
    private val requests = context.getSharedPreferences("receiver-requests", Context.MODE_PRIVATE)
    private val atRest by lazy { ReceiverAtRest(context) }

    @Volatile private var unreadable = false
    @Volatile private var generation: String? = null

    /** False when an existing vault could not be read; it must not be overwritten. */
    val writable get() = !unreadable

    /** Runs [action] while no other vault instance in this process reads or writes the files. */
    fun <T> locked(action: () -> T): T = synchronized(LOCK, action)

    private fun JSONObject.storedFavoriteContacts(): Set<String> =
        optJSONArray("favoriteContacts")?.let { favorites ->
            (0 until minOf(favorites.length(), 5_000 + DEVICE_CONTACT_LIMIT))
                .mapNotNull { (favorites.opt(it) as? String)?.take(128) }.toSet()
        }.orEmpty()

    /**
     * Reads the saved data. Only the service, which owns sync scratch files, should pass
     * [removeScratch] so that a reader elsewhere cannot delete a sync in progress.
     */
    fun load(removeScratch: Boolean = true): ReceiverData = synchronized(LOCK) { loadLocked(removeScratch) }

    private fun loadLocked(removeScratch: Boolean): ReceiverData = try {
        generation = null
        if (removeScratch) runCatching { removePreparedSyncs() }
        val stored = file.readAtRest(atRest)
        val value = JSONObject(stored.bytes.toString(Charsets.UTF_8))
        generation = value.opt("generation") as? String
        val journalStored = runCatching { callJournal.readAtRest(atRest) }.getOrNull()
        if (journalStored != null && !journalStored.sealed) {
            runCatching {
                callJournal.writeAtRest(atRest, journalStored.bytes)
                callJournal.removeLegacyBackups()
            }
        }
        val journal = generation?.let { current ->
            journalStored?.let { JSONObject(it.bytes.toString(Charsets.UTF_8)) }
                ?.takeIf { it.optString("generation") == current }
        }
        val favorites = value.storedFavoriteContacts()
        val deviceStore = DeviceContactsStore(context)
        val deviceContacts = runCatching { deviceStore.migrateFavorites(favorites) }.getOrElse { deviceStore.loadOrEmpty() }
        val data = ReceiverData(
            (journal?.optJSONArray("calls") ?: value.getJSONArray("calls")).read(100) { it.call(saved = true) },
            value.getJSONArray("messages").let { it.read(it.length()) { row ->
                row.sms()?.copy(confirmedRequest = row.opt("confirmedRequest") as? String)
            } },
            value.getJSONArray("contacts").read(5_000, JSONObject::contact), value.optString("country"),
            (value.opt("smsCursor") as? String)?.let(SmsCursor::decode), value.opt("contactsVersion") as? String,
            value.optBoolean("smsWorkflow"), SmsLocal.decode(value.optJSONObject("smsLocal")).normalizedThreads(value.optString("country")),
            favorites, value.optJSONArray("importedCalls")?.read(CALL_HISTORY_LIMIT) { it.call(saved = true) }.orEmpty(),
            value.optBoolean("smsImportComplete"), value.opt("callHistoryVersion") as? String
        ).withDeviceContacts(deviceContacts).withoutRevokedData(revokedData())
        if (!stored.sealed) runCatching {
            file.writeAtRest(atRest, stored.bytes)
            file.removeLegacyBackups()
        }
        data
    } catch (_: java.io.FileNotFoundException) {
        // A missing file is a new installation. A present but inaccessible file must survive.
        unreadable = file.baseFile.exists()
        ReceiverData(deviceContacts = DeviceContactsStore(context).loadOrEmpty())
    } catch (_: Exception) {
        unreadable = true
        ReceiverData(deviceContacts = DeviceContactsStore(context).loadOrEmpty())
    }

    private fun storedCalls(calls: List<ReceivedCall>) = JSONArray(calls.map {
        JSONObject().put("id", it.id).put("address", it.address).put("date", it.date)
            .put("state", "ended").put("kind", it.kind?.name).put("duration", it.duration)
    })

    fun save(data: ReceiverData): Unit = synchronized(LOCK) {
        check(!unreadable)
        val nextGeneration = UUID.randomUUID().toString()
        write(file, encode(data, nextGeneration))
        generation = nextGeneration
        callJournal.delete()
    }

    class PreparedSync internal constructor(val file: File, val stream: FileOutputStream, val generation: String) {
        fun discard() {
            runCatching { stream.close() }
            file.delete()
        }
    }

    fun beginSyncSave(): PreparedSync {
        check(!unreadable)
        val scratch = File.createTempFile("relay-sync-", ".tmp", context.noBackupFilesDir)
        try {
            return PreparedSync(scratch, FileOutputStream(scratch), UUID.randomUUID().toString())
        } catch (error: Exception) {
            scratch.delete()
            throw error
        }
    }

    fun prepareSyncSave(data: ReceiverData, prepared: PreparedSync) {
        prepared.stream.use { stream ->
            stream.write(atRest.encrypt(encode(data, prepared.generation).toString().toByteArray(Charsets.UTF_8)))
            stream.fd.sync()
        }
    }

    fun commitSyncSave(prepared: PreparedSync): Unit = synchronized(LOCK) {
        val base = file.baseFile
        Os.rename(prepared.file.path, base.path)
        // AtomicFile would restore a stale backup over the renamed file on the next read.
        for (stale in listOf(base.resolveSibling("${base.name}.bak"), base.resolveSibling("${base.name}.new"))) {
            check(stale.delete() || !stale.exists())
        }
        syncDirectory(base.parentFile)
        generation = prepared.generation
        callJournal.delete()
    }

    private fun syncDirectory(directory: File?) {
        directory ?: return
        runCatching {
            val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        }
    }

    private fun removePreparedSyncs() {
        context.noBackupFilesDir.listFiles { _, name ->
            name.startsWith("relay-sync-") && name.endsWith(".tmp")
        }?.forEach { check(it.delete() || !it.exists()) }
    }

    private fun encode(data: ReceiverData, nextGeneration: String): JSONObject =
        JSONObject()
            .put("generation", nextGeneration)
            .put("country", data.country)
            .put("smsWorkflow", data.smsWorkflow).put("smsLocal", data.smsLocal.encode())
            .put("smsImportComplete", data.smsImportComplete)
            .put("smsCursor", data.smsCursor?.encode())
            .put("contactsVersion", data.contactsVersion)
            .put("favoriteContacts", JSONArray(data.favoriteContacts.toList()))
            .put("calls", storedCalls(data.calls))
            .put("importedCalls", storedCalls(data.importedCalls))
            .put("callHistoryVersion", data.callHistoryVersion)
            .put("messages", JSONArray(data.messages.map {
                JSONObject().put("id", it.id).put("address", it.address)
                    .put("date", it.date).put("direction", it.direction).put("body", it.body)
                    .put("row", it.row).put("read", it.read).put("confirmedRequest", it.confirmedRequest)
                    .put("delivered", it.delivered)
                    .apply {
                        if (it.guardDecision != null) put("guardDecision", it.guardDecision)
                        if (it.guardCategory != null) put("guardCategory", it.guardCategory)
                        if (it.guardScore != null) put("guardScore", it.guardScore)
                        if (it.sim != null) put("sim", it.sim)
                        if (it.guardReasons != null) put("guardReasons", it.guardReasons)
                    }
            }))
            .put("contacts", JSONArray(data.contacts.map {
                JSONObject().put("id", it.id).put("name", it.name).put("numbers", JSONArray(it.numbers))
                    .put("contactKey", it.contactKey).put("revision", it.revision).put("photo", it.photo)
            }))
    fun saveLiveCalls(data: ReceiverData) {
        synchronized(LOCK) {
            check(!unreadable)
            val current = generation ?: return save(data)
            write(callJournal, JSONObject().put("generation", current).put("calls", storedCalls(data.calls)))
        }
    }

    private fun write(destination: AtomicFile, value: JSONObject) {
        destination.writeAtRest(atRest, value.toString().toByteArray(Charsets.UTF_8))
    }

    fun pendingSms(): String? = requests.getString("pendingSms", null)?.takeIf {
        runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
    }

    fun savePendingSms(id: String?) {
        check(requests.edit().putString("pendingSms", id).commit())
    }

    fun revokedData() = requests.getInt("revokedData", 0)

    fun saveRevokedData(revoked: Int) {
        check(requests.edit().putInt("revokedData", revoked).commit())
    }

    fun clear(): Unit = synchronized(LOCK) {
        val legacyFavorites = runCatching {
            JSONObject(file.readAtRest(atRest).bytes.toString(Charsets.UTF_8)).storedFavoriteContacts()
        }.getOrDefault(emptySet())
        if (legacyFavorites.any { it.startsWith(DEVICE_CONTACT_PREFIX) }) {
            runCatching { DeviceContactsStore(context).migrateFavorites(legacyFavorites) }
        }
        removePreparedSyncs()
        for (destination in listOf(callJournal, file)) {
            destination.delete()
            val base = destination.baseFile
            check(listOf(base, base.resolveSibling("${base.name}.new"), base.resolveSibling("${base.name}.bak"))
                .none { it.exists() })
        }
        generation = null
        savePendingSms(null)
        saveRevokedData(0)
        unreadable = false
    }

    private companion object {
        val LOCK = Any()
    }
}

internal const val REVOKE_SMS = 1
internal const val REVOKE_CONTACTS = 2
internal const val REVOKE_CALL_HISTORY = 4

/** Removes relayed data, imported device contacts and the at-rest key, continuing after a partial failure. */
internal fun Context.clearStoredReceiverData(vault: ReceiverVault, key: PairKey) {
    val failures = mutableListOf<Throwable>()
    fun attempt(task: () -> Unit) {
        try {
            task()
        } catch (error: Throwable) {
            failures += error
        }
    }
    attempt { vault.clear() }
    attempt { key.forget() }
    attempt { DeviceContactsStore(this).clear() }
    attempt { RecordingStore.get(this).clearAll() }
    attempt { RecordingVault.forget(this) }
    attempt { ReceiverAtRest.forget(this) }
    failures.firstOrNull()?.let { throw it }
}

internal fun senderBatteryTier(level: Int) = when {
    level <= 10 -> 2
    level <= 20 -> 1
    else -> 0
}

internal fun ReceiverData.replyLine(number: String): Int? {
    val key = conversationKey(number, country)
    if (key.isBlank()) return null
    return messages.asSequence().filter { it.direction == "in" && conversationKey(it.address, country) == key }
        .maxByOrNull { it.date }?.sim
}

internal fun batteryAlertStep(level: Int, threshold: Int): Int = when {
    threshold == 0 -> senderBatteryTier(level)
    threshold < 0 || level !in 0..threshold -> 0
    else -> 1 + (threshold - level) / 5
}
