package app.ezcall.receiver

import app.ezcall.android.SmsCursor
import android.content.Context
import android.telephony.PhoneNumberUtils
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ReceivedCall(val id: String, val address: String, val date: Long, val state: String,
                                 val simulated: Boolean, val testAudioConfirmation: Boolean = false,
                                 val testAudioDiagnostics: Boolean = false, val kind: CallKind? = null,
                                 val control: RemoteCallControl? = null, val sim: Int? = null,
                                 val controlOffered: Boolean? = null)
internal enum class CallKind { INCOMING, OUTGOING, MISSED }
internal data class ReceivedSms(val id: String, val address: String, val body: String, val date: Long, val direction: String,
                                val row: Long? = null, val read: Boolean? = null)
internal data class ReceivedContact(val id: String, val name: String, val numbers: List<String>,
                                    val contactKey: String? = null, val revision: String? = null) {
    val favoriteKey get() = contactKey ?: id
}

internal fun retainContactFavorites(previous: List<ReceivedContact>, next: List<ReceivedContact>,
                                    favorites: Set<String>): Set<String> {
    if (favorites.isEmpty()) return favorites
    val legacy = previous.filter { it.contactKey == null && it.id in favorites }.associateBy { it.id }
    return next.mapNotNullTo(mutableSetOf()) { contact ->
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

private val smsNumber = Regex("\\+?[0-9]{7,15}")
internal fun conversationKey(address: String, country: String = ""): String {
    val number = smsRecipient(address) ?: return address.trim()
    if (number.startsWith('+') || country.isEmpty()) return number
    return PhoneNumberUtils.formatNumberToE164(number, country) ?: number
}

internal data class SmsAttempt(val sms: ReceivedSms, val detail: String, val syncedID: String? = null)
internal const val SMS_CHECKING = "Checking SMS status on the sending phone…"
internal const val SMS_UNCONFIRMED = "No SMS confirmation received. Check the sending phone before retrying."

internal fun reconcileAttempts(attempts: List<SmsAttempt>, before: List<ReceivedSms>, after: List<ReceivedSms>,
                              country: String = ""): List<SmsAttempt> {
    if (attempts.isEmpty()) return attempts
    val known = before.mapTo(mutableSetOf()) { it.id }
    val added = after.filter { it.direction == "out" && it.id !in known }.sortedBy { it.date }.toMutableList()
    return attempts.map { attempt ->
        val awaitingCopy = attempt.detail == "Sending SMS…" || attempt.detail == "SMS sent." ||
            attempt.detail == SMS_CHECKING || attempt.detail == SMS_UNCONFIRMED
        val match = if (attempt.syncedID == null && awaitingCopy) added.firstOrNull {
            conversationKey(it.address, country) == conversationKey(attempt.sms.address, country) && it.body == attempt.sms.body
        } else null
        if (match == null) attempt else {
            added.remove(match)
            attempt.copy(syncedID = match.id)
        }
    }
}

internal fun mergeSms(latest: Collection<ReceivedSms>, earlier: Collection<ReceivedSms>, keepHistory: Boolean = false): List<ReceivedSms> {
    val messages = (latest + earlier).distinctBy { it.id }.sortedByDescending { it.date }
    return if (keepHistory) messages else messages.take(100)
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
    val favoriteContacts: Set<String> = emptySet()
) {
    fun retainSharedData(texts: Boolean?, contacts: Boolean?): ReceiverData {
        var retained = this
        if (texts == false) {
            retained = retained.copy(messages = emptyList(), smsCursor = null, smsWorkflow = false, smsLocal = SmsLocal())
        }
        if (contacts == false) {
            retained = retained.copy(contacts = emptyList(), contactsVersion = null, favoriteContacts = emptySet())
        }
        return retained
    }

    fun mergeSmsPage(messages: Collection<ReceivedSms>, cursor: SmsCursor?) = copy(
        messages = mergeSms(messages.filterNot { it.id in smsLocal.deleted }, this.messages,
            keepHistory = cursor != null || smsWorkflow), smsCursor = cursor
    )

    private val contactNames by lazy {
        buildMap {
            for (contact in contacts) if (contact.name.isNotBlank()) {
                for (number in contact.numbers) putIfAbsent(conversationKey(number, country), contact.name)
            }
        }
    }

    fun name(number: String, unknown: String): String {
        if (number.isBlank()) return unknown
        return contactNames[conversationKey(number, country)] ?: number
    }
}

internal fun JSONObject.call(saved: Boolean = false): ReceivedCall? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val state = optString("state").takeIf { it in setOf("ringing", "dialing", "active", "held", "ended") } ?: return null
    return ReceivedCall(id, optString("address").take(128), optLong("date"), state, optBoolean("simulated"),
        optBoolean("test_audio_confirmation"), optBoolean("test_audio_diagnostics"),
        if (saved) CallKind.entries.firstOrNull { it.name == optString("kind") } else null,
        if (!saved && optBoolean("managed")) {
            val owner = optString("owner").takeIf { it in setOf("sender", "receiver", "other") } ?: return null
            RemoteCallControl(owner, optBoolean("hold"), optBoolean("take"), optBoolean("incoming"))
        } else null, if (!saved) app.ezcall.android.SimRoutes.subscriptionID(opt("sim")) else null,
        if (saved) null else opt("call_control") as? Boolean)
}

internal fun JSONObject.sms(): ReceivedSms? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val direction = optString("direction").takeIf { it == "in" || it == "out" } ?: return null
    return ReceivedSms(id, optString("address").take(128), optString("body").take(16_384), optLong("date"), direction,
        optLong("row", -1).takeIf { it > 0 }, opt("read") as? Boolean)
}

