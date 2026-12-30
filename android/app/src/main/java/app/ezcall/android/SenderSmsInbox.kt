package app.ezcall.android

import android.Manifest.permission
import android.app.AppOpsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.os.Process
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal class SenderSmsInbox(private val context: Context) {
    private fun isDefaultSmsApp() = Telephony.Sms.getDefaultSmsPackage(context) == context.packageName

    fun readGeneration() = deletionPreferences(context).getString("sms_read_generation", null)

    @Suppress("DEPRECATION")
    private fun hasSmsWriteOp() = context.getSystemService(AppOpsManager::class.java)
        .checkOpNoThrow("android:write_sms", Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED

    fun hasWriteAccess(): Boolean = Feature.SMS.active(context) && context.hasPermission(permission.READ_SMS) &&
        (isDefaultSmsApp() || hasSmsWriteOp())

    fun hasDeleteAccess() = hasWriteAccess()

    fun canDelete() = deletionEnabled(context) && hasDeleteAccess()

    fun canMirrorRead(): Boolean = hasWriteAccess() && mirrorSmsRead(readStatePreference(), isDefaultSmsApp())

    private fun readStatePreference(): Boolean? = deletionPreferences(context).let {
        if (it.contains(REMOTE_SMS_READ)) it.getBoolean(REMOTE_SMS_READ, false) else null
    }

    fun canTryWirelessAccess() = WirelessPairing.isPaired(context) ||
        (LocalAdb.hasKey() && LocalAdb.hasVerifiedSetup(context))

    fun requestWriteAccess(connectPort: Int? = null, root: Boolean = false): SmsDeleteGrant {
        if (root) {
            require(connectPort == null)
            return grantSmsRootAccess({ CallAudio.Setup.grantSmsWrite(context) }, ::hasWriteAccess)
        }
        val shizuku: (() -> Unit)? = if (connectPort == null && ShizukuAudioLauncher.authorized()) {
            { ShizukuAudioLauncher.grantSmsDeletion(context) }
        } else null
        val wireless: (() -> Unit)? = if (canTryWirelessAccess()) {
            { LocalAdb.shell(context, deleteAccessCommand(context.packageName, Process.myUid()), connectPort) }
        } else null
        return grantSmsDeleteAccess(shizuku, wireless, connectPort == null, ::hasWriteAccess)
    }

    private val deletionReceipts = context.getSharedPreferences("sms_deletion_receipts", Context.MODE_PRIVATE)
    private val identityPreferences by lazy { context.getSharedPreferences("sms_identities", Context.MODE_PRIVATE) }
    private val identities by lazy { mutableMapOf<String, SmsIdentity>() }

    data class Deletion(val id: String, val legacyAlias: String? = null, val row: Long? = null) {
        fun packet() = JSONObject().put("id", id).put("row", row).put("legacy", legacyAlias)
    }

    fun confirmedDeletion(id: String, row: Long? = null) = deletionReceipt(id, row) != null

    fun deletionReceipt(id: String, row: Long? = null): Deletion? {
        if (!SMS_ID.matches(id) || !canDelete()) return null
        if (deletionReceipts.contains(id)) {
            val receipt = decodeDeletion(id, runCatching { deletionReceipts.getString(id, null) }.getOrNull())
            if (row == null && receipt.legacyAlias != id || receipt.row == null || row == receipt.row) return receipt
        }
        return row?.let {
            deletionReceipts.all.entries.firstNotNullOfOrNull { (key, value) ->
                decodeDeletion(key, value).takeIf { receipt -> receipt.row == row && receipt.legacyAlias == id }
            }
        }
    }

    fun deletions(): List<Deletion> = deletionReceipts.all.entries
        .filter { SMS_ID.matches(it.key) }.sortedByDescending { receiptDate(it.value) }.take(HISTORY)
        .map { (id, value) -> decodeDeletion(id, value) }

    private fun decodeDeletion(id: String, value: Any?): Deletion {
        val parts = (value as? String)?.split(':', limit = 3)
        val row = parts?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }
        val legacy = parts?.getOrNull(2)?.takeIf(SMS_ID::matches)
        return Deletion(id, legacy, row)
    }

    fun rememberDeletions(deletions: Collection<Deletion>) {
        val receipts = deletionReceipts.all
        val editor = deletionReceipts.edit()
        val now = System.currentTimeMillis()
        val ids = deletions.mapTo(mutableSetOf()) { it.id }
        val evict = (receipts.size + ids.count { it !in receipts } - HISTORY).coerceAtLeast(0)
        if (evict > 0) receipts.entries.filterNot { it.key in ids }.sortedBy { receiptDate(it.value) }
            .take(evict).forEach { editor.remove(it.key) }
        deletions.forEach {
            if (it.row == null) editor.putLong(it.id, now)
            else editor.putString(it.id, "$now:${it.row}:${it.legacyAlias.orEmpty()}")
        }
        editor.commit()
    }

    fun findRowsForDeletion(ids: Set<String>): Map<String, Long> {
        if (!canDelete()) return emptyMap()
        val found = mutableMapOf<String, Long>()
        val ambiguous = mutableSetOf<String>()
        query(null, null, ascending = false) { cursor ->
            var scanned = 0
            while (scanned++ < HISTORY && cursor.moveToNext()) {
                val (packet, legacy) = cursor.message()
                val id = packet.getString("id")
                if (legacy in ids && legacy != id) ambiguous.add(legacy)
                if (id in ids) found[id] = if (id in found) 0 else cursor.getLong(5)
            }
        }
        return found - ambiguous
    }

    fun delete(row: Long, id: String, authorized: () -> Boolean, onRemoved: (Deletion) -> Unit): Boolean {
        if (row <= 0 || !SMS_ID.matches(id) || !canDelete()) return false
        var confirmed = false
        query("${Sms._ID} = ?", arrayOf(row.toString()), false) { cursor ->
            if (!cursor.moveToFirst()) {
                confirmed = authorized() && confirmedDeletion(id, row)
                return@query
            }
            val (packet, legacy) = cursor.message()
            val current = packet.getString("id")
            if ((id != current && id != legacy) || !authorized() || !canDelete()) return@query
            // AOSP's single-row URI ignores selection arguments on delete.
            val removed = context.contentResolver.delete(Sms.CONTENT_URI,
                "${Sms._ID} = ? AND ${Sms.TYPE} = ? AND ${Sms.DATE} = ? AND ${Sms.DATE_SENT} IS ? AND ${Sms.ADDRESS} IS ? AND ${Sms.BODY} IS ? AND ${Sms.SUBSCRIPTION_ID} IS ?",
                arrayOf(row.toString(), cursor.getString(4), cursor.getString(2), cursor.getString(3),
                    cursor.getString(0), cursor.getString(1), cursor.getString(7))) == 1
            if (removed) {
                val identity = identities[legacy] ?: SmsIdentity.decode(identityPreferences.getString(legacy, null))
                // A self-alias marks a primary digest that older receivers may attach to another SIM row.
                onRemoved(Deletion(current, legacy.takeIf { it != current || identity?.collision == true }, row))
            }
            confirmed = removed
        }
        return confirmed
    }

    // The limit counts both received and sent messages. The pair (date, row) breaks timestamp ties.
    data class Window(val floor: SmsCursor, val ceiling: SmsCursor, val unread: List<Long>?, val rows: Set<Long>)

    fun window(since: SmsCursor? = null): Window {
        var floor = SmsCursor.START
        var ceiling = SmsCursor.START
        val unread = mutableListOf<Long>()
        val rows = HashSet<Long>()
        val columns = arrayOf(Sms.DATE, Sms._ID, Sms.TYPE, Sms.READ)
        var deferred = false
        query(null, null, ascending = false, columns = columns) { cursor ->
            // Intermediate pages never transmit unread rows. Probe the first row beyond a page
            // and seek to the history floor instead of materializing up to 5,000 read flags each time.
            fun position() = SmsCursor(cursor.getLong(0), cursor.getLong(1))
            if (since != null && cursor.moveToPosition(PAGE_SIZE) && position() > since &&
                cursor.moveToPosition(minOf(cursor.count, HISTORY) - 1)) {
                floor = position()
                deferred = true
                return@query
            }
            cursor.moveToPosition(-1)
            var count = 0
            while (count < HISTORY && cursor.moveToNext()) {
                floor = SmsCursor(cursor.getLong(0), cursor.getLong(1))
                rows.add(floor.row)
                if (count == 0) ceiling = floor
                if (cursor.getInt(2) == Sms.MESSAGE_TYPE_INBOX && cursor.getInt(3) == 0) unread.add(floor.row)
                count++
            }
        }
        return Window(floor, ceiling, if (deferred) null else unread, rows)
    }

    fun page(since: SmsCursor?, end: JSONObject, floor: SmsCursor?): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        val inclusive = since != null && floor != null && since < floor
        val boundary = if (inclusive) floor else since
        val operator = if (inclusive) ">=" else ">"
        val selection = if (boundary == null) null else
            "(${Sms.DATE} > ? OR (${Sms.DATE} = ? AND ${Sms._ID} $operator ?))"
        val args = boundary?.let { arrayOf(it.date.toString(), it.date.toString(), it.row.toString()) }
        var after = since
        query(selection, args, ascending = since != null) { cursor ->
            while (cursor.moveToNext()) {
                if (result.size == PAGE_SIZE) {
                    if (since != null) end.put("moreSMS", true)
                    break
                }
                result.add(cursor.syncMessage(includeRow = floor != null))
                if (since != null) after = cursor.positionKey()
            }
        }
        val newerRows = result.size
        if (since != null && floor != null && result.size < PAGE_SIZE) {
            val recent = SmsCursor(maxOf(0, System.currentTimeMillis() - SMS_RECHECK_WINDOW_MS), 0)
            val start = maxOf(floor, recent)
            if (start <= since) {
                // Android can expose an older inbox row after a newer row already advanced the sync cursor.
                // shortcut: recheck the newest rows that fit in this page, add paging if high-volume inboxes need it.
                query("${Sms.TYPE} = ? AND (${Sms.DATE} > ? OR (${Sms.DATE} = ? AND ${Sms._ID} >= ?))" +
                    " AND (${Sms.DATE} < ? OR (${Sms.DATE} = ? AND ${Sms._ID} <= ?))",
                    arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), start.date.toString(), start.date.toString(),
                        start.row.toString(), since.date.toString(), since.date.toString(), since.row.toString()),
                    ascending = false) { cursor ->
                    while (result.size < PAGE_SIZE && cursor.moveToNext()) result.add(cursor.syncMessage(includeRow = true))
                }
            }
        }
        after?.let { end.put("smsCursor", it.encode()) }
        val named = result.count { item -> item.optString("address").any(Char::isLetter) }
        Log.i("EzcallSms", "sender provider_page rows=${result.size} rechecked=${result.size - newerRows} named=$named more=${end.optBoolean("moreSMS")}")
        return result
    }

    fun recentUnread(since: Long): List<JSONObject> = buildList {
        query("${Sms.TYPE} = ? AND ${Sms.READ} = 0 AND ${Sms.DATE} >= ?",
            arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), since.toString()), ascending = false) { cursor ->
            while (size < 100 && cursor.moveToNext()) add(cursor.syncMessage(includeRow = true))
        }
    }

    fun sentMessageID(row: Long, number: String, body: String): String? {
        var id: String? = null
        query("${Sms._ID} = ? AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_SENT}", arrayOf(row.toString()), false) { cursor ->
            if (cursor.moveToFirst() && RelayService.smsAddress(cursor.getString(0).orEmpty()) == number &&
                cursor.getString(1) == body) id = cursor.message().first.getString("id")
        }
        return id
    }

    fun mark(row: Long, id: String, read: Boolean, stillConnected: () -> Boolean): Boolean {
        if (!canMirrorRead() || row <= 0 || !SMS_ID.matches(id)) return false
        var matched = false
        query("${Sms._ID} = ? AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}", arrayOf(row.toString()), false) { cursor ->
            if (!cursor.moveToFirst()) return@query
            val (packet, legacy) = cursor.message()
            if (packet.getString("id") != id && legacy != id) return@query
            val values = ContentValues().apply {
                put(Sms.READ, if (read) 1 else 0)
                if (read) put(Sms.SEEN, 1)
            }
            if (stillConnected() && canMirrorRead()) matched = context.contentResolver.update(
                ContentUris.withAppendedId(Sms.CONTENT_URI, row), values,
                "${Sms.TYPE} = ? AND ${Sms.DATE} = ? AND ${Sms.ADDRESS} = ? AND ${Sms.BODY} = ?",
                arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), cursor.getLong(2).toString(),
                    cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty())
            ) == 1
        }
        return matched
    }

    private fun query(selection: String?, args: Array<String>?, ascending: Boolean,
                      columns: Array<String> = arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.DATE_SENT, Sms.TYPE, Sms._ID, Sms.READ,
                          Sms.SUBSCRIPTION_ID, Sms.STATUS),
                      read: (Cursor) -> Unit) {
        val order = if (ascending) "ASC" else "DESC"
        context.contentResolver.query(Sms.CONTENT_URI,
            columns,
            "${Sms.TYPE} IN (?, ?)" + (selection?.let { " AND ($it)" } ?: ""),
            arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), Sms.MESSAGE_TYPE_SENT.toString()) + args.orEmpty(),
            "${Sms.DATE} $order, ${Sms._ID} $order"
        )?.use {
            try { read(it) } finally { saveIdentities() }
        } ?: error("SMS provider unavailable")
    }

    private fun Cursor.positionKey() = SmsCursor(getLong(2), getLong(5))

    private fun Cursor.syncMessage(includeRow: Boolean): JSONObject = message().first.apply {
        put("read", getInt(6) != 0)
        if (includeRow) put("row", getLong(5))
    }

    private fun Cursor.message(): Pair<JSONObject, String> {
        val date = getLong(2)
        val incoming = getInt(4) == Sms.MESSAGE_TYPE_INBOX
        val originalTime = if (incoming) getLong(3).takeIf { it > 0 } ?: date else date
        val sim = if (isNull(7)) null else SimRoutes.subscriptionID(getInt(7))
        val packet = PhoneData.message(getString(0).orEmpty(), getString(1).orEmpty(), date,
            if (incoming) "in" else "out", originalTime)
        if (!incoming && !isNull(8)) when (getInt(8)) {
            Sms.STATUS_COMPLETE -> packet.put("delivered", true)
            Sms.STATUS_FAILED -> packet.put("delivered", false)
        }
        val legacy = identify(packet, sim, date)
        return packet to legacy
    }

    fun liveMessage(address: String, body: String, date: Long, originalTime: Long, sim: Int?): JSONObject {
        val packet = PhoneData.message(address, body, date, "in", originalTime)
        identify(packet, sim, date)
        saveIdentities()
        return packet.put("read", false)
    }

    // Keep the first known subscription under the legacy digest. A second subscription gets a stable
    // variant even after the first row is deleted or the app restarts.
    private fun identify(packet: JSONObject, sim: Int?, date: Long): String {
        val legacy = packet.getString("id")
        if (sim != null) {
            val saved = identities[legacy] ?: SmsIdentity.decode(identityPreferences.getString(legacy, null))
            val identity = saved ?: SmsIdentity(sim, date, false)
            val collision = identity.primarySim != sim
            if (saved == null || collision && !identity.collision) identities[legacy] = identity.copy(collision = collision)
            packet.put("sim", sim)
            packet.put("id", smsSubscriptionID(legacy, sim, identity.primarySim))
        }
        return legacy
    }

    private fun saveIdentities() {
        if (identities.isEmpty()) return
        val editor = identityPreferences.edit()
        val all = identityPreferences.all
        val evict = (all.size + identities.keys.count { it !in all } - HISTORY).coerceAtLeast(0)
        if (evict > 0) {
            // shortcut: prioritize known collisions within the SMS history window, extend storage for larger imports.
            all.entries.filterNot { it.key in identities }.map { it.key to SmsIdentity.decode(it.value as? String) }
                .sortedWith(compareBy({ it.second?.collision == true }, { it.second?.date ?: 0L }))
                .take(evict).forEach { editor.remove(it.first) }
        }
        identities.forEach { (id, identity) -> editor.putString(id, identity.encode()) }
        editor.apply()
        identities.clear()
    }

    private data class SmsIdentity(val primarySim: Int, val date: Long, val collision: Boolean) {
        fun encode() = "$primarySim:$date:${if (collision) 1 else 0}"

        companion object {
            fun decode(value: String?): SmsIdentity? {
                val parts = value?.split(':', limit = 3) ?: return null
                val sim = parts.firstOrNull()?.toIntOrNull() ?: return null
                val date = parts.getOrNull(1)?.toLongOrNull() ?: return null
                return SmsIdentity(sim, date, parts.getOrNull(2) == "1")
            }
        }
    }

    companion object {
        fun deleteAccessCommand(packageName: String, uid: Int): String {
            require(packageName == "app.ezcall.android" && uid >= Process.FIRST_APPLICATION_UID)
            return "cmd appops set --user ${uid / 100_000} $packageName WRITE_SMS allow"
        }

        private const val REMOTE_SMS_READ = "remote_sms_read"
        private fun deletionPreferences(context: Context) = context.getSharedPreferences("sharing", Context.MODE_PRIVATE)
        fun deletionEnabled(context: Context) = deletionPreferences(context).getBoolean("remote_sms_delete", false)
        fun allowDeletion(context: Context, enabled: Boolean) {
            deletionPreferences(context).edit().putBoolean("remote_sms_delete", enabled).apply()
            RelayService.smsAccessChanged()
        }
        fun allowReadState(context: Context, enabled: Boolean) {
            deletionPreferences(context).edit().putBoolean(REMOTE_SMS_READ, enabled)
                .apply { if (!enabled) putString("sms_read_generation", java.util.UUID.randomUUID().toString()) }
                .apply()
            RelayService.smsAccessChanged()
        }
        fun mirrorSmsRead(stored: Boolean?, defaultSmsApp: Boolean) = stored ?: defaultSmsApp

        const val HISTORY = 5_000
        private const val PAGE_SIZE = 100
        private val SMS_RECHECK_WINDOW_MS = TimeUnit.HOURS.toMillis(6)
        private val SMS_ID = Regex("[a-f0-9]{64}")
        private fun receiptDate(value: Any?): Long =
            (value as? Long) ?: (value as? String)?.substringBefore(':')?.toLongOrNull() ?: 0L
    }
}

