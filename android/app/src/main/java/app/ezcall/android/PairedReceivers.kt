package app.ezcall.android

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.UUID

internal enum class ReceiverPlatform(val diagnosticRole: String, val label: String) {
    IOS("iphone_receiver", "iOS"),
    ANDROID("android_receiver", "Android");

    companion object {
        private val iphoneOrIpad = Regex("""\bi(?:phone|pad)(?=\b|\d)""", RegexOption.IGNORE_CASE)
        private val android = Regex("""\bandroid\b""", RegexOption.IGNORE_CASE)

        fun fromRole(role: String?) = entries.firstOrNull { it.diagnosticRole == role }

        fun detect(role: String?, name: String?) = fromRole(role) ?: when {
            name == null -> null
            iphoneOrIpad.containsMatchIn(name) -> IOS
            android.containsMatchIn(name) -> ANDROID
            else -> null
        }
    }
}

internal data class ReceiverDevice(
    val id: String, val name: String?, val connected: Boolean, val paused: Boolean, val platform: ReceiverPlatform? = null,
    val needsRepair: Boolean = false,
)

/** Decrypts credentials for unpaused records and reports every record whose key could not be opened. */
internal fun <T> loadPairedCredentials(
    snapshot: List<T>,
    paused: (T) -> Boolean,
    decrypt: (T) -> ByteArray,
    failed: (T, Throwable) -> Unit,
): List<Pair<T, ByteArray>> = snapshot.filterNot(paused).mapNotNull { record ->
    try {
        record to decrypt(record)
    } catch (error: Exception) {
        failed(record, error)
        null
    }
}

internal class PairedReceivers(context: Context) {
    private val preferences = context.getSharedPreferences("pair", Context.MODE_PRIVATE)
    private val keys = PairKey(context)

    data class Record(val id: String, val name: String?, val legacy: Boolean, val paused: Boolean, val encrypted: String,
                      val platform: ReceiverPlatform? = null, val needsRepair: Boolean = false) {
        fun device(connected: Boolean = false) =
            ReceiverDevice(id, name, connected, paused, ReceiverPlatform.detect(platform?.diagnosticRole, name),
                needsRepair)
    }

    fun records(): List<Record> {
        val old = preferences.getString("secret", null)
        if (old != null) {
            val migrated = Record(UUID.randomUUID().toString(), null, legacy = true, paused = false, old)
            check(preferences.edit().putString(PREFIX + migrated.id, encode(migrated))
                .remove("secret").remove("next").remove("relayEnabled").commit())
        }
        return preferences.all.mapNotNull { (key, value) ->
            if (!key.startsWith(PREFIX)) return@mapNotNull null
            val stored = JSONObject(value as String)
            Record(key.removePrefix(PREFIX), stored.optString("name").takeIf(String::isNotBlank),
                stored.getBoolean("legacy"), stored.optBoolean("paused"), stored.getString("key"),
                ReceiverPlatform.fromRole(stored.optString("platform")), stored.optBoolean("needsRepair"))
        }.sortedBy { it.id }
    }

    fun credentials(snapshot: List<Record>): List<Pair<Record, ByteArray>> =
        loadPairedCredentials(snapshot, paused = { it.paused }, decrypt = { keys.decrypt(it.encrypted) },
            failed = { record, error ->
                if (!record.needsRepair) {
                    Log.w(TAG, "Could not decrypt paired receiver credential: ${error.javaClass.simpleName}")
                    runCatching { update(record.copy(needsRepair = true)) }
                }
            }).onEach { (record, _) ->
            if (record.needsRepair) runCatching { update(record.copy(needsRepair = false)) }
        }

    fun save(record: Record?, id: String, name: String?, legacy: Boolean, secret: ByteArray?, platform: ReceiverPlatform? = null) {
        val encrypted = if (secret == null) checkNotNull(record).encrypted else keys.encrypt(secret)
        update(Record(id, name ?: record?.name, legacy, paused = false, encrypted, platform ?: record?.platform))
    }

    fun pause(id: String, paused: Boolean) {
        records().firstOrNull { it.id == id }?.let { update(it.copy(paused = paused)) }
    }

    fun forget(id: String) {
        check(preferences.edit().remove(PREFIX + id).commit())
    }

    private fun update(record: Record) {
        check(preferences.edit().putString(PREFIX + record.id, encode(record)).commit())
    }

    private fun encode(record: Record) = JSONObject().put("name", record.name).put("legacy", record.legacy)
        .put("paused", record.paused).put("key", record.encrypted).put("platform", record.platform?.diagnosticRole)
        .put("needsRepair", record.needsRepair).toString()

    companion object {
        const val LIMIT = 8
        private const val PREFIX = "receiver."
        private const val TAG = "EzcallPair"
        fun exists(context: Context): Boolean {
            val preferences = context.getSharedPreferences("pair", Context.MODE_PRIVATE)
            return preferences.contains("secret") || preferences.all.keys.any { it.startsWith(PREFIX) }
        }
    }
}
