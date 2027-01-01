package app.ezcall.android

import android.content.Context
import android.os.Build

// Only a completely unwritten frame can be replaced without corrupting PCM or a tone.
internal class SilentWriteProbe {
    private var used = false

    fun reserveStartup(firmware: SenderFirmware, sim: SimPath, redirect: Boolean, awaitingFirstPcm: Boolean,
                       offset: Int, tone: Boolean): Boolean {
        if (firmware != SenderFirmware.XIAOMI_MI_10T_PRO_AUDIO || sim != SimPath.SYSTEM ||
            redirect || !awaitingFirstPcm) return false
        return reserve(offset, calibration = false, tone = tone)
    }

    fun reserve(offset: Int, calibration: Boolean, tone: Boolean): Boolean {
        if (offset != 0 || calibration || tone || used) return false
        used = true
        return true
    }
}

/** A few HALs expose a permanently zero counter. Require observed movement before trusting it.
 * The injection worker feeds silence even while the receiver is muted or disconnected.
 */
internal class PlaybackProgress {
    private var last: Int? = null
    private var movedAt: Long? = null

    fun stalled(position: Int?, now: Long): Boolean {
        if (position == null) movedAt = null
        else if (last != null && position != last) movedAt = now
        last = position
        return movedAt?.let { now - it >= 2_000L } == true
    }
}

/** A71 can block for more than 120 ms between successful writes. Count discarded
 * 20 ms frames independently of the writer, scoped to one receiver activation. */
internal class UplinkOverflowWatch(private var since: Long, private var previous: Int) {
    private var strikes = 0

    fun stalled(now: Long, overflow: Int): Boolean {
        val elapsed = now - since
        if (elapsed < 1_000) return false
        val lostMs = (overflow - previous) * AudioBridge.FRAME_MS
        strikes = if (lostMs * 3 >= elapsed) strikes + 1 else 0
        previous = overflow
        since = now
        return strikes >= 2
    }
}

/** Measure only continuous, back-pressured writes. Two slow windows avoid reacting to
 * a scheduling pause, track startup, or individual Bluetooth gaps. */
internal class UplinkPace {
    private var start = -1L
    private var last = -1L
    private var frames = 0L
    private var blocked = 0L
    private var strikes = 0

    fun slow(now: Long, samples: Int, rate: Int, blockedMs: Long): Boolean {
        if (start < 0 || now - last !in 0..120) {
            start = now
            frames = 0
            blocked = 0
            strikes = 0
        } else {
            frames += samples
            blocked += blockedMs
        }
        last = now
        val elapsed = now - start
        if (elapsed < 2500) return false
        strikes = if (blocked * 2 >= elapsed && frames * 1000 < rate * elapsed * 0.94) strikes + 1 else 0
        start = now
        frames = 0
        blocked = 0
        return strikes >= 2
    }
}

/** One instance per active route. A lossy transport is not evidence of a bad SIM mode. */
internal class RouteStability(private val requiredMs: Long) {
    private var since: Long? = null
    private var lastPacket: Long? = null
    private var lastLosses = 0
    var authenticatedUplink = false
        private set

    fun receivedUplink() {
        authenticatedUplink = true
    }

    fun observe(now: Long, queued: Boolean, losses: Int): Boolean {
        val gap = lastPacket?.let { now - it >= AudioBridge.LIVE_QUEUE_MS } == true
        if (!queued || gap || losses != lastLosses) {
            since = null
            authenticatedUplink = false
        }
        lastLosses = losses
        lastPacket = now
        if (!queued) return false
        val start = since ?: now.also { since = it }
        return now - start >= requiredMs
    }
}

/** Real-call checks, with positive evidence kept per audio mode and Android build. */
internal object UplinkHealth {
    enum class Result { REACHED, UNKNOWN }

    data class Record(val result: Result, val redirect: Boolean, val at: Long)
    data class Overrides(val mode: CallAudioMode? = null, val media: CallMediaPreference? = null)

    private const val PREFS = "call_audio"

    // Two independently verified recoveries on this firmware. Let the faster link try again after a week.
    internal data class GattHistory(val at: Long, val preferred: Boolean) {
        fun valid(now: Long) = at > 0 && now >= at && now - at < 7L * 24 * 60 * 60 * 1000
        fun next(now: Long) = GattHistory(now, valid(now))
    }

    private fun history(context: Context, receiver: String): GattHistory {
        val store = prefs(context)
        if (store.getString("gatt_build_$receiver", null) != Build.FINGERPRINT) return GattHistory(0, false)
        return GattHistory(store.getLong("gatt_at_$receiver", 0), store.getBoolean("gatt_prefer_$receiver", false))
    }

