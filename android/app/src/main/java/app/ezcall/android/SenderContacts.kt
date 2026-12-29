package app.ezcall.android

import android.Manifest.permission
import android.content.ContentUris
import android.graphics.BitmapFactory
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.util.Base64
import android.content.ContentProviderOperation as Operation
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

private val contactDigits = Regex("\\+?[0-9]{2,20}")

internal fun contactNumberKey(value: String): String? {
    val number = buildString {
        for (char in value) {
            when {
                char.digitToIntOrNull() != null -> append('0' + char.digitToInt())
                char == '+' && isEmpty() -> append(char)
                char in "-()." || char.isWhitespace() -> Unit
                else -> return null
            }
        }
    }
    val normalized = if (number.startsWith("00") && number.length > 4) "+" + number.drop(2) else number
    return normalized.takeIf(contactDigits::matches)
}

internal fun hasContactNumberConflict(keys: List<String>, current: Set<String>, occupied: Set<String>): Boolean =
    keys.distinct().size != keys.size || keys.any { it !in current && it in occupied }

internal class SenderContacts(private val context: Context) {
    private val resolver get() = context.contentResolver
    private val country = context.getSystemService(TelephonyManager::class.java)?.simCountryIso.orEmpty()
        .uppercase(Locale.ROOT)

    private fun key(number: String): String? = contactNumberKey(number)?.let {
        if (country.isEmpty() || it.startsWith('+')) it else PhoneNumberUtils.formatNumberToE164(it, country) ?: it
    }

    private data class Contact(val name: String, val lookup: String, val photoStamp: String?,
                               val numbers: MutableSet<String> = linkedSetOf(),
                               val rawIDs: MutableSet<Long> = mutableSetOf()) {
        val identity get() = digest(rawIDs.sorted().joinToString(","))
        val revision get() = digest(JSONArray(listOf(identity, lookup, name, numbers.sorted(), photoStamp)).toString())
    }

