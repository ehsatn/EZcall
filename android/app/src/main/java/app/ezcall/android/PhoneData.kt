package app.ezcall.android

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog.Calls
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import app.ezcall.shared.R as SharedR

internal enum class Feature(val title: Int, val permissions: Array<String>) {
    CALLS(R.string.s_call_alerts, arrayOf(permission.READ_PHONE_STATE)),
    CALLER(R.string.s_caller_number, arrayOf(permission.READ_CALL_LOG)),
    CALL_HISTORY(R.string.s_call_history, arrayOf(permission.READ_CALL_LOG)),
    CONTROL(R.string.s_call_control, arrayOf(permission.ANSWER_PHONE_CALLS, permission.CALL_PHONE)),
    SMS(R.string.s_text_messages, arrayOf(permission.READ_SMS, permission.RECEIVE_SMS)),
    SEND_SMS(R.string.s_send_from_receiving, arrayOf(permission.SEND_SMS)),
    CONTACTS(SharedR.string.ez_contacts, arrayOf(permission.READ_CONTACTS)),
    CONTACT_WRITE(R.string.s_contact_write, arrayOf(permission.WRITE_CONTACTS));

    val needsCallAlerts get() = this == CALLER || this == CALL_HISTORY || this == CONTROL

    fun optedIn(context: Context): Boolean =
        context.getSharedPreferences("sharing", Context.MODE_PRIVATE).getBoolean(name, false)

    fun allow(context: Context, enabled: Boolean) {
        context.getSharedPreferences("sharing", Context.MODE_PRIVATE).edit().putBoolean(name, enabled).apply {
            if (this@Feature == CONTACTS && !enabled) putBoolean(CONTACT_WRITE.name, false)
        }.apply()
        if (this == SEND_SMS && !enabled) runCatching { SenderSmsOutbox(context).revokePending() }
    }

    fun active(context: Context): Boolean = optedIn(context) && permissions.any { context.hasPermission(it) }
}

internal fun Context.hasPermission(name: String): Boolean = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

internal fun <T> enqueueSnapshotFrames(frames: List<T>, start: Int, maxBatches: Int = Int.MAX_VALUE,
                                       enqueue: (List<T>) -> Boolean): Int {
    var next = start
    var remaining = maxBatches
    while (next < frames.size && remaining-- > 0) {
        val end = (next + 4).coerceAtMost(frames.size)
        if (!enqueue(frames.subList(next, end))) break
        next = end
    }
    return next
}

internal class PhoneData(private val context: Context, private val batchBytes: Int = 12_000) {
    fun snapshot(id: String, since: SmsCursor?, contactsVersion: String?, smsWorkflow: Boolean,
                 sharing: Pair<Boolean, Boolean>, callHistory: Boolean = false,
                 callHistoryVersion: String? = null, callHistoryLimit: Int = LEGACY_CALL_HISTORY_LIMIT,
                 smsTombstones: Boolean = false, photos: Boolean = false): List<JSONObject> {
        val begin = packet("sync_begin", id)
        val end = packet("sync_end", id)
        val country = context.getSystemService(TelephonyManager::class.java)?.simCountryIso
        if (country?.length == 2) begin.put("country", country)
        val result = mutableListOf(begin)
        if (callHistory) {
            check(Feature.CALLS.active(context) && Feature.CALL_HISTORY.active(context))
            runCatching { callHistory(callHistoryLimit) }.getOrNull()?.let { calls ->
                val version = versionOf(calls)
                if (version != callHistoryVersion) {
                    batch("calls_batch", id, calls, result)
                    end.put("callHistoryVersion", version)
                }
            }
        }
        if (sharing.first) {
            check(Feature.SMS.active(context) && context.hasPermission(permission.READ_SMS))
            val inbox = SenderSmsInbox(context)
            val window = if (smsWorkflow && since != null) inbox.window(since) else null
            batch("sms_batch", id, inbox.page(since, end, window?.floor), result)
            if (window != null && !end.optBoolean("moreSMS")) {
                // Rows may have been removed between the boundary probe and the page query.
                val complete = if (window.unread == null) inbox.window() else window
                end.put("smsReadFloor", complete.floor.encode())
                end.put("smsReadCeiling", complete.ceiling.encode())
                checkNotNull(complete.unread).chunked(250).forEach {
                    result.add(packet("sms_unread_batch", id).put("rows", JSONArray(it)))
                }
            }
            if (smsTombstones && !end.optBoolean("moreSMS")) {
                inbox.deletions().chunked(100).forEach { deletions ->
                    val batch = packet("sms_deleted_batch", id).put("ids", JSONArray(deletions.map { it.id }))
                    val rows = deletions.filter { it.row != null }.map { it.packet() }
                    if (rows.isNotEmpty()) batch.put("rows", JSONArray(rows))
                    result.add(batch)
                }
            }
        }
        if (sharing.second) {
            check(Feature.CONTACTS.active(context))
            val directory = SenderContacts(context)
            val contacts = directory.snapshot(photos)
            fun sendContacts() {
                if (photos) directory.attachPhotos(contacts)
                batch("contacts_batch", id, contacts, result)
            }
            if (since == null) {
                sendContacts()
            } else {
                val version = versionOf(contacts)
                if (version != contactsVersion) {
                    end.put("contactsVersion", version)
                    sendContacts()
                }
            }
        }
        result.add(end)
        return result
    }