    fun preferGatt(context: Context, receiver: String) = history(context, receiver).let {
        it.preferred && it.valid(System.currentTimeMillis())
    }

    fun verifiedGattRecovery(context: Context, receiver: String): Boolean {
        val record = history(context, receiver).next(System.currentTimeMillis())
        prefs(context).edit().putString("gatt_build_$receiver", Build.FINGERPRINT)
            .putLong("gatt_at_$receiver", record.at).putBoolean("gatt_prefer_$receiver", record.preferred).apply()
        return record.preferred
    }
    private const val LAST_ROUTE = "last_automatic_route"
    private const val FAILED_ROUTE = "failed_automatic_route"

    fun result(wire: Int) = if (wire == AudioBridge.CHECK_REACHED) Result.REACHED else Result.UNKNOWN

    fun canLearnRoute(downlinkSubmitted: Boolean, uplinkAuthenticated: Boolean, uplinkConfirmed: Boolean) =
        downlinkSubmitted && uplinkAuthenticated && uplinkConfirmed

    fun confirmed(context: Context, redirect: Boolean): Boolean =
        prefs(context).getString(confirmedBuildKey(redirect), null) == Build.FINGERPRINT ||
            load(context)?.let { it.result == Result.REACHED && it.redirect == redirect } == true

    fun lastAutomaticRouteIsNormal(context: Context) = readRoute(context, LAST_ROUTE)

    // A passing test on the root-only pair of ports cannot authorize the recorder path.
    private fun calibrationBuild(context: Context): String =
        if (A22CallAudio.selected(context)) "${Build.FINGERPRINT}:a22-${CallAudio.Setup.method(context)?.name?.lowercase()}"
        else if (A32CallAudio.selected(context)) "${Build.FINGERPRINT}:a32-root"
        else if (legacyRecorderSdk() && !(android12Audio() && CallAudio.Setup.method(context) == CallAudio.Setup.Method.ROOT))
            "${Build.FINGERPRINT}:recorder" else Build.FINGERPRINT

    fun calibration(context: Context, receiver: String): CallAudioCalibration.Route? {
        val key = "${calibrationBuild(context)}|"
        val stored = prefs(context).getString("audio_calibration_$receiver", null) ?: return null
        if (!stored.startsWith(key)) return null
        return CallAudioCalibration.decode(stored.removePrefix(key))
    }

    fun backup(context: Context, receiver: String, primary: CallAudioCalibration.Route): CallAudioCalibration.Route? {
        val stored = prefs(context).getString("audio_backup_$receiver", null) ?: return null
        return decodeBackup(stored, calibrationBuild(context), primary)
    }

    fun decodeBackup(stored: String, build: String, primary: CallAudioCalibration.Route): CallAudioCalibration.Route? {
        val prefix = "$build|${primary.encode()}#"
        if (!stored.startsWith(prefix)) return null
        return CallAudioCalibration.decode(stored.removePrefix(prefix))?.takeIf {
            it.method == HandsetMethod.MUTE && it != primary && it.media == primary.media
        }
    }

    fun saveCalibration(context: Context, receiver: String, route: CallAudioCalibration.Route,
                        backup: CallAudioCalibration.Route? = null) {
        val saved = "${calibrationBuild(context)}|${route.encode()}"
        val edit = prefs(context).edit().putString("audio_calibration_$receiver", saved)
            .remove("gatt_build_$receiver").remove("gatt_at_$receiver").remove("gatt_prefer_$receiver")
        if (backup == null) edit.remove("audio_backup_$receiver")
        else edit.putString("audio_backup_$receiver", "$saved#${backup.encode()}")
        edit.apply()
    }

    fun overrides(context: Context, receiver: String): Overrides {
        val prefix = "${Build.FINGERPRINT}|"
        val saved = prefs(context).getString("audio_overrides_$receiver", null)
            ?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return Overrides()
        return Overrides(
            CallAudioMode.entries.firstOrNull { it.name == saved.substringBefore('|') },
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
        overrides(context, receiver).media ?: CallAudio.Setup.mediaPreference(context,
            calibrated = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL) == SenderFirmware.REDMI_OCEAN_AUDIO &&
                calibration(context, receiver) != null)

    fun preferredAutomaticRouteIsNormal(context: Context) =
        preferredAutomaticRoute(lastAutomaticRouteIsNormal(context), readRoute(context, FAILED_ROUTE))

    fun preferredAutomaticRouteIsNormal(context: Context, receiver: String?) = receiver?.let {
        preferredAutomaticRoute(readRoute(context, "${LAST_ROUTE}_$it"), readRoute(context, "${FAILED_ROUTE}_$it"))
    }

    fun preferredAutomaticRoute(remembered: Boolean?, failed: Boolean?): Boolean? =
        if (failed != null) !failed else remembered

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


    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
