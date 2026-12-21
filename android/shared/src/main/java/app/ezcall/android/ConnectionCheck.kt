package app.ezcall.android

import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import app.ezcall.shared.R
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

enum class LinkStage(val label: String) {
    PREREQUISITES("ez_link_check_ready"), DISCOVERY("ez_link_check_discovery"),
    GATT("ez_link_check_gatt"), SERVICES("ez_link_check_services"),
    AUTHENTICATION("ez_link_check_auth"), ROUND_TRIP("ez_link_check_round_trip")
}

enum class LinkIssue(val label: String) {
    BLUETOOTH_OFF("ez_link_check_bluetooth_off"), PERMISSION_DENIED("ez_link_check_permission"),
    NOT_PAIRED("ez_link_check_not_paired"), PAUSED("ez_link_check_paused"),
    RELAY_OFF("ez_link_check_relay_off"), LOCATION_OFF("ez_link_check_location"),
    SCAN_FAILED("ez_link_check_scan_failed"), GATT_FAILED("ez_link_check_gatt_failed"),
    SERVICES_FAILED("ez_link_check_services_failed"), AUTH_FAILED("ez_link_check_auth_failed"),
    LINK_LOST("ez_link_check_link_lost"), TIMEOUT("ez_link_check_timeout"),
    SEND_FAILED("ez_link_check_send_failed")
}

data class LinkSignal(val stage: LinkStage, val issue: LinkIssue? = null, val status: Int? = null)

fun LinkSignal.recoveryHint(restricted: Boolean): String? = when (issue) {
    LinkIssue.PERMISSION_DENIED -> "ez_link_check_allow"
    LinkIssue.AUTH_FAILED, LinkIssue.NOT_PAIRED -> "ez_link_check_pair"
    LinkIssue.TIMEOUT, LinkIssue.LINK_LOST, LinkIssue.SCAN_FAILED, LinkIssue.SEND_FAILED,
    LinkIssue.GATT_FAILED, LinkIssue.SERVICES_FAILED -> when {
        restricted -> "ez_link_check_restricted"
        stage == LinkStage.ROUND_TRIP -> "ez_link_check_reply"
        else -> "ez_link_check_near"
    }
    else -> null
}

data class LinkAttempt(val signal: LinkSignal, val elapsedMs: Long, val milestones: List<LinkStage>,
                                val id: String, val timeline: List<JSONObject>, val responder: Boolean = false,
                                val delivery: JSONObject? = null) {
    fun summary(context: Context, number: Int): String {
        val result = signal.issue?.let { context.linkCheckText(it.label) } ?: context.linkCheckText("ez_test_passed")
        val detail = signal.status?.let { "$result ($it)" } ?: result
        return context.linkCheckText("ez_link_check_attempt", number, context.linkCheckText(signal.stage.label), detail, elapsedMs)
    }

    fun json() = JSONObject().put("stage", signal.stage.name.lowercase()).put("elapsed_ms", elapsedMs)
        .put("milestones", JSONArray(milestones.map { it.name.lowercase() }))
        .put("error", signal.issue?.name?.lowercase()).put("status", signal.status)
        .put("attempt_id", id).put("observation", if (responder) "responder" else "initiator")
        .put("timeline", JSONArray(timeline))
        .put("pong_delivery", delivery?.takeIf { it.length() > 0 })
}

object ConnectionCheck {
    const val PONG_LOG_TAG = "EzcallPong"
    private val handler = Handler(Looper.getMainLooper())
    private var send: ((String) -> Boolean)? = null
    private var retryPing = false
    private var authenticatedOnly: (() -> Boolean)? = null
    private var reconnect: (() -> Unit)? = null
    private var changed: (() -> Unit)? = null
    private var request: String? = null
    private var sentAt = 0L
    private var responseMs: Long? = null
    private var resent = false
    private var profile: JSONObject? = null
    private var context: Context? = null
    private var reportContext: Context? = null
    private var serviceRunning: (() -> Boolean)? = null
    private var attemptId = ""
    private var started = 0L
    private var last = LinkSignal(LinkStage.DISCOVERY)
    private var failure: LinkSignal? = null
    private val milestones = linkedSetOf<LinkStage>()
    private val timeline = mutableListOf<JSONObject>()
    private val results = mutableListOf<LinkAttempt>()
    private var peerProfile: JSONObject? = null
    private val peerResults = mutableListOf<LinkAttempt>()
    private val pongDelivery = mutableMapOf<String, JSONObject>()
    private var reportGeneration = 0
    val running get() = send != null
    val pendingRequestId get() = request
    val stage get() = if (request != null) LinkStage.ROUND_TRIP else last.stage

