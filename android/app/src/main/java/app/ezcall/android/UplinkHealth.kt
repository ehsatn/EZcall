package app.ezcall.android

import android.content.Context
import android.os.Build

/** Real-call checks, with positive evidence kept per audio mode and Android build. */
internal object UplinkHealth {
    enum class Result { REACHED, UNKNOWN }

    data class Record(val result: Result, val redirect: Boolean, val at: Long)
    data class Overrides(val mode: RealCallAudioTest.Mode? = null, val media: CallMediaPreference? = null)

    private const val PREFS = "call_audio"
    private const val LAST_ROUTE = "last_automatic_route"
    private const val FAILED_ROUTE = "failed_automatic_route"

    fun result(wire: Int) = if (wire == AudioBridge.CHECK_REACHED) Result.REACHED else Result.UNKNOWN

    fun canLearnRoute(downlinkSubmitted: Boolean, uplinkAuthenticated: Boolean, uplinkConfirmed: Boolean, heardBoth: Boolean) =
        downlinkSubmitted && (heardBoth || uplinkAuthenticated && uplinkConfirmed)

    fun heard(context: Context, mode: RealCallAudioTest.Mode): RealCallAudioTest.Result? {
        val record = prefs(context).getString(heardKey(mode), null) ?: return null
        return RealCallAudioTest.Result.entries.find { record == "${Build.FINGERPRINT}|${it.name}" }
    }

    fun saveHeard(context: Context, mode: RealCallAudioTest.Mode, result: RealCallAudioTest.Result) {
        val normal = mode == RealCallAudioTest.Mode.NORMAL
        val preferences = prefs(context)
        val edit = preferences.edit().putString(heardKey(mode), "${Build.FINGERPRINT}|${result.name}")
        if (result == RealCallAudioTest.Result.BOTH && readRoute(context, FAILED_ROUTE) == normal) {
            edit.remove(FAILED_ROUTE)
        }
        edit.apply()
    }

    fun confirmed(context: Context, redirect: Boolean): Boolean =
        prefs(context).getString(confirmedBuildKey(redirect), null) == Build.FINGERPRINT ||
            load(context)?.let { it.result == Result.REACHED && it.redirect == redirect } == true

    fun lastAutomaticRouteIsNormal(context: Context) = readRoute(context, LAST_ROUTE)

    fun calibration(context: Context, receiver: String): CallAudioCalibration.Route? {
        val key = "${Build.FINGERPRINT}|"
        val stored = prefs(context).getString("audio_calibration_$receiver", null) ?: return null
        if (!stored.startsWith(key)) return null
        return CallAudioCalibration.decode(stored.removePrefix(key))
    }

    fun saveCalibration(context: Context, receiver: String, route: CallAudioCalibration.Route) {
        prefs(context).edit().putString("audio_calibration_$receiver", "${Build.FINGERPRINT}|${route.encode()}").apply()
    }

    fun overrides(context: Context, receiver: String): Overrides {
        val prefix = "${Build.FINGERPRINT}|"
        val saved = prefs(context).getString("audio_overrides_$receiver", null)
            ?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return Overrides()
        return Overrides(
            RealCallAudioTest.Mode.entries.firstOrNull { it.name == saved.substringBefore('|') },
            CallMediaPreference.entries.firstOrNull { it.name == saved.substringAfter('|', "") }
        )
    }

    fun saveOverrides(context: Context, receiver: String, overrides: Overrides) {
        val key = "audio_overrides_$receiver"
        val edit = prefs(context).edit()
        if (overrides.mode == null && overrides.media == null) edit.remove(key)
        else edit.putString(key, "${Build.FINGERPRINT}|${overrides.mode?.name.orEmpty()}|${overrides.media?.name.orEmpty()}")
        edit.apply()
    }

    fun mediaPreference(context: Context, receiver: String): CallMediaPreference =
        overrides(context, receiver).media ?: CallAudio.Setup.mediaPreference(context)

