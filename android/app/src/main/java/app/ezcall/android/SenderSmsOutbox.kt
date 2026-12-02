package app.ezcall.android

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject

internal fun Context.smsManager(subscription: Int?): SmsManager {
    @Suppress("DEPRECATION")
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val manager = getSystemService(SmsManager::class.java)
        if (subscription == null) manager else manager.createForSubscriptionId(subscription)
    } else if (subscription == null) SmsManager.getDefault() else SmsManager.getSmsManagerForSubscriptionId(subscription)
}

internal class SenderSmsOutbox(private val context: Context) {
    private val store = senderSmsStore(context)

    private fun load() = store.schedules()
    private fun save(outbox: JSONObject) {
        check(PairedReceivers.exists(context))
        trimSmsScheduleHistory(outbox)
        store.saveSchedules(outbox)
    }

    fun receipt(receiver: String, request: String): String? = store.receipt(receiver, request)?.state

    // Commit the request ID before returning control to the modem. After a crash it is uncertain, never retried.
    fun reserve(receiver: String, request: String): Boolean = store.reserve(receiver, request)

    fun confirm(receiver: String, request: String) = store.confirm(receiver, request)

    fun schedule(receiver: String, request: String, number: String, body: String, at: Long, sim: Any?): Boolean {
        val now = System.currentTimeMillis()
        if (!Feature.SEND_SMS.active(context)) return false
        val outbox = load()
        store.receipt(receiver, request)?.let { receipt ->
            val existing = outbox.optJSONObject(receipt.id)
            return existing != null && existing.optString("receiver") == receiver &&
                existing.optString("state") !in setOf("failed", "canceled")
        }
        if (!validScheduleTime(at, now)) return false
        if (outbox.keys().asSequence().count { outbox.getJSONObject(it).isActiveSchedule() } >= 50) return false
        val subscription = SenderSim(context).resolve(sim, calls = false)
        if (context.smsManager(subscription).divideMessage(body).size !in 1..8) return false
        val entry = JSONObject().put("state", "scheduled").put("at", at).put("address", number)
            .put("body", body).put("sim", subscription).put("receiver", receiver)
        if (!store.reserve(receiver, request, outbox.put(smsReceiptID(receiver, request), entry))) return false
        if (runCatching { arm() }.isSuccess) return true
        finish(entry, "failed")
        save(outbox)
        return false
    }

    fun revokePending() {
        if (!PairedReceivers.exists(context)) return
        val outbox = load()
        if (cancelPending(outbox)) {
            save(outbox)
            arm()
        }
    }

    fun cancel(receiver: String, id: String): Boolean {
        val outbox = load()
        val entry = outbox.optJSONObject(id) ?: return false
        if (entry.optString("receiver") != receiver) return false
        if (entry.optString("state") == "canceled") return true
        if (entry.optString("state") != "scheduled") return false
        finish(entry, "canceled")
        save(outbox)
        runCatching { arm() }
        return true
    }

    fun list(receiver: String): JSONArray {
        val outbox = load()
        val rows = outbox.keys().asSequence().mapNotNull { id ->
            val item = outbox.getJSONObject(id)
            if (!item.has("at") || item.optString("receiver") != receiver) null
            else JSONObject().put("id", id).put("at", item.getLong("at"))
                .put("address", item.optString("address")).put("state", item.getString("state"))
        }.sortedByDescending { it.getLong("at") }.toList()
        return JSONArray(rows.filter(JSONObject::isActiveSchedule) + rows.filterNot(JSONObject::isActiveSchedule))
    }

    fun forgetReceiver(receiver: String) {
        val remaining = if (PairedReceivers.exists(context)) {
            load().also { outbox ->
                val ids = outbox.keys().asSequence()
                    .filter { outbox.getJSONObject(it).optString("receiver") == receiver }.toList()
                ids.forEach(outbox::remove)
            }
        } else null
        store.forget(receiver, remaining)
        arm()
    }

    fun arm() {
        val at = if (PairedReceivers.exists(context)) {
            val outbox = load()
            if (!Feature.SEND_SMS.active(context) && cancelPending(outbox)) save(outbox)
            val next = upcoming(outbox).minOfOrNull { it.second.getLong("at") }
            val timeout = outbox.keys().asSequence().map { outbox.getJSONObject(it) }
                .filter { it.optString("state") == "sending" }.minOfOrNull { it.getLong("deadline") }
            listOfNotNull(next, timeout).minOrNull()
        } else null
        setWake(at)
    }

