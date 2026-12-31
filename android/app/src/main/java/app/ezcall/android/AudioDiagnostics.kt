package app.ezcall.android

/** The helper and the report exchange only these technical fields, never audio or raw log text. */
internal object AudioDiagnostics {
    const val COMPONENT_PREFIX = "Audio report component: "
    const val MAX_DETAIL = 6144
    val localLevels = setOf("downlink_voiced_ms", "rx_raw_peak_rms", "rx_sent_peak_rms",
        "tx_input_peak_rms", "tx_output_peak_rms", "echo_suppressed_ms", "first_rx_voice_ms", "first_tx_voice_ms")
    private val localFlags = setOf("root_process", "port_permission", "rx_matched", "tx_matched", "capture_silenced")
    private val localFields = localLevels + localFlags + setOf("rx_ports", "tx_ports", "input_type", "end_mode",
        "recorder_source", "a32_probe", "a22_probe", "a32_tx", "output_survey")
    fun forUpload(attempt: Map<String, Any>) = attempt - localFields
    const val RECENT_ATTEMPTS = 8

    enum class Stage {
        INTERCEPT_UNAVAILABLE, REDIRECT_UNAVAILABLE, CALL_MODE, DOWNLINK_OPEN, UPLINK_OPEN,
        WAITING_RECEIVER, ACTIVATE, ISOLATION, ROUTE_LOST, CAPTURE, CAPTURE_STALLED,
        INJECT, INJECT_STALLED, ENDED
    }

    val extendedFields = setOf("rx_channels", "sim_path", "playback", "rx_hz", "tx_hz", "handset_method", "direct",
        "telephony_rx", "telephony_tx", "interceptable", "mic_trial", "uplink_check",
        "tap_hz", "tap_state", "tap_score", "reply_score", "stall")
    private val stalls = setOf("playback_head", "capture_worker", "write_worker", "stale_capture", "write_zero", "slow_output")
    private val tapStates = setOf("pending", "reading", "unavailable", "no_data", "silent", "weak", "unmatched",
        "matched", "capture_silenced", "tap_silenced", "read_error")
    val directValues = DirectCallPaths.entries.map { it.name.lowercase() }.toSet()
    private val stages = Stage.entries.map { it.name.lowercase() }.toSet()
    private val routes = setOf("normal", "redirect")
    private val openErrors = setOf("permission_denied", "unsupported", "invalid_format", "invalid_state",
        "api_missing", "not_initialized", "not_recording", "unknown")
    private val attemptNumbers = setOf("attempt", "trial", "duration_ms", "received_ms", "voiced_ms",
        "missing_ms", "downlink_ms", "expired_frames", "overflow_frames",
        "underruns", "first_pcm_ms", "output_type")
    val componentPermissions = setOf("capture_audio_output", "call_audio_interception",
        "modify_audio_routing", "modify_phone_state", "read_privileged_phone_state")

    fun encode(vararg fields: Pair<String, Any?>): String =
        fields.mapNotNull { (key, value) -> value?.let { "$key=$it" } }.joinToString(" ")

    fun attempt(detail: String): Map<String, Any>? = read(detail) { key, value ->
        when (key) {
            "stage" -> value.takeIf(stages::contains)
            "a32_tx" -> A32TxTrace.decode(value)
            "output_survey" -> OutputSurvey.decode(value)
            "stall" -> value.takeIf(stalls::contains)
            "direct" -> value.takeIf(directValues::contains)
            "uplink_check" -> value.takeIf { it == "reached" || it == "unknown" }
            "a32_probe", "a22_probe" -> value.takeIf {
                it in setOf("raw_tx", "late_tx", "policy", "ambiguous", "unreported", "wrong_output") ||
                    it in setOf("redirect_request", "redirect_rx", "redirect_tx", "redirect_refused")
            }
            "recorder_source" -> value.takeIf { it == "mixed" || it == "downlink" || it == "unavailable" }
            "sim_path" -> value.takeIf { name -> SimPath.entries.any { it.name.lowercase() == name } }
            "handset_method" -> value.takeIf { name -> HandsetMethod.entries.any { it.name.lowercase() == name } }
            "playback" -> value.takeIf { it == "muted" || it == "minimum" || it == "audible" }
            "rx_channels" -> value.toIntOrNull()?.takeIf { it == 1 || it == 2 }
            "tap_state" -> value.takeIf(tapStates::contains)
            "tap_score", "reply_score" -> value.toIntOrNull()?.takeIf { it in 0..9 }
            "rx_hz", "tx_hz", "tap_hz" -> value.toIntOrNull()?.takeIf { it in TelephonyPcm.rates }
            "route", "active_route" -> value.takeIf(routes::contains)
            "open_error" -> value.takeIf(openErrors::contains)
            "microphone_muted", "mute_requested", "telephony_tx", "telephony_rx", "interceptable",
            "mic_trial", in localFlags -> value.toBooleanStrictOrNull()
            "rx_ports", "tx_ports", "input_type" -> value.toIntOrNull()?.takeIf { it in 0..255 }
            "end_mode" -> value.toIntOrNull()?.takeIf { it in -2..32 }
            "written_receiver_bytes" -> value.toLongOrNull()?.takeIf { it in 0..9_007_199_254_740_991L }
            "read_error", "write_error" -> value.toIntOrNull()?.takeIf { it in -65_535..-1 }
            in localLevels -> value.toIntOrNull()?.takeIf { it >= 0 && (!key.endsWith("_rms") || it <= 32768) }
            in attemptNumbers -> value.toIntOrNull()?.takeIf { it >= 0 }
            else -> null
        }
    }?.takeIf {
        (it["attempt"] as? Int ?: 0) > 0 && "stage" in it && "route" in it &&
            it["received_ms"] is Int && it["voiced_ms"] is Int &&
            (it.getValue("voiced_ms") as Int) <= (it.getValue("received_ms") as Int)
    }

    fun component(diagnostics: String?): Map<String, Any>? {
        val line = diagnostics?.lineSequence()?.firstOrNull { it.startsWith(COMPONENT_PREFIX) } ?: return null
        return read(line.removePrefix(COMPONENT_PREFIX)) { key, value ->
            when (key) {
                "identity" -> value.takeIf { it == "shell" || it == "root" || it == "other" }
                "bridge" -> value.toIntOrNull()?.takeIf { it in 1..255 }
                "telephony_tx", "telephony_rx", in componentPermissions -> value.toBooleanStrictOrNull()
                else -> null
            }
        }?.takeIf { "identity" in it && "bridge" in it }
    }

    private fun read(detail: String, field: (String, String) -> Any?): Map<String, Any>? {
        if (detail.isEmpty() || detail.length > MAX_DETAIL) return null
        val result = mutableMapOf<String, Any>()
        for (pair in detail.split(' ')) {
            val key = pair.substringBefore('=')
            val value = field(key, pair.substringAfter('=', "")) ?: return null
            if (result.put(key, value) != null) return null
        }
        return result
    }
}
