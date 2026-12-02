package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

@SuppressLint("MissingPermission")
internal class SenderPhoneTools(private val context: Context) {
    companion object {
        const val PHONE = "phone_tools"
        const val RADIOS = "radio_tools"
        fun allowed(context: Context, key: String) =
            context.getSharedPreferences("sender_network", Context.MODE_PRIVATE).getBoolean(key, false)
        fun allow(context: Context, key: String, enabled: Boolean) {
            context.getSharedPreferences("sender_network", Context.MODE_PRIVATE).edit().putBoolean(key, enabled).apply()
        }
        fun result(outcome: String) = JSONObject().put("outcome", outcome)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val policy get() = context.getSystemService(NotificationManager::class.java)
    private val trustedPackages by lazy {
        setOf("com.android.phone", "com.samsung.android.telephonyui").filterTo(mutableSetOf()) { pkg ->
            runCatching { context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                .getOrDefault(false)
        }
    }
    private var finder: MediaPlayer? = null
    @Volatile private var finderActive = false
    private val stopFinder = Runnable { stopFinding() }
    private data class Session(val token: String, val sim: Int, val menu: UssdMenu, val deadline: Long) {
        fun packet(outcome: String) = result(outcome).put("text", menu.message).put("session", token)
    }
    private var session: Session? = null

    private fun telephony() = context.getSystemService(TelephonyManager::class.java)
    private fun canUssd() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
        context.hasPermission(permission.CALL_PHONE) && context.hasPermission(permission.READ_PHONE_STATE)
    private fun readyForMenu() = LocalAdb.hasVerifiedSetup(context) && trustedPackages.isNotEmpty() &&
        context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    private fun ringer() = when (audio?.ringerMode) {
        AudioManager.RINGER_MODE_NORMAL -> "normal"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        AudioManager.RINGER_MODE_SILENT -> "silent"
        else -> null
    }

    private fun ringerChoices(): List<String> = buildList {
        if (ringer() == null) return@buildList
        val dnd = policy?.isNotificationPolicyAccessGranted == true
        if (ringer() != "silent" || dnd) {
            add("normal")
            val vibrates = if (Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator?.hasVibrator() == true
            } else hasLegacyVibrator()
            if (vibrates) add("vibrate")
        }
        if (dnd) add("silent")
    }

    @Suppress("DEPRECATION")
    private fun hasLegacyVibrator() = context.getSystemService(android.os.Vibrator::class.java)?.hasVibrator() == true

    fun snapshot(radio: JSONObject?): JSONObject {
        val phoneAllowed = allowed(context, PHONE)
        val radioAllowed = allowed(context, RADIOS)
        val output = JSONObject().put("phone_allowed", phoneAllowed).put("radio_allowed", radioAllowed)
            .put("radio_ready", radioAllowed && radio != null)
        if (!phoneAllowed && !radioAllowed) return output
        val lines = SenderSim(context).routes.lines
        val defaultData = SimRoutes.subscriptionID(runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }.getOrNull())
        val ussd = phoneAllowed && canUssd()
        val canMenu = ussd && LocalAdb.hasVerifiedSetup(context) && trustedPackages.isNotEmpty()
        if (radioAllowed) {
            output.put("data_sim", defaultData?.takeIf { id -> lines.any { it.id == id } })
            output.put("can_data_sim", lines.size > 1 && defaultData != null && radio?.optBoolean("can_data_sim") == true)
            output.put("airplane", radio?.opt("airplane") as? Boolean)
            output.put("bt_tether", radio?.opt("bt_tether") as? Boolean)
        }
        if (phoneAllowed) {
            output.put("ringer", ringer()).put("ringer_modes", JSONArray(ringerChoices()))
                .put("find", RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM) != null)
                .put("finding", finderActive).put("ussd_permission", ussd)
        }
        output.put("lines", JSONArray(lines.map { line ->
            val row = JSONObject().put("id", line.id).put("label", line.label)
                .put("ussd", ussd).put("menu", canMenu && line.calls)
            if (radioAllowed) {
                val scoped = runCatching { telephony()?.createForSubscriptionId(line.id) }.getOrNull()
                val signal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { scoped?.signalStrength?.level }.getOrNull()
                } else null
                row.put("signal", SenderNetwork.cellularSignalLevel(signal))
                    .put("network", runCatching { scoped?.dataNetworkType }.getOrNull()?.takeIf { it > 0 })
                radio?.optJSONObject("networks")?.optJSONObject(line.id.toString())?.let {
                    row.put("maximum", it.optInt("maximum")).put("choices", it.optJSONArray("choices"))
                }
            }
            row
        }))
        return output
    }

    @Synchronized
    fun find(enabled: Boolean, changed: () -> Unit): JSONObject {
        if (!enabled) {
            stopFinding()
            return result("ok")
        }
        val sound = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
            ?: return result("unsupported")
        if (audio?.getStreamVolume(AudioManager.STREAM_ALARM) == 0) return result("alarm_muted")
        handler.removeCallbacks(stopFinder)
        stopFinding()
        val player = MediaPlayer()
        val started = runCatching {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            player.setDataSource(context, sound)
            player.isLooping = true
            player.prepare()
            player.start()
        }.isSuccess
        if (!started) {
            player.release()
            return result("unknown")
        }
        finder = player
        finderActive = true
        handler.postDelayed(stopFinder, 20_000)
        handler.postDelayed(changed, 20_100)
        val filter = policy?.currentInterruptionFilter
        return result(if (filter == NotificationManager.INTERRUPTION_FILTER_ALL ||
            filter == NotificationManager.INTERRUPTION_FILTER_ALARMS) "ok" else "alarm_dnd")
    }

    @Synchronized
    fun stopFinding() {
        handler.removeCallbacks(stopFinder)
        finder?.release()
        finder = null
        finderActive = false
    }

    fun setRinger(mode: String): JSONObject {
        if (mode !in ringerChoices()) return result("unsupported")
        val target = when (mode) {
            "normal" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            else -> AudioManager.RINGER_MODE_SILENT
        }
        return result(runCatching {
            audio?.ringerMode = target
            if (ringer() == mode) "ok" else "unknown"
        }.getOrDefault("unknown"))
    }

    fun ussd(packet: JSONObject, authorized: () -> Boolean): JSONObject = runCatching {
        val action = packet.optString("action")
        val existing = session
        if (action == "ussd_cancel" || action == "ussd_reply") {
            if (existing == null || existing.token != packet.opt("session") ||
                existing.deadline <= SystemClock.elapsedRealtime()) return result("expired")
            if (action == "ussd_cancel") return result(if (closeMenu(existing)) "ok" else "unknown")
            val reply = (packet.opt("text") as? String)?.takeIf(UssdMenu::validReply)
                ?: return existing.packet("invalid")
            val menu = readMenu() ?: return result("different_screen")
            val field = menu.field ?: return result("expired")
            if (!samePrompt(menu, existing.menu) || !menu.input.isNullOrEmpty() || !authorized()) return result("different_screen")
            shell("input tap ${field.x} ${field.y} && input text '$reply'")
            val typed = readMenu()?.takeIf { it.field != null && it.message == menu.message && it.input == reply }
                ?: return result("different_screen")
            session = existing.copy(menu = typed)
            if (!authorized()) return result("unknown")
            tap(typed.send)
            return awaitMenu(packet.getString("id"), existing.sim, typed, authorized)
        }
        if (existing != null && existing.deadline > SystemClock.elapsedRealtime()) return result("busy")
        val id = SimRoutes.subscriptionID(packet.opt("sim")) ?: return result("invalid")
        val code = (packet.opt("text") as? String)?.takeIf(UssdMenu::validCode) ?: return result("invalid")
        if (!canUssd()) return result("unsupported")
        val sims = SenderSim(context)
        if (sims.routes.lines.none { it.id == id }) return result("unsupported")
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (telecom?.isInCall == true) return result("busy")
        val interactive = packet.opt("interactive") == true
        if (!interactive) return sendCode(id, code, authorized)
        if (!readyForMenu()) return result("menu_setup")
        val account = sims.callAccount(id) ?: return result("unsupported")
        if (readMenu() != null) return result("busy")
        if (!authorized()) return result("unknown")
        checkNotNull(telecom).placeCall(Uri.fromParts("tel", code, null), Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account)
        })
        awaitMenu(packet.getString("id"), id, null, authorized)
    }.getOrElse { result("unknown") }

    private fun sendCode(sim: Int, code: String, authorized: () -> Boolean): JSONObject {
        val tm = telephony()?.createForSubscriptionId(sim) ?: return result("unsupported")
        val latch = CountDownLatch(1)
        var outcome = result("unknown")
        if (!authorized()) return outcome
        tm.sendUssdRequest(code, object : TelephonyManager.UssdResponseCallback() {
            override fun onReceiveUssdResponse(tm: TelephonyManager, request: String, response: CharSequence) {
                outcome = result("ok").put("text", response.toString().take(2_000))
                latch.countDown()
            }
            override fun onReceiveUssdResponseFailed(tm: TelephonyManager, request: String, failureCode: Int) {
                outcome = result(if (failureCode == TelephonyManager.USSD_ERROR_SERVICE_UNAVAIL) "carrier_unavailable"
                    else "carrier_failed")
                latch.countDown()
            }
        }, handler)
        return if (latch.await(28, TimeUnit.SECONDS)) outcome else result("unknown")
    }

    private fun shell(command: String) = LocalAdb.shell(context, command)

    private fun readMenu(): UssdMenu? {
        val file = "/data/local/tmp/ezcall-ussd-${UUID.randomUUID()}.xml"
        val response = shell("trap 'rm -f $file' EXIT; timeout 5s uiautomator dump --compressed $file >/dev/null 2>&1 && gzip -c $file | base64")
        val bytes = Base64.getMimeDecoder().decode(response.trim())
        val xml = GZIPInputStream(ByteArrayInputStream(bytes)).reader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(4_096)
            buildString {
                while (length <= 256_000) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    append(buffer, 0, count)
                }
            }
        }
        return UssdMenu.read(xml, trustedPackages)
    }

    private fun tap(point: UssdMenu.Point) { shell("input tap ${point.x} ${point.y}") }

    private fun samePrompt(menu: UssdMenu, previous: UssdMenu) =
        menu.message == previous.message && (menu.field == null) == (previous.field == null) && menu.input == previous.input

    private fun awaitMenu(token: String, sim: Int, previous: UssdMenu?, authorized: () -> Boolean): JSONObject {
        val deadline = SystemClock.elapsedRealtime() + 24_000
        while (authorized() && SystemClock.elapsedRealtime() < deadline) {
            val menu = runCatching(::readMenu).getOrNull()
            if (!authorized()) break
            if (menu != null && (previous == null || !samePrompt(menu, previous))) {
                if (menu.field == null) {
                    session = null
                    runCatching { tap(menu.send) }
                    return result("ok").put("text", menu.message)
                }
                val next = Session(token, sim, menu, SystemClock.elapsedRealtime() + 60_000)
                session = next
                return next.packet("ok")
            }
            Thread.sleep(250)
        }
        session = null
        return result("unknown")
    }

    private fun closeMenu(existing: Session): Boolean {
        session = null
        val menu = runCatching(::readMenu).getOrNull()
        if (menu == null || !samePrompt(menu, existing.menu)) return false
        val cancel = menu.cancel ?: return false
        tap(cancel)
        return runCatching { readMenu() == null }.getOrDefault(false)
    }

    fun endSession(token: String? = null) {
        session?.takeIf { token == null || it.token == token }?.let { runCatching { closeMenu(it) } }
    }
}
