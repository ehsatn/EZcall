package app.ezcall.android

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest

internal enum class Feature(val title: Int, val permissions: Array<String>) {
    CALLS(R.string.s_call_alerts, arrayOf(permission.READ_PHONE_STATE)),
    CALLER(R.string.s_caller_number, arrayOf(permission.READ_CALL_LOG)),
    CONTROL(R.string.s_call_control, arrayOf(permission.ANSWER_PHONE_CALLS, permission.CALL_PHONE)),
    SMS(R.string.s_text_messages, arrayOf(permission.READ_SMS, permission.RECEIVE_SMS)),
    SEND_SMS(R.string.s_send_from_receiving, arrayOf(permission.SEND_SMS)),
    CONTACTS(R.string.ez_contacts, arrayOf(permission.READ_CONTACTS)),
    CONTACT_WRITE(R.string.s_contact_write, arrayOf(permission.WRITE_CONTACTS));

    val needsCallAlerts get() = this == CALLER || this == CONTROL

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

internal fun enqueueSnapshotFrames(frames: List<JSONObject>, start: Int, enqueue: (List<JSONObject>) -> Boolean): Int {
    var next = start
    while (next < frames.size) {
        val end = (next + 4).coerceAtMost(frames.size)
        if (!enqueue(frames.subList(next, end))) break
        next = end
    }
    return next
}

internal class PhoneData(private val context: Context) {
    fun snapshot(id: String, since: SmsCursor?, contactsVersion: String?, smsWorkflow: Boolean,
                 sharing: Pair<Boolean, Boolean>): List<JSONObject> {
        val begin = packet("sync_begin", id)
        val end = packet("sync_end", id)
        val country = context.getSystemService(TelephonyManager::class.java)?.simCountryIso
        if (country?.length == 2) begin.put("country", country)
        val result = mutableListOf(begin)
        if (sharing.first) {
            check(Feature.SMS.active(context) && context.hasPermission(permission.READ_SMS))
            val inbox = SenderSmsInbox(context)
            val window = if (smsWorkflow && since != null) inbox.window() else null
            batch("sms_batch", id, inbox.page(since, end, window?.floor), result)
            if (window != null && !end.optBoolean("moreSMS")) {
                end.put("smsReadFloor", window.floor.encode())
                end.put("smsReadCeiling", window.ceiling.encode())
                window.unread.chunked(250).forEach {
                    result.add(packet("sms_unread_batch", id).put("rows", JSONArray(it)))
                }
            }
        }
        if (sharing.second) {
            check(Feature.CONTACTS.active(context))
            val contacts = SenderContacts(context).snapshot()
            if (since == null) {
                batch("contacts_batch", id, contacts, result)
            } else {
                val digest = MessageDigest.getInstance("SHA-256")
                for (contact in contacts) {
                    digest.update(contact.toString().toByteArray())
                    digest.update(0.toByte())
                }
                val version = digest.digest().joinToString("") { "%02x".format(it) }
                if (version != contactsVersion) {
                    end.put("contactsVersion", version)
                    batch("contacts_batch", id, contacts, result)
                }
            }
        }
        result.add(end)
        return result
    }

    private fun batch(type: String, id: String, items: List<JSONObject>, result: MutableList<JSONObject>) {
        var values = JSONArray()
        var size = 0
        for (item in items) {
            val bytes = item.toString().toByteArray().size + 1
            if (values.length() > 0 && size + bytes > 12_000) {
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