    fun dialEntries(): List<DialEntry> = buildList {
        resolver.query(Phone.CONTENT_URI, arrayOf(Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.STARRED),
            null, null, null)?.use { rows ->
            while (rows.moveToNext()) {
                val number = rows.getString(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                add(DialEntry(rows.getString(0).orEmpty(), number, rows.getInt(2) != 0))
            }
        }
    }

    fun snapshot(photos: Boolean = false): List<JSONObject> = read().map { (id, contact) ->
        JSONObject().put("id", id).put("name", contact.name).put("numbers", JSONArray(contact.numbers.sorted()))
            .put("contactKey", contact.identity).put("revision", contact.revision)
            // Invalidate pre-fallback snapshots once, even when the contact itself hasn't changed.
            .put("photoStamp", contact.photoStamp?.takeIf { photos }?.let { "v2:$it" })
    }

    // Only read thumbnails after checking the directory version. Never relay an original image.
    fun attachPhotos(items: List<JSONObject>) {
        for (item in items) {
            if (item.remove("photoStamp") == null) continue
            val uri = ContentUris.withAppendedId(Contacts.CONTENT_URI, item.getString("id").toLong())
            val bytes = thumbnail(uri, false) ?: thumbnail(uri, true)
            if (bytes != null) item.put("photo", Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
    }

    private fun thumbnail(uri: android.net.Uri, highRes: Boolean): ByteArray? {
        return try {
            val options = BitmapFactory.Options()
            if (highRes) {
                options.inJustDecodeBounds = true
                Contacts.openContactPhotoInputStream(resolver, uri, true)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }
                if (options.outWidth <= 0 || options.outHeight <= 0) return null
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 256) {
                    options.inSampleSize *= 2
                }
            }
            Contacts.openContactPhotoInputStream(resolver, uri, highRes)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)?.let(ContactPhoto::syncThumbnail)
            }
        } catch (_: java.io.IOException) { null }
          catch (_: SecurityException) { null }
          catch (_: IllegalArgumentException) { null }
    }

    private fun read(id: String? = null): Map<String, Contact> {
        val contacts = linkedMapOf<String, Contact>()
        resolver.query(
            Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.LOOKUP_KEY, Data.RAW_CONTACT_ID,
                Contacts.PHOTO_ID, Contacts.CONTACT_LAST_UPDATED_TIMESTAMP, Contacts.PHOTO_URI, Contacts.PHOTO_THUMBNAIL_URI),
            id?.let { "${Phone.CONTACT_ID} = ?" }, id?.let { arrayOf(it) }, "${Phone.CONTACT_ID} ASC, ${Data._ID} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val rowID = cursor.getString(0) ?: continue
                if (rowID !in contacts && contacts.size == 5_000) break
                val number = cursor.getString(2).orEmpty().limitText(80).trim()
                if (number.isEmpty()) continue
                val contact = contacts.getOrPut(rowID) {
                    Contact(cursor.getString(1).orEmpty().limitText(160), cursor.getString(3) ?: rowID,
                        (cursor.getString(5) ?: cursor.getString(7) ?: cursor.getString(8))?.let { "$it:${cursor.getLong(6)}" })
                }
                contact.rawIDs.add(cursor.getLong(4))
                if (contact.numbers.size < 24) contact.numbers.add(number)
            }
        } ?: error("Contacts provider unavailable")
        return contacts
    }

    fun save(packet: JSONObject, allowed: () -> Boolean): String {
        if (!allowed()) return "denied"
        val id = (packet.opt("contactId") as? String)
        val revision = packet.opt("revision") as? String
        if (packet.has("contactId") != packet.has("revision") ||
            (packet.has("contactId") && (id?.toLongOrNull()?.let { it > 0 && it.toString() == id } != true ||
                revision?.matches(Regex("[a-f0-9]{64}")) != true))) return "invalid"
        val name = (packet.opt("name") as? String)?.trim() ?: return "invalid"
        if (name.length > 160 || name.any(Char::isISOControl)) return "invalid"
        val numbers = packet.optJSONArray("numbers") ?: return "invalid"
        if (numbers.length() !in 1..24) return "invalid"
        val values = (0 until numbers.length()).map {
            val value = (numbers.opt(it) as? String)?.trim() ?: return "invalid"
            if (value.isEmpty() || value.length > 80 || value.any(Char::isISOControl)) return "invalid"
            value
        }
        val raw = id?.let { rawContact(it) }
        val contact = id?.let { read(it)[it]?.takeIf { old -> old.revision == revision } ?: return "stale" }
        if (id != null && raw == null) return "read_only"
        val fields = raw?.let { data(it.first) }.orEmpty()
        val phones = fields.filter { it.mime == Phone.CONTENT_ITEM_TYPE }
        val oldValues = phones.mapTo(mutableSetOf()) { it.value.trim() }.filterTo(mutableSetOf(), String::isNotEmpty)
        if (contact != null && oldValues != contact.numbers) return "read_only"
        val keys = values.map { key(it) ?: it.takeIf(oldValues::contains) ?: return "invalid" }
        val currentKeys = phones.mapTo(mutableSetOf()) { key(it.value) ?: it.value.trim() }
        val added = keys.toSet() - currentKeys
        if (hasContactNumberConflict(keys, currentKeys, if (added.isEmpty()) emptySet() else occupied(added, id))) return "duplicate"

        val photo = if (packet.has("photo")) {
            val encoded = packet.opt("photo") as? String ?: return "invalid"
            if (encoded.isEmpty()) byteArrayOf()
            else ContactPhoto.decode(encoded)?.let { ContactPhoto.jpeg(it) } ?: return "invalid"
        } else null
        val operations = arrayListOf<Operation>()
        if (raw == null) {
            operations += Operation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.AGGREGATION_MODE, RawContacts.AGGREGATION_MODE_SUSPENDED).build()
            if (name.isNotEmpty()) operations += insertName(null, name)
            values.forEach { operations += insertPhone(null, it) }
        } else {
            operations += Operation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection("${RawContacts._ID} = ? AND ${RawContacts.CONTACT_ID} = ? AND ${RawContacts.VERSION} = ? AND raw_contact_is_read_only = 0",
                    arrayOf(raw.first, id, raw.second)).withExpectedCount(1).build()
            operations += Operation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection("${RawContacts.CONTACT_ID} = ? AND ${RawContacts.DELETED} = 0", arrayOf(id))
                .withExpectedCount(1).build()
            if (name != contact?.name) {
                val existing = fields.filter { it.mime == StructuredName.CONTENT_ITEM_TYPE }
                if (existing.size > 1) return "read_only"
                if (existing.isEmpty()) operations += insertName(raw.first, name)
                else operations += Operation.newUpdate(Data.CONTENT_URI)
                    .withSelection("${Data._ID} = ? AND is_read_only = 0", arrayOf(existing.single().id))
                    .withValue(StructuredName.DISPLAY_NAME, name)
                    .withValue(StructuredName.GIVEN_NAME, null).withValue(StructuredName.FAMILY_NAME, null)
                    .withValue(StructuredName.MIDDLE_NAME, null).withValue(StructuredName.PREFIX, null)
                    .withValue(StructuredName.SUFFIX, null).withExpectedCount(1).build()
            }
            val removed = phones.filter { it.value.isNotBlank() && (key(it.value) ?: it.value.trim()) !in keys }
            removed.forEach {
                operations += Operation.newDelete(Data.CONTENT_URI)
                    .withSelection("${Data._ID} = ? AND is_read_only = 0", arrayOf(it.id))
                    .withExpectedCount(1).build()
            }
            for ((number, key) in values.zip(keys)) {
                val matching = phones.filter { (key(it.value) ?: it.value.trim()) == key }
                if (matching.isEmpty() || matching.any { it.value.trim() == number }) continue
                if (matching.size != 1) return "read_only"
                operations += Operation.newUpdate(Data.CONTENT_URI)
                    .withSelection("${Data._ID} = ? AND is_read_only = 0", arrayOf(matching.single().id))
                    .withValue(Phone.NUMBER, number).withExpectedCount(1).build()
            }
            values.zip(keys).filter { (_, k) -> phones.none { (key(it.value) ?: it.value.trim()) == k } }
                .forEach { (number, _) -> operations += insertPhone(raw.first, number) }
        }
        if (!allowed()) return "denied"
        if (photo != null) {
            val existing = raw?.let { row ->
                resolver.query(Data.CONTENT_URI, arrayOf(Data._ID, "is_read_only"),
                    "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?",
                    arrayOf(row.first, Photo.CONTENT_ITEM_TYPE), null)?.use { cursor ->
                    if (cursor.count > 1) return "read_only"
                    if (!cursor.moveToFirst()) null else {
                        if (cursor.getInt(1) != 0) return "read_only"
                        cursor.getString(0)
                    }
                } ?: if (contact?.photoStamp != null) return "read_only" else null
            }
            if (existing != null) {
                val change = if (photo.isEmpty()) Operation.newDelete(Data.CONTENT_URI)
                    else Operation.newUpdate(Data.CONTENT_URI).withValue(Photo.PHOTO, photo)
                operations += change.withSelection("${Data._ID} = ? AND is_read_only = 0", arrayOf(existing))
                    .withExpectedCount(1).build()
            } else if (photo.isNotEmpty()) {
                operations += insert(raw?.first, Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, photo).build()
            }
        }
        if (!allowed()) return "denied"
        resolver.applyBatch(ContactsContract.AUTHORITY, operations)
        return "saved"
    }

    private fun occupied(keys: Set<String>, except: String?): Set<String> {
        val found = mutableSetOf<String>()
        resolver.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER), null, null, null)?.use { cursor ->
            while (cursor.moveToNext() && found.size < keys.size) {
                if (cursor.getString(0) == except) continue
                val key = cursor.getString(1)?.let(::key)
                if (key in keys && key != null) found.add(key)
            }
        } ?: error("Contacts provider unavailable")
        return found
    }

    private fun rawContact(contact: String): Pair<String, String>? =
        resolver.query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.VERSION),
            "${RawContacts.CONTACT_ID} = ? AND ${RawContacts.DELETED} = 0 AND raw_contact_is_read_only = 0",
            arrayOf(contact), null)?.use {
            if (it.count != 1 || !it.moveToFirst()) null
            else it.getString(0) to it.getString(1)
        }

    private data class Field(val id: String, val mime: String, val value: String)

    private fun data(raw: String): List<Field> = resolver.query(Data.CONTENT_URI,
        arrayOf(Data._ID, Data.MIMETYPE, Data.DATA1),
        "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} IN (?, ?)",
        arrayOf(raw, StructuredName.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE), null)?.use {
        buildList {
            while (it.moveToNext()) add(Field(it.getString(0), it.getString(1), it.getString(2).orEmpty()))
        }
    } ?: error("Contact data unavailable")

    private fun insert(raw: String?, mime: String): Operation.Builder = Operation.newInsert(Data.CONTENT_URI)
        .withValue(Data.MIMETYPE, mime).apply {
            if (raw == null) withValueBackReference(Data.RAW_CONTACT_ID, 0) else withValue(Data.RAW_CONTACT_ID, raw)
        }

    private fun insertName(raw: String?, name: String): Operation = insert(raw, StructuredName.CONTENT_ITEM_TYPE)
        .withValue(StructuredName.DISPLAY_NAME, name).build()

    private fun insertPhone(raw: String?, number: String): Operation = insert(raw, Phone.CONTENT_ITEM_TYPE)
        .withValue(Phone.NUMBER, number).withValue(Phone.TYPE, Phone.TYPE_OTHER).build()

    companion object {
        private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).toHexString()

        fun allowed(context: Context) = Feature.CONTACTS.active(context) &&
            Feature.CONTACT_WRITE.optedIn(context) && context.hasPermission(permission.WRITE_CONTACTS)
    }
}
