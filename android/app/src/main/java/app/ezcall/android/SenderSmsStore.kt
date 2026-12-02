package app.ezcall.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

internal fun smsReceiptID(receiver: String, request: String): String =
    UUID.nameUUIDFromBytes("$receiver/${request.lowercase(Locale.ROOT)}".toByteArray()).toString()

private var smsStore: SenderSmsStore? = null

@Synchronized
internal fun senderSmsStore(context: Context) =
    smsStore ?: SenderSmsStore(context.applicationContext).also { smsStore = it }

internal class SenderSmsStore(context: Context) :
    SQLiteOpenHelper(context, "sms-requests.db", null, 1, {
        // Resetting a corrupt ledger would allow previously submitted requests to send again.
        throw SQLiteException("SMS request history is unavailable")
    }) {
    private val preferences = context.getSharedPreferences("pair", Context.MODE_PRIVATE)
    private val key = PairKey(context)
    private val pairings = PairedReceivers(context)

    data class Receipt(val id: String, val state: String)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE receipts (id TEXT PRIMARY KEY NOT NULL, receiver TEXT NOT NULL, state TEXT NOT NULL, legacy INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX receipts_receiver ON receipts(receiver)")
        db.execSQL("CREATE TABLE schedules (slot INTEGER PRIMARY KEY, encrypted TEXT NOT NULL)")
        val old = key.loadPrivate(OLD_SLOT)?.toString(Charsets.UTF_8)?.let(::JSONObject) ?: return
        val records = pairings.records()
        // The pairing migration supplies the stable owner ID for the former single-receiver store.
        val legacyReceiver = records.singleOrNull()?.takeIf { it.legacy }?.id
        val schedules = JSONObject()
        for (id in old.keys()) {
            val item = old.getJSONObject(id)
            val hadOwner = item.optString("receiver").isNotEmpty()
            val receiver = item.optString("receiver").ifEmpty { legacyReceiver.orEmpty() }
            if (hadOwner && records.none { it.id == receiver }) continue
            // Ambiguous legacy rows still block replay, but their contents and outcomes are never shared.
            val state = when {
                receiver.isEmpty() -> "unconfirmed"
                item.has("at") -> SCHEDULE
                else -> item.getString("state")
            }
            insert(db, id, receiver, state, legacy = !hadOwner)
            if (state == SCHEDULE) schedules.put(id, item.put("receiver", receiver))
        }
        trimSmsScheduleHistory(schedules)
        writeSchedules(db, schedules)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported SMS store upgrade")

    override fun onOpen(db: SQLiteDatabase) {
        // onCreate and the database version are committed before deleting the legacy copy.
        if (preferences.contains(OLD_SLOT)) key.removePrivate(OLD_SLOT)
    }

    fun receipt(receiver: String, request: String): Receipt? {
        val db = writableDatabase
        return lookup(db, receiver, smsReceiptID(receiver, request), legacyOnly = false)
            ?: lookup(db, receiver, request.lowercase(Locale.ROOT), legacyOnly = true)
    }

    private fun lookup(db: SQLiteDatabase, receiver: String, id: String, legacyOnly: Boolean): Receipt? =
        db.rawQuery(
            "SELECT state FROM receipts WHERE id = ? AND receiver IN (?, '')" +
                if (legacyOnly) " AND legacy = 1" else "",
            arrayOf(id, receiver)
        ).use { if (it.moveToFirst()) Receipt(id, it.getString(0)) else null }

    fun reserve(receiver: String, request: String, schedules: JSONObject? = null): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (receipt(receiver, request) != null) return false
            insert(db, smsReceiptID(receiver, request), receiver, if (schedules == null) "unconfirmed" else SCHEDULE)
            if (schedules != null) writeSchedules(db, schedules)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun confirm(receiver: String, request: String) {
        writableDatabase.execSQL("UPDATE receipts SET state = 'sent' WHERE id = ? AND receiver = ? AND state = 'unconfirmed'",
            arrayOf(smsReceiptID(receiver, request), receiver))
    }

    fun schedules(): JSONObject = writableDatabase.rawQuery("SELECT encrypted FROM schedules WHERE slot = 1", null)
        .use { if (it.moveToFirst()) JSONObject(key.decrypt(it.getString(0)).toString(Charsets.UTF_8)) else JSONObject() }

    fun saveSchedules(schedules: JSONObject) = writeSchedules(writableDatabase, schedules)

    fun forget(receiver: String, schedules: JSONObject?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (schedules == null) {
                db.delete("receipts", null, null)
                db.delete("schedules", null, null)
            } else {
                db.delete("receipts", "receiver = ?", arrayOf(receiver))
                writeSchedules(db, schedules)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insert(db: SQLiteDatabase, id: String, receiver: String, state: String, legacy: Boolean = false) {
        db.insertOrThrow("receipts", null, ContentValues().apply {
            put("id", id)
            put("receiver", receiver)
            put("state", state)
            put("legacy", legacy)
        })
    }

    private fun writeSchedules(db: SQLiteDatabase, schedules: JSONObject) {
        if (schedules.length() == 0) db.delete("schedules", null, null)
        else db.execSQL("INSERT OR REPLACE INTO schedules VALUES (1, ?)",
            arrayOf(key.encrypt(schedules.toString().toByteArray())))
    }

    companion object {
        private const val OLD_SLOT = "smsOutbox"
        private const val SCHEDULE = "schedule"
    }
}