    private fun versionOf(items: List<JSONObject>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (item in items) {
            digest.update(item.toString().toByteArray())
            digest.update(0.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun callHistory(limit: Int): List<JSONObject> {
        val columns = arrayOf(Calls._ID, Calls.NUMBER, Calls.DATE, Calls.DURATION, Calls.TYPE, Calls.NUMBER_PRESENTATION)
        val kinds = mutableListOf(Calls.INCOMING_TYPE, Calls.OUTGOING_TYPE, Calls.MISSED_TYPE)
        if (limit == CALL_HISTORY_LIMIT) kinds += listOf(Calls.REJECTED_TYPE, Calls.BLOCKED_TYPE)
        val markers = kinds.joinToString(", ") { "?" }
        val selection = "${Calls.TYPE} IN ($markers) AND ${Calls.DATE} >= 0"
        return context.contentResolver.query(Calls.CONTENT_URI, columns, selection, kinds.map(Int::toString).toTypedArray(),
            "${Calls.DATE} DESC, ${Calls._ID} DESC")?.use { cursor ->
            buildList {
                while (size < limit && cursor.moveToNext()) {
                    val date = cursor.getLong(2)
                    if (date >= 4_102_444_800_000L) continue
                    val kind = cursor.getInt(4)
                    val number = if (cursor.getInt(5) == Calls.PRESENTATION_ALLOWED) cursor.getString(1).orEmpty() else ""
                    add(JSONObject().put("id", "history:${cursor.getLong(0)}").put("address", number.limitText(80))
                        .put("date", date).put("state", "ended").put("duration", cursor.getLong(3).coerceIn(0, 604_800))
                        .put("direction", if (kind == Calls.OUTGOING_TYPE) "out" else "in")
                        .put("missed", kind == Calls.MISSED_TYPE).put("disposition", when (kind) {
                            Calls.REJECTED_TYPE -> "rejected"
                            Calls.BLOCKED_TYPE -> "blocked"
                            else -> null
                        }))
                }
            }
        } ?: error("Call history is unavailable")
    }

    private fun batch(type: String, id: String, items: List<JSONObject>, result: MutableList<JSONObject>) {
        var values = JSONArray()
        var size = 0
        for (item in items) {
            val bytes = item.toString().toByteArray().size + 1
            if (values.length() > 0 && size + bytes > batchBytes) {
                result.add(packet(type, id).put("items", values))
                values = JSONArray()
                size = 0
            }
            values.put(item)
            size += bytes
        }
        if (values.length() > 0) result.add(packet(type, id).put("items", values))
    }

    companion object {
        fun packet(type: String, id: String): JSONObject = JSONObject().put("type", type).put("id", id)

        fun message(address: String, body: String, date: Long, direction: String, originalTime: Long): JSONObject {
            val digest = MessageDigest.getInstance("SHA-256").run {
                update(ByteBuffer.allocate(8).putLong(originalTime).array())
                update(direction.toByteArray())
                update(address.toByteArray())
                update(0.toByte())
                digest(body.toByteArray())
            }
            val id = digest.joinToString("") { "%02x".format(it) }
            return JSONObject().put("id", id).put("address", address.limitText(80)).put("body", body.limitText(4_096))
                .put("date", date).put("direction", direction)
        }
    }
}

internal fun String.limitText(limit: Int): String {
    if (length <= limit) return this
    val end = if (Character.isHighSurrogate(this[limit - 1])) limit - 1 else limit
    return substring(0, end)
}
