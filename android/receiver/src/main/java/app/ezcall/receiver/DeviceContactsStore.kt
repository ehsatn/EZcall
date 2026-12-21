package app.ezcall.receiver

import android.annotation.SuppressLint
import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.security.MessageDigest

internal const val DEVICE_CONTACT_PREFIX = "device:"
internal const val DEVICE_CONTACT_LIMIT = 5_000

internal class DeviceContactsStore(context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("device-contacts.json"))
    private val atRest = ReceiverAtRest(context)

    private fun load(): List<ReceivedContact> = try {
        val stored = file.readAtRest(atRest)
        val contacts = JSONArray(stored.bytes.toString(Charsets.UTF_8)).read(DEVICE_CONTACT_LIMIT) { row ->
            row.contact()?.copy(deviceFavorite = row.opt("favorite") as? Boolean)
        }
        if (!stored.sealed) runCatching {
            write(stored.bytes)
            file.removeLegacyBackups()
        }
        contacts
    } catch (error: FileNotFoundException) {
        if (file.baseFile.exists()) throw error
        emptyList()
    }

    fun loadOrEmpty() = runCatching { load() }.getOrDefault(emptyList())

    fun clear() {
        file.delete()
        val base = file.baseFile
        listOf(base, base.resolveSibling("${base.name}.new"), base.resolveSibling("${base.name}.bak"))
            .forEach { it.delete() }
    }

    fun migrateFavorites(legacy: Set<String>): List<ReceivedContact> {
        val contacts = load()
        val updated = contacts.map { contact ->
            if (contact.deviceFavorite == null && contact.id in legacy) contact.copy(deviceFavorite = true)
            else contact
        }
        if (updated != contacts) {
            save(updated)
            // The paired vault may be deleted as soon as migration returns.
            check(load() == updated)
        }
        return updated
    }

    fun importContacts(selected: List<ReceivedContact>): List<ReceivedContact> {
        val existing = load().associateBy { it.id }
        val imports = selected.map { contact ->
            val previous = existing[contact.id]
            contact.copy(deviceFavorite = if (previous == null) false else previous.deviceFavorite)
        }
        val updated = (imports + existing.values).distinctBy { it.id }
        require(updated.size <= DEVICE_CONTACT_LIMIT)
        save(updated)
        return updated
    }

    fun setFavorite(id: String, favorite: Boolean): List<ReceivedContact> {
        val contacts = load()
        require(contacts.any { it.id == id })
        val updated = contacts.map { if (it.id == id) it.copy(deviceFavorite = favorite) else it }
        save(updated)
        return updated
    }

    fun remove(id: String): List<ReceivedContact> {
        val updated = load().filterNot { it.id == id }
        save(updated)
        return updated
    }

    private fun save(contacts: List<ReceivedContact>) {
        val bytes = JSONArray(contacts.map {
            JSONObject().put("id", it.id).put("name", it.name).put("numbers", JSONArray(it.numbers))
                .put("favorite", it.deviceFavorite)
        }).toString().toByteArray()
        write(bytes)
    }

    private fun write(bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(atRest.encrypt(bytes))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

@SuppressLint("MissingPermission")
internal fun Context.devicePhoneContacts(): List<ReceivedContact> {
    val columns = arrayOf(Phone.LOOKUP_KEY, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER)
    val entries = linkedMapOf<String, Pair<String, MutableSet<String>>>()
    checkNotNull(contentResolver.query(Phone.CONTENT_URI, columns, null, null, null)).use { cursor ->
        while (cursor.moveToNext()) {
            val key = cursor.getString(0)?.takeIf(String::isNotBlank) ?: continue
            val number = cursor.getString(2)?.trim()?.take(128)?.takeIf(String::isNotBlank) ?: continue
            if (key !in entries && entries.size == DEVICE_CONTACT_LIMIT) continue
            val entry = entries.getOrPut(key) { cursor.getString(1).orEmpty().take(256) to linkedSetOf() }
            if (entry.second.size < 32) entry.second.add(number)
        }
    }
    val digest = MessageDigest.getInstance("SHA-256")
    return entries.map { (key, entry) ->
        val id = DEVICE_CONTACT_PREFIX + digest.digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        ReceivedContact(id, entry.first, entry.second.toList())
    }
}