internal fun smsSubscriptionID(legacyID: String, sim: Int, primarySim: Int): String =
    if (sim == primarySim) legacyID else MessageDigest.getInstance("SHA-256")
        .digest("$legacyID:sim:$sim".toByteArray()).joinToString("") { "%02x".format(it) }

internal enum class SmsDeleteGrant { GRANTED, NEEDS_CONNECT_PORT, WIRELESS_UNAVAILABLE, DENIED }

// Never retry a declined root request through a different authorization method.
internal fun grantSmsRootAccess(grant: () -> Unit, hasAccess: () -> Boolean): SmsDeleteGrant {
    if (!hasAccess()) runCatching(grant)
    return if (hasAccess()) SmsDeleteGrant.GRANTED else SmsDeleteGrant.DENIED
}

internal fun grantSmsDeleteAccess(shizuku: (() -> Unit)?, wireless: (() -> Unit)?, discoverPort: Boolean,
                                  hasAccess: () -> Boolean): SmsDeleteGrant {
    if (hasAccess()) return SmsDeleteGrant.GRANTED
    if (shizuku != null) {
        runCatching(shizuku)
        if (hasAccess()) return SmsDeleteGrant.GRANTED
    }
    val failure = wireless?.let { runCatching(it).exceptionOrNull() }
    return when {
        hasAccess() -> SmsDeleteGrant.GRANTED
        discoverPort && failure is LocalAdb.PortNotFound -> SmsDeleteGrant.NEEDS_CONNECT_PORT
        failure is IOException -> SmsDeleteGrant.WIRELESS_UNAVAILABLE
        else -> SmsDeleteGrant.DENIED
    }
}