    fun preferredAutomaticRouteIsNormal(context: Context) = preferredAutomaticRoute(
        lastAutomaticRouteIsNormal(context), readRoute(context, FAILED_ROUTE),
        heard(context, RealCallAudioTest.Mode.NORMAL), heard(context, RealCallAudioTest.Mode.REDIRECT)
    )

    fun preferredAutomaticRouteIsNormal(context: Context, receiver: String?) = receiver?.let {
        preferredAutomaticRoute(readRoute(context, "${LAST_ROUTE}_$it"), readRoute(context, "${FAILED_ROUTE}_$it"), null, null)
    }

    fun preferredAutomaticRoute(remembered: Boolean?, failed: Boolean?, normal: RealCallAudioTest.Result?,
                                redirect: RealCallAudioTest.Result?): Boolean? {
        if (failed != null) return !failed
        val normalVerified = normal == RealCallAudioTest.Result.BOTH
        val redirectVerified = redirect == RealCallAudioTest.Result.BOTH
        return if (normalVerified != redirectVerified) normalVerified else remembered
    }

    private fun readRoute(context: Context, key: String): Boolean? =
        when (prefs(context).getString(key, null)) {
            "${Build.FINGERPRINT}|normal" -> true
            "${Build.FINGERPRINT}|redirect" -> false
            else -> null
        }

    fun rememberAutomaticRoute(context: Context, receiver: String, normal: Boolean) {
        val saved = routeRecord(normal)
        val preferences = prefs(context)
        val last = "${LAST_ROUTE}_$receiver"
        val failed = "${FAILED_ROUTE}_$receiver"
        val recovered = readRoute(context, failed) == normal
        if (recovered || preferences.getString(last, null) != saved) {
            val edit = preferences.edit().putString(last, saved)
            if (recovered) edit.remove(failed)
            edit.apply()
        }
    }

    fun recordFailedAutomaticRoute(context: Context, receiver: String, normal: Boolean, hasAlternate: Boolean) {
        val edit = prefs(context).edit()
        val last = "${LAST_ROUTE}_$receiver"
        val failed = "${FAILED_ROUTE}_$receiver"
        if (readRoute(context, last) == normal) edit.remove(last)
        if (hasAlternate) edit.putString(failed, routeRecord(normal)) else edit.remove(failed)
        edit.apply()
    }

    private fun routeRecord(normal: Boolean) = "${Build.FINGERPRINT}|${if (normal) "normal" else "redirect"}"

    /** Saves the latest check and keeps past confirmations even when this check is undecided. */
    fun save(context: Context, wire: Int, mode: Int): Result {
        val result = result(wire)
        val previous = load(context)
        val redirect = mode == AudioBridge.MODE_REDIRECT
        val edit = prefs(context).edit()
        // Retain a confirmation made before each mode had its own record.
        if (previous?.result == Result.REACHED) edit.putString(confirmedBuildKey(previous.redirect), Build.FINGERPRINT)
        if (result == Result.REACHED) {
            edit.putString(confirmedBuildKey(redirect), Build.FINGERPRINT)
        }
        edit.putString("uplink_result", result.name)
            .putBoolean("uplink_redirect", redirect)
            .putLong("uplink_at", System.currentTimeMillis())
            .putString("uplink_build", Build.FINGERPRINT).apply()
        return result
    }

    fun load(context: Context): Record? {
        val prefs = prefs(context)
        // A system update can change the audio HAL, so an old result says nothing about the current build.
        // A "not reached" result saved by 0.1.25 no longer matches any result and is ignored.
        if (prefs.getString("uplink_build", null) != Build.FINGERPRINT) return null
        val result = Result.entries.firstOrNull { it.name == prefs.getString("uplink_result", null) } ?: return null
        return Record(result, prefs.getBoolean("uplink_redirect", false), prefs.getLong("uplink_at", 0))
    }

    private fun confirmedBuildKey(redirect: Boolean) = if (redirect) "uplink_redirect_build" else "uplink_normal_build"

    private fun heardKey(mode: RealCallAudioTest.Mode) = "heard_${mode.name}"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