    fun dispatch() {
        val paired = PairedReceivers(context).records().mapTo(mutableSetOf()) { it.id }
        if (paired.isEmpty()) return
        val outbox = load()
        val now = System.currentTimeMillis()
        // The current wake is consumed. Leave a recovery alarm before changing durable send state.
        setWake(now + SEND_TIMEOUT)
        if (!Feature.SEND_SMS.active(context)) cancelPending(outbox)
        for (id in outbox.keys()) {
            val item = outbox.getJSONObject(id)
            if (item.optString("state") == "sending" && item.getLong("deadline") <= now) finish(item, "unconfirmed")
        }
        for ((id, item) in upcoming(outbox).filter { it.second.getLong("at") <= now }) {
            if (item.optString("receiver") !in paired || now - item.getLong("at") > LATE || !Feature.SEND_SMS.active(context)) {
                finish(item, "failed")
                continue
            }
            val address = item.getString("address")
            val partsAndManager = runCatching {
                val routes = SenderSim(context)
                val stored = item.opt("sim")
                val subscription = runCatching { routes.resolve(stored, calls = false) }.getOrElse { error ->
                    // Without phone-state permission Android exposes only the system's default SMS line.
                    routes.resolve(null, calls = false).takeIf { it != null && it == stored } ?: throw error
                }
                val manager = context.smsManager(subscription)
                manager to manager.divideMessage(item.getString("body"))
            }.getOrNull()
            if (partsAndManager == null || partsAndManager.second.size !in 1..8) {
                finish(item, "failed")
                continue
            }
            val (manager, parts) = partsAndManager
            finish(item, "sending")
            item.put("deadline", now + SEND_TIMEOUT).put("remaining", SmsParts.waiting(parts.size).remaining)
            save(outbox)
            val callbacks = arrayListOf<PendingIntent>()
            if (runCatching {
                for (index in parts.indices) {
                    callbacks += pending(Intent(context, SenderSmsAlarm::class.java).setAction(SENT)
                        .setData(Uri.parse("xcall-schedule://sent/$id/$index")))
                }
                manager.sendMultipartTextMessage(address, null, parts, callbacks, null)
            }.isFailure) {
                finish(item, "unconfirmed")
                callbacks.forEach(PendingIntent::cancel)
            }
        }
        save(outbox)
        arm()
        RelayService.notifySmsSchedules()
    }

    fun sent(id: String, part: Int, succeeded: Boolean) {
        if (!PairedReceivers.exists(context)) return
        val outbox = load()
        val item = outbox.optJSONObject(id) ?: return
        if (item.optString("state") != "sending") return
        val parts = SmsParts(item.getInt("remaining"), item.optBoolean("failed"))
        if (!parts.record(part, succeeded)) return
        item.put("remaining", parts.remaining).put("failed", parts.failed)
        if (parts.remaining == 0) finish(item, if (parts.failed) "unconfirmed" else "sent")
        save(outbox)
        arm()
        RelayService.notifySmsSchedules()
    }

    private fun finish(item: JSONObject, state: String) {
        item.put("state", state)
        for (field in listOf("body", "sim", "deadline", "remaining", "failed")) item.remove(field)
    }

    private fun upcoming(outbox: JSONObject) = outbox.keys().asSequence()
        .map { it to outbox.getJSONObject(it) }.filter { it.second.optString("state") == "scheduled" }.toList()

    private fun cancelPending(outbox: JSONObject): Boolean {
        val pending = upcoming(outbox)
        pending.forEach { (_, item) -> finish(item, "canceled") }
        return pending.isNotEmpty()
    }

    private fun pending(intent: Intent, repeat: Boolean = false) = PendingIntent.getBroadcast(context, 0, intent,
        PendingIntent.FLAG_IMMUTABLE or (if (repeat) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_ONE_SHOT))

    private fun setWake(at: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val wake = pending(Intent(context, SenderSmsAlarm::class.java).setAction(ALARM), repeat = true)
        if (at == null) alarms.cancel(wake)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake)
    }

    companion object {
        const val ALARM = "app.ezcall.android.SCHEDULE_WAKE"
        const val SENT = "app.ezcall.android.SCHEDULE_SENT"
        private const val SEND_TIMEOUT = 60_000L
        private const val LATE = 60 * 60 * 1_000L
        fun validScheduleTime(at: Long, now: Long) = at in (now + 5_000)..(now + 30 * 24 * LATE)
    }
}

private fun JSONObject.isActiveSchedule() = optString("state").let { it == "scheduled" || it == "sending" }

internal fun trimSmsScheduleHistory(outbox: JSONObject) {
    val history = outbox.keys().asSequence().filterNot { outbox.getJSONObject(it).isActiveSchedule() }
        .groupBy { outbox.getJSONObject(it).getString("receiver") }
    history.values.forEach { ids ->
        ids.sortedByDescending { outbox.getJSONObject(it).getLong("at") }.drop(50).forEach(outbox::remove)
    }
}

internal class SenderSmsAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val queue = SenderSmsOutbox(context)
        runCatching {
            when (intent.action) {
                SenderSmsOutbox.ALARM -> queue.dispatch()
                SenderSmsOutbox.SENT -> {
                    val (id, index) = intent.data?.pathSegments?.takeIf { it.size == 2 } ?: return
                    queue.sent(id, index.toIntOrNull() ?: return, resultCode == Activity.RESULT_OK)
                }
                Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED -> queue.arm()
            }
        }
    }
}
