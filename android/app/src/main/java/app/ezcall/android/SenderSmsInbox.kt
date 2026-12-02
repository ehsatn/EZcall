package app.ezcall.android

import android.Manifest.permission
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import android.provider.Telephony.Sms
import org.json.JSONObject

internal class SenderSmsInbox(private val context: Context) {
    fun canWrite(): Boolean = Feature.SMS.active(context) && context.hasPermission(permission.READ_SMS) &&
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName

    // The limit counts both received and sent messages. The pair (date, row) breaks timestamp ties.
    data class Window(val floor: SmsCursor, val ceiling: SmsCursor, val unread: List<Long>)

    fun window(): Window {
        var floor = SmsCursor.START
        var ceiling = SmsCursor.START
        val unread = mutableListOf<Long>()
        val columns = arrayOf(Sms.DATE, Sms._ID, Sms.TYPE, Sms.READ)
        query(null, null, ascending = false, columns = columns) { cursor ->
            var count = 0
            while (count < HISTORY && cursor.moveToNext()) {
                floor = SmsCursor(cursor.getLong(0), cursor.getLong(1))
                if (count == 0) ceiling = floor
                if (cursor.getInt(2) == Sms.MESSAGE_TYPE_INBOX && cursor.getInt(3) == 0) unread.add(floor.row)
                count++
            }
        }
        return Window(floor, ceiling, unread)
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
                if (result.size == 100) {
                    if (since != null) end.put("moreSMS", true)
                    break
                }
                val row = cursor.message()
                if (floor != null) row.put("row", cursor.getLong(5)).put("read", cursor.getInt(6) != 0)
                result.add(row)
                if (since != null) after = cursor.positionKey()
            }
        }
        after?.let { end.put("smsCursor", it.encode()) }
        return result
    }

    fun mark(row: Long, id: String, read: Boolean, stillConnected: () -> Boolean): Boolean {
        if (!canWrite() || row <= 0 || !id.matches(Regex("[a-f0-9]{64}"))) return false
        var matched = false
        query("${Sms._ID} = ? AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}", arrayOf(row.toString()), false) { cursor ->
            if (!cursor.moveToFirst() || cursor.message().optString("id") != id) return@query
            val values = ContentValues().apply {
                put(Sms.READ, if (read) 1 else 0)
                if (read) put(Sms.SEEN, 1)
            }
            if (stillConnected() && canWrite()) matched = context.contentResolver.update(
                ContentUris.withAppendedId(Sms.CONTENT_URI, row), values,
                "${Sms.TYPE} = ? AND ${Sms.DATE} = ? AND ${Sms.ADDRESS} = ? AND ${Sms.BODY} = ?",
                arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), cursor.getLong(2).toString(),
                    cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty())
            ) == 1
        }
        return matched
    }

    private fun query(selection: String?, args: Array<String>?, ascending: Boolean,
                      columns: Array<String> = arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.DATE_SENT, Sms.TYPE, Sms._ID, Sms.READ),
                      read: (Cursor) -> Unit) {
        val order = if (ascending) "ASC" else "DESC"
        context.contentResolver.query(Sms.CONTENT_URI,
            columns,
            "${Sms.TYPE} IN (?, ?)" + (selection?.let { " AND ($it)" } ?: ""),
            arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), Sms.MESSAGE_TYPE_SENT.toString()) + args.orEmpty(),
            "${Sms.DATE} $order, ${Sms._ID} $order"
        )?.use(read) ?: error("SMS provider unavailable")
    }

    private fun Cursor.positionKey() = SmsCursor(getLong(2), getLong(5))

    private fun Cursor.message(): JSONObject {
        val date = getLong(2)
        val incoming = getInt(4) == Sms.MESSAGE_TYPE_INBOX
        val originalTime = if (incoming) getLong(3).takeIf { it > 0 } ?: date else date
        return PhoneData.message(getString(0).orEmpty(), getString(1).orEmpty(), date, if (incoming) "in" else "out", originalTime)
    }

    companion object { const val HISTORY = 5_000 }
}
