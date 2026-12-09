package app.ezcall.android

import org.json.JSONArray
import org.json.JSONObject

internal object DiagnosticReportWire {
    const val REQUEST = "diagnostic_request"
    const val REPLY = "diagnostic_report"
    const val AUDIO_PROBE = "audio_probe"
    private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    fun validId(id: String) = idPattern.matches(id)

    fun receiverReport(body: JSONObject, expectedRole: String): JSONObject? {
        val profile = body.optJSONObject("test") ?: return null
        if (profile.optString("role") != expectedRole || expectedRole !in setOf("android_receiver", "iphone_receiver") ||
            !validText(profile.opt("model")) || !validText(profile.opt("os"))) return null
        val report = JSONObject().put("schema", 2).put("test", JSONObject().apply {
            for (key in listOf("role", "model", "os", "app", "app_build", "firmware")) {
                (profile.opt(key) as? String)?.takeIf { validText(it) }?.let { put(key, it.trim()) }
            }
            copyFlags(profile, "screen_on", "service_running", "app_active", "bluetooth_on", "nearby_permission",
                "power_save", "battery_optimized", "background_restricted")
        })
        for (key in listOf("attempts", "peer_attempts")) {
            val source = body.optJSONArray(key)
            report.put(key, JSONArray().apply {
                for (i in 0 until minOf(source?.length() ?: 0, 2)) {
                    source?.optJSONObject(i)?.let { connectionAttempt(it, key == "peer_attempts") }?.let(::put)
                }
            })
        }
        val probes = body.optJSONArray("audio_probes")
        report.put("audio_probes", JSONArray().apply {
            for (i in 0 until minOf(probes?.length() ?: 0, 6)) {
                val probe = probes?.optJSONObject(i) ?: continue
                val id = probe.optString("diagnostic_id")
                if (!validId(id)) continue
                put(JSONObject().put("diagnostic_id", id).apply {
                    copyFlags(probe, "offered", "active", "downlink_played")
                })
            }
        })
        return report.takeIf { it.toString().toByteArray(Charsets.UTF_8).size <= 7_000 }
    }

    private val stages = LinkStage.entries.map { it.name.lowercase() }.toSet()
    private val issues = LinkIssue.entries.map { it.name.lowercase() }.toSet()
    private val steps = stages + setOf("ping_sent", "ping_received", "pong_queued", "pong_received", "pong_decoded", "pong_rejected")

    private fun connectionAttempt(source: JSONObject, responder: Boolean): JSONObject? {
        val id = source.optString("attempt_id").takeIf(::validId) ?: return null
        val stage = source.optString("stage").takeIf { it in stages } ?: return null
        val elapsed = count(source, "elapsed_ms", 120_000) ?: return null
        val error = source.optString("error").takeIf { it in issues }
        if (error == null && stage != "round_trip") return null
        val milestones = source.optJSONArray("milestones")
        val timeline = source.optJSONArray("timeline")
        return JSONObject().put("attempt_id", id).put("observation", if (responder) "responder" else "initiator")
            .put("stage", stage).put("elapsed_ms", elapsed).put("error", error).put("status", count(source, "status", 65_535))
            .put("milestones", JSONArray((0 until minOf(milestones?.length() ?: 0, 6))
                .mapNotNull { milestones?.optString(it)?.takeIf(stages::contains) }))
            .put("timeline", JSONArray().apply {
                var previous = 0
                for (i in 0 until minOf(timeline?.length() ?: 0, 24)) {
                    val entry = timeline?.optJSONObject(i) ?: continue
                    val at = count(entry, "elapsed_ms", elapsed)?.takeIf { it >= previous } ?: continue
                    val step = entry.optString("step").takeIf { it in steps } ?: continue
                    previous = at
                    put(JSONObject().put("step", step).put("elapsed_ms", at)
                        .put("error", entry.optString("error").takeIf(issues::contains))
                        .put("status", count(entry, "status", 65_535)))
                }
            }).apply {
                if (responder) source.optJSONObject("pong_delivery")?.let { delivery ->
                    put("pong_delivery", JSONObject().apply {
                        copyFlags(delivery, "submitted", "callback", "complete", "timed_out", "abandoned")
                        put("submit_status", count(delivery, "submit_status", 65_535))
                        put("callback_status", count(delivery, "callback_status", 65_535))
                    })
                }
            }
    }

    private fun JSONObject.copyFlags(source: JSONObject, vararg keys: String) {
        keys.forEach { key -> (source.opt(key) as? Boolean)?.let { put(key, it) } }
    }

    private fun count(source: JSONObject, key: String, max: Int): Int? =
        (source.opt(key) as? Number)?.let { value -> value.toInt().takeIf { it in 0..max && it.toDouble() == value.toDouble() } }

    private fun validText(value: Any?): Boolean = value is String && value.isNotBlank() && value.length <= 128 &&
        value.none { Character.getType(it) in listOf(Character.CONTROL.toInt(), Character.FORMAT.toInt(),
            Character.SURROGATE.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt()) }
}