internal fun JSONObject.contact(): ReceivedContact? {
    val id = optString("id").takeIf { it.length in 1..128 } ?: return null
    val values = optJSONArray("numbers") ?: return null
    val numbers = (0 until minOf(values.length(), 32)).mapNotNull {
        (values.opt(it) as? String)?.take(128)?.takeIf(String::isNotBlank)
    }
    return ReceivedContact(id, optString("name").take(256), numbers, digest("contactKey"), digest("revision"))
}

private fun JSONObject.digest(field: String) = (opt(field) as? String)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }

internal fun <T> JSONArray.read(limit: Int, parse: (JSONObject) -> T?): List<T> =
    (0 until minOf(limit, length())).mapNotNull { optJSONObject(it)?.let(parse) }

internal class ReceiverVault(context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("relay.json"))
    private val requests = context.getSharedPreferences("receiver-requests", Context.MODE_PRIVATE)

    private var unreadable = false

    fun load(): ReceiverData = try {
        val value = JSONObject(file.readFully().toString(Charsets.UTF_8))
        ReceiverData(
            value.getJSONArray("calls").read(100) { it.call(saved = true) },
            value.getJSONArray("messages").let { it.read(it.length(), JSONObject::sms) },
            value.getJSONArray("contacts").read(5_000, JSONObject::contact), value.optString("country"),
            (value.opt("smsCursor") as? String)?.let(SmsCursor::decode), value.opt("contactsVersion") as? String,
            value.optBoolean("smsWorkflow"), SmsLocal.decode(value.optJSONObject("smsLocal")),
            value.optJSONArray("favoriteContacts")?.let { favorites ->
                (0 until minOf(favorites.length(), 5_000)).mapNotNull { (favorites.opt(it) as? String)?.take(128) }.toSet()
            }.orEmpty()
        )
    } catch (_: java.io.FileNotFoundException) {
        // A missing file is a new installation. A present but inaccessible file must survive.
        unreadable = file.baseFile.exists()
        ReceiverData()
    } catch (_: Exception) {
        unreadable = true
        ReceiverData()
    }

    fun save(data: ReceiverData) {
        check(!unreadable)
        val value = JSONObject()
            .put("country", data.country)
            .put("smsWorkflow", data.smsWorkflow).put("smsLocal", data.smsLocal.encode())
            .put("smsCursor", data.smsCursor?.encode())
            .put("contactsVersion", data.contactsVersion)
            .put("favoriteContacts", JSONArray(data.favoriteContacts.toList()))
            .put("calls", JSONArray(data.calls.map {
                JSONObject().put("id", it.id).put("address", it.address)
                    .put("date", it.date).put("state", "ended")
                    .put("kind", it.kind?.name)
            }))
            .put("messages", JSONArray(data.messages.map {
                JSONObject().put("id", it.id).put("address", it.address)
                    .put("date", it.date).put("direction", it.direction).put("body", it.body)
                    .put("row", it.row).put("read", it.read)
            }))
            .put("contacts", JSONArray(data.contacts.map {
                JSONObject().put("id", it.id).put("name", it.name).put("numbers", JSONArray(it.numbers))
                    .put("contactKey", it.contactKey).put("revision", it.revision)
            }))
        val stream = file.startWrite()
        try {
            stream.write(value.toString().toByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun pendingSms(): String? = requests.getString("pendingSms", null)?.takeIf {
        runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
    }

    fun savePendingSms(id: String?) {
        check(requests.edit().putString("pendingSms", id).commit())
    }

    fun clear() {
        file.delete()
        val base = file.baseFile
        check(listOf(base, base.resolveSibling("${base.name}.new"), base.resolveSibling("${base.name}.bak"))
            .none { it.exists() })
        savePendingSms(null)
        unreadable = false
    }
}