    fun reset(context: Context? = reportContext) {
        reportGeneration++
        handler.removeCallbacks(poll)
        clearPending()
        last = LinkSignal(LinkStage.DISCOVERY)
        failure = null
        milestones.clear()
        timeline.clear()
        results.clear()
        peerResults.clear()
        pongDelivery.clear()
        profile = null
        peerProfile = null
        context?.getSharedPreferences("connection_tests", Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
        reportContext = null
    }

    fun start(context: Context, role: String, nearby: Boolean, blocked: LinkIssue?,
              ping: (String) -> Boolean, reconnect: () -> Unit,
              authenticatedOnly: (() -> Boolean)? = null, retryPing: Boolean = false,
              serviceRunning: () -> Boolean, changed: () -> Unit) {
        if (running) return
        results.clear()
        this.context = context.applicationContext
        reportContext = context.applicationContext
        this.serviceRunning = serviceRunning
        profile = profile(context, role, nearby, serviceRunning())
        this.changed = changed
        send = ping
        this.retryPing = retryPing
        this.authenticatedOnly = authenticatedOnly
        this.reconnect = reconnect
        begin(if (blocked == null) last.stage else LinkStage.PREREQUISITES)
        if (blocked != null) finish(LinkSignal(LinkStage.PREREQUISITES, blocked), retry = false) else poll.run()
    }

    fun signal(stage: LinkStage, issue: LinkIssue? = null, status: Int? = null) {
        val signal = LinkSignal(stage, issue, status?.takeIf { it in 0..65_535 })
        val updated = signal != last
        last = signal
        if (!running) return
        milestones += stage
        if (updated) record(stage.name.lowercase(), signal)
        if (issue == null && (failure?.stage?.ordinal ?: stage.ordinal) < stage.ordinal) failure = null
        if (issue != null) failure = last
        if (updated) changed?.invoke()
    }

    fun reply(id: String) {
        val expected = request
        if (expected != id) {
            val reason = if (expected == null) "no_pending_request" else "request_id_mismatch"
            Log.i(PONG_LOG_TAG, "attempt=$id pong_rejected reason=$reason expected=$expected")
            return
        }
        responseMs = elapsed(sentAt)
        Log.i(PONG_LOG_TAG, "attempt=$id pong_accepted rtt_ms=$responseMs")
        record("pong_received")
        finish(LinkSignal(LinkStage.ROUND_TRIP), retry = false)
    }

    fun receivedPong(id: String, rejected: Boolean = false) {
        if (request == id.lowercase()) record(if (rejected) "pong_rejected" else "pong_decoded")
    }

    fun pongSubmitted(id: String, status: Int) {
        val delivery = pongDelivery[id.lowercase()] ?: return
        delivery.put("submit_status", status.takeIf { it in 0..65_535 })
            .put("submitted", status == 0 || delivery.optBoolean("submitted"))
    }

    fun pongCallback(id: String, status: Int, final: Boolean) {
        pongDelivery[id.lowercase()]?.put("callback", true)
            ?.put("callback_status", status.takeIf { it in 0..65_535 })?.put("complete", final && status == 0)
        if (final || status != 0) saveReport()
    }

    fun pongInterrupted(id: String, timeout: Boolean = false) {
        val delivery = pongDelivery[id.lowercase()] ?: return
        delivery.put(if (timeout) "timed_out" else "abandoned", true)
        saveReport()
    }

    fun respond(context: Context, role: String, nearby: Boolean, serviceRunning: Boolean, id: String,
                diagnostic: Boolean, queuePong: () -> Boolean): Boolean {
        val received = SystemClock.elapsedRealtime()
        val generation = reportGeneration
        val reportId = id.lowercase()
        val delivery = if (diagnostic && DiagnosticReportWire.validId(reportId)) JSONObject().also {
            pongDelivery[reportId] = it
        } else null
        val queued = queuePong()
        if (generation != reportGeneration) return queued
        if (delivery != null) {
            peerProfile = runCatching { profile(context, role, nearby, serviceRunning) }.getOrNull()
            if (peerProfile == null) {
                pongDelivery.remove(reportId)
                return queued
            }
            reportContext = context.applicationContext
            val error = if (queued) null else LinkIssue.SEND_FAILED
            val took = elapsed(received)
            val steps = listOf(step("ping_received", 0, context, serviceRunning),
                step(if (queued) "pong_queued" else "round_trip", took, context, serviceRunning,
                    LinkSignal(LinkStage.ROUND_TRIP, error)))
            peerResults.removeAll { it.id == reportId }
            if (peerResults.size == 2) pongDelivery.remove(peerResults.removeAt(0).id)
            peerResults += LinkAttempt(LinkSignal(LinkStage.ROUND_TRIP, error), took,
                listOf(LinkStage.ROUND_TRIP), reportId, steps, responder = true, delivery = delivery)
            saveReport()
        }
        return queued
    }

    fun detail(context: Context): String? {
        val lines = results.mapIndexed { index, attempt -> attempt.summary(context, index + 1) }.toMutableList()
        if (!running && results.isNotEmpty()) {
            responseMs?.let {
                lines += context.linkCheckText(if (resent) "ez_link_check_resent" else "ez_link_check_rtt", it)
            }
            results.last().signal.recoveryHint(profile?.optBoolean("background_restricted") == true)
                ?.let { lines += context.linkCheckText(it) }
        }
        val progress = if (running) listOf(context.linkCheckText("ez_link_check_testing", context.linkCheckText(stage.label))) else emptyList()
        return (lines + progress).takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    fun report(): JSONObject? {
        if (running) return null
        val attempts = results.filter { it.signal.issue != null || it.signal.stage == LinkStage.ROUND_TRIP }
        if (attempts.isEmpty() && peerResults.isEmpty()) return null
        return JSONObject().put("schema", 2).put("test", if (attempts.isEmpty()) peerProfile else profile)
            .put("attempts", JSONArray(attempts.map(LinkAttempt::json)))
            .apply { if (peerResults.isNotEmpty()) put("peer_attempts", JSONArray(peerResults.map(LinkAttempt::json))) }
    }

    fun receiverReport(context: Context, nearby: Boolean, running: Boolean, probes: JSONArray): JSONObject {
        return (latestReport(context) ?: JSONObject().put("schema", 2)
            .put("test", profile(context, "android_receiver", nearby, running)).put("attempts", JSONArray()))
            .put("audio_probes", probes)
    }

    fun latestReport(context: Context): JSONObject? {
        val current = report()
        val prefs = context.getSharedPreferences("connection_tests", Context.MODE_PRIVATE)
        val saved = runCatching { JSONObject(prefs.getString("latest", null) ?: return current) }.getOrNull()
            ?.takeIf { prefs.getString("build", null) == Build.FINGERPRINT } ?: return current
        val latest = current ?: return saved
        for (key in listOf("attempts", "peer_attempts")) {
            if ((latest.optJSONArray(key)?.length() ?: 0) == 0) {
                saved.optJSONArray(key)?.let { latest.put(key, it) }
            }
        }
        return latest
    }

    private fun saveReport() {
        val app = reportContext ?: return
        if (running) return
        val report = latestReport(app) ?: return
        app.getSharedPreferences("connection_tests", Context.MODE_PRIVATE).edit()
            .putString("build", Build.FINGERPRINT).putString("latest", report.toString()).apply()
    }

    private val poll = object : Runnable {
        override fun run() {
            val ping = send ?: return
            if (request == null) {
                if (authenticatedOnly?.invoke() == true) {
                    finish(LinkSignal(LinkStage.AUTHENTICATION), retry = false)
                    return
                }
                val id = attemptId
                if (runCatching { ping(id) }.getOrElse {
                        signal(LinkStage.ROUND_TRIP, LinkIssue.SEND_FAILED)
                        false
                    }) {
                    request = id
                    sentAt = SystemClock.elapsedRealtime()
                    failure = null
                    milestones += LinkStage.ROUND_TRIP
                    record("ping_sent")
                    Log.i(PONG_LOG_TAG, "attempt=$id ping_queued")
                    changed?.invoke()
                }
            }
            val waitSince = if (request == null) started else sentAt
            val waitFor = if (request == null) 16_000 else 6_000
            val waiting = SystemClock.elapsedRealtime() - waitSince
            if (waiting >= waitFor) {
                val timeout = failure ?: LinkSignal(stage, LinkIssue.TIMEOUT)
                finish(timeout, retry = results.isEmpty())
            } else {
                val id = request
                if (retryPing && id != null && waiting >= 3_000 && failure == null) {
                    retryPing = false
                    if (runCatching { ping(id) }.getOrDefault(false)) {
                        resent = true
                        record("ping_sent")
                        Log.i(PONG_LOG_TAG, "attempt=$id ping_retry_queued")
                    }
                }
                handler.postDelayed(this, 250)
            }
        }
    }

    private fun begin(initialStage: LinkStage = last.stage) {
        responseMs = null
        resent = false
        started = SystemClock.elapsedRealtime()
        attemptId = UUID.randomUUID().toString()
        timeline.clear()
        milestones.clear()
        milestones += initialStage
        record(initialStage.name.lowercase())
        failure = null
        request = null
        changed?.invoke()
    }

    private fun finish(result: LinkSignal, retry: Boolean) {
        handler.removeCallbacks(poll)
        if (result.issue != null || timeline.lastOrNull()?.optString("step") != "pong_received") {
            record(result.stage.name.lowercase(), result)
        }
        val issue = result.issue
        if (request != null && issue != null) {
            Log.i(PONG_LOG_TAG, "attempt=$attemptId test_failed issue=${issue.name.lowercase()} status=${result.status} wait_ms=${elapsed(sentAt)}")
        }
        results += LinkAttempt(result, elapsed(started), (milestones + result.stage).toList(), attemptId, timeline.toList())
        request = null
        if (retry) {
            begin()
            runCatching { reconnect?.invoke() }
            handler.post(poll)
        } else {
            val listener = changed
            clearPending()
            saveReport()
            listener?.invoke()
        }
    }

    private fun clearPending() {
        request = null
        send = null
        retryPing = false
        authenticatedOnly = null
        reconnect = null
        serviceRunning = null
        context = null
        changed = null
    }

    private fun elapsed(since: Long) = (SystemClock.elapsedRealtime() - since).coerceIn(0, 120_000)

    private fun record(name: String, signal: LinkSignal? = null) {
        val app = context ?: return
        // Keep the first stages and the most recent outcomes on noisy links.
        if (timeline.size == 24) timeline.removeAt(12)
        timeline += step(name, elapsed(started), app, serviceRunning?.invoke(), signal)
    }

    private fun step(name: String, elapsed: Long, context: Context, running: Boolean?, signal: LinkSignal? = null) =
        JSONObject().put("step", name).put("elapsed_ms", elapsed)
            .put("screen_on", context.getSystemService(PowerManager::class.java).isInteractive)
            .put("service_running", running).put("error", signal?.issue?.name?.lowercase()).put("status", signal?.status)

    private fun profile(context: Context, role: String, nearby: Boolean, running: Boolean): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val bluetooth = context.getSystemService(BluetoothManager::class.java).adapter
        val app = context.packageManager.getPackageInfo(context.packageName, 0)
        return JSONObject().put("role", role).put("model", Build.MODEL).put("os", Build.VERSION.RELEASE)
            .put("app", app.versionName).put("app_build", androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(app).toString())
            .put("firmware", Build.VERSION.INCREMENTAL).put("screen_on", power.isInteractive).put("service_running", running)
            .put("bluetooth_on", runCatching { bluetooth?.isEnabled }.getOrNull())
            .put("nearby_permission", nearby).put("power_save", power.isPowerSaveMode)
            .put("battery_optimized", !power.isIgnoringBatteryOptimizations(context.packageName))
            .put("background_restricted", if (Build.VERSION.SDK_INT >= 28) activity.isBackgroundRestricted else null)
    }
}

private fun Context.linkCheckText(name: String, vararg args: Any): String {
    val id = when (name) {
        "ez_test_passed" -> R.string.ez_test_passed
        "ez_link_check_testing" -> R.string.ez_link_check_testing
        "ez_link_check_attempt" -> R.string.ez_link_check_attempt
        "ez_link_check_ready" -> R.string.ez_link_check_ready
        "ez_link_check_discovery" -> R.string.ez_link_check_discovery
        "ez_link_check_gatt" -> R.string.ez_link_check_gatt
        "ez_link_check_services" -> R.string.ez_link_check_services
        "ez_link_check_auth" -> R.string.ez_link_check_auth
        "ez_link_check_round_trip" -> R.string.ez_link_check_round_trip
        "ez_link_check_bluetooth_off" -> R.string.ez_link_check_bluetooth_off
        "ez_link_check_permission" -> R.string.ez_link_check_permission
        "ez_link_check_not_paired" -> R.string.ez_link_check_not_paired
        "ez_link_check_paused" -> R.string.ez_link_check_paused
        "ez_link_check_relay_off" -> R.string.ez_link_check_relay_off
        "ez_link_check_location" -> R.string.ez_link_check_location
        "ez_link_check_scan_failed" -> R.string.ez_link_check_scan_failed
        "ez_link_check_gatt_failed" -> R.string.ez_link_check_gatt_failed
        "ez_link_check_services_failed" -> R.string.ez_link_check_services_failed
        "ez_link_check_auth_failed" -> R.string.ez_link_check_auth_failed
        "ez_link_check_link_lost" -> R.string.ez_link_check_link_lost
        "ez_link_check_timeout" -> R.string.ez_link_check_timeout
        "ez_link_check_send_failed" -> R.string.ez_link_check_send_failed
        "ez_link_check_rtt" -> R.string.ez_link_check_rtt
        "ez_link_check_resent" -> R.string.ez_link_check_resent
        "ez_link_check_allow" -> R.string.ez_link_check_allow
        "ez_link_check_pair" -> R.string.ez_link_check_pair
        "ez_link_check_restricted" -> R.string.ez_link_check_restricted
        "ez_link_check_reply" -> R.string.ez_link_check_reply
        "ez_link_check_near" -> R.string.ez_link_check_near
        else -> error("Unknown link check string: $name")
    }
    return getString(id, *args)
}

fun reportPreferences(context: Context) =
    context.getSharedPreferences("diagnostic_upload", Context.MODE_PRIVATE)

fun reportCoolingDown(context: Context) =
    reportPreferences(context).getLong("next", 0L) > System.currentTimeMillis()

fun uploadDiagnosticReport(context: Context, report: ByteArray, legacy: (() -> ByteArray)? = null,
                                    previous: (() -> ByteArray)? = null): Boolean {
    if (reportCoolingDown(context)) return false
    val prefs = reportPreferences(context)
    val install = prefs.getString("install", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("install", it).apply()
    }
    val connection = URL("https://ezcall-push.chbkn.dev/v1/reports").openConnection() as HttpURLConnection
    val status = try {
        connection.requestMethod = "POST"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 5_000
        connection.readTimeout = 9_000
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("X-Ezcall-Report-ID", install)
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(report.size)
        connection.outputStream.use { it.write(report) }
        val code = connection.responseCode
        val seconds = when {
            code == 204 -> 86400
            code == 429 && connection.getHeaderField("X-Ezcall-Limit") == "report-day" ->
                connection.getHeaderFieldInt("Retry-After", 0).coerceIn(0, 86400)
            else -> 0
        }
        if (seconds > 0) prefs.edit().putLong("next", System.currentTimeMillis() + seconds * 1000L).apply()
        code
    } finally {
        connection.disconnect()
    }
    if (status == HttpURLConnection.HTTP_BAD_REQUEST && legacy != null) {
        if (previous != null) return uploadDiagnosticReport(context, previous(), legacy)
        return uploadDiagnosticReport(context, legacy())
    }
    return status == HttpURLConnection.HTTP_NO_CONTENT
}
