package app.ezcall.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SuppressLint("MissingPermission", "DiscouragedPrivateApi", "PrivateApi")
internal object SenderRadioTools {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val lock = Any()
    private class AirplaneLease(val id: String)
    private var airplaneLease: AirplaneLease? = null

    fun restorePendingAirplane(): Unit = synchronized(lock) {
        if (airplaneLease != null) {
            airplaneLease = null
            setAirplane(false)
        }
    }

    fun request(context: Context, packet: JSONObject, authorized: () -> Boolean): JSONObject? = runCatching {
        val link = CallAudio.Setup.open(context) ?: return null
        link.socket.use {
            if (!link.radioTools || !authorized()) return null
            it.soTimeout = if (packet.optString("action") in setOf("airplane", "wifi_join")) 25_000 else 12_000
            AudioBridge.write(link.output, AudioBridge.RADIO, packet.toString().toByteArray())
            val (type, response) = AudioBridge.read(link.input)
            check(type == AudioBridge.RADIO)
            JSONObject(Wire.decode(response))
        }
    }.getOrNull()

    private fun shell(vararg args: String): String? = runCatching {
        val command = ProcessBuilder(*args).redirectErrorStream(true).start()
        val output = CompletableFuture.supplyAsync { command.inputStream.bufferedReader().use { it.readText() } }
        try {
            if (!command.waitFor(2, TimeUnit.SECONDS) || command.exitValue() != 0) null
            else output.get(1, TimeUnit.SECONDS)
        } finally {
            if (command.isAlive) command.destroyForcibly()
        }
    }.getOrNull()

    private fun setAirplane(enabled: Boolean) =
        shell("cmd", "connectivity", "airplane-mode", if (enabled) "enable" else "disable") != null

    private fun airplaneCommandState(): Boolean? =
        when (shell("cmd", "connectivity", "airplane-mode")?.trim()) {
            "disabled" -> false
            "enabled" -> true
            else -> null
        }

    private fun bluetoothOn(context: Context): Boolean = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    }.getOrDefault(false)

    private fun changeAirplane(context: Context, enabled: Boolean, id: String): String = synchronized(lock) {
        val before = airplaneCommandState() ?: return "unsupported"
        if (before == enabled) return if (airplaneLease == null) "ok" else "busy"
        if (!enabled) {
            if (!setAirplane(false) || !verify { airplaneCommandState() == false }) return "unknown"
            airplaneLease = null
            return "ok"
        }
        if (airplaneLease != null) return "busy"

        if (!bluetoothOn(context)) return "unsupported"
        val user = shell("am", "get-current-user")?.trim()?.toIntOrNull()?.toString() ?: return "unsupported"
        keepBluetoothDuringAirplane(
            read = { key -> shell("settings", "--user", user, "get", "secure", key)?.trim() },
            write = { key, value ->
                if (value == "null") shell("settings", "--user", user, "delete", "secure", key) != null
                else shell("settings", "--user", user, "put", "secure", key, value) != null
            }
        ) {
            val lease = AirplaneLease(id)
            airplaneLease = lease
            timer.schedule({
                synchronized(lock) {
                    if (airplaneLease === lease) restorePendingAirplane()
                }
            }, 45, TimeUnit.SECONDS)
            if (setAirplane(true) && verify { airplaneCommandState() == true }) {
                // Android can report the setting before it has finished applying the radio changes.
                Thread.sleep(3_000)
                if (airplaneCommandState() == true) {
                    if (!bluetoothOn(context) && shell("cmd", "bluetooth_manager", "enable") != null) {
                        verify { bluetoothOn(context) }
                    }
                    if (bluetoothOn(context) && airplaneCommandState() == true) {
                        return@keepBluetoothDuringAirplane "verify_link"
                    }
                }
            }
            restorePendingAirplane()
            "unknown"
        }
    }

    internal fun keepBluetoothDuringAirplane(read: (String) -> String?, write: (String, String) -> Boolean,
                                             change: () -> String): String {
        // Android checks these per-user preferences when it handles the airplane mode change.
        val previous = listOf("bluetooth_apm_state", "apm_user_toggled_bluetooth")
            .associateWith { key -> read(key) ?: return "unsupported" }
            .filterValues { it != "1" }
        try {
            if (!previous.keys.all { key -> write(key, "1") && read(key) == "1" }) return "unsupported"
            return change()
        } finally {
            previous.forEach { (key, value) -> if (read(key) == "1") write(key, value) }
        }
    }

    private fun verify(check: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + 4_000
        do {
            if (check()) return true
            Thread.sleep(200)
        } while (SystemClock.elapsedRealtime() < until)
        return false
    }

    private fun dataSubscriptionService(): Any? = runCatching {
        val service = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        val binder = service.invoke(null, "isub") as? IBinder ?: return null
        Class.forName("com.android.internal.telephony.ISub\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.getOrNull()

    private fun dataSim(service: Any?) = runCatching {
        SimRoutes.subscriptionID(service?.javaClass?.getMethod("getDefaultDataSubId")?.invoke(service))
    }.getOrNull()

    private fun allowedTypes(telephony: TelephonyManager): Long? = runCatching {
        TelephonyManager::class.java.getMethod("getAllowedNetworkTypesForReason", Int::class.javaPrimitiveType)
            .invoke(telephony, USER_REASON) as? Long
    }.getOrNull()?.takeIf { it > 0 }

    private fun supportedTypes(telephony: TelephonyManager): Long? = runCatching {
        TelephonyManager::class.java.getMethod("getSupportedRadioAccessFamily")
            .invoke(telephony) as? Long
    }.getOrNull()?.takeIf { it > 0 }

    private fun setTypes(telephony: TelephonyManager, types: Long) {
        TelephonyManager::class.java.getMethod("setAllowedNetworkTypesForReason",
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType).invoke(telephony, USER_REASON, types)
    }

    private fun bit(networkType: Int) = 1L shl (networkType - 1)

    // TelephonyManager's USER reason and bit positions are stable, including legacy CDMA modes.
    private const val USER_REASON = 0
    private val generations = mapOf(
        2 to listOf(1, 2, 4, 7, 11, 16),
        3 to listOf(3, 5, 6, 8, 9, 10, 12, 14, 15, 17),
        4 to listOf(13, 19),
        5 to listOf(20)
    ).mapValues { (_, types) -> types.fold(0L) { mask, type -> mask or bit(type) } }

    internal fun generation(mask: Long) = generations.entries.lastOrNull { (mask and it.value) != 0L }?.key
    internal fun choices(supported: Long) = generations.filterValues { (it and supported) != 0L }.keys.toList()
    internal fun maskThrough(max: Int, supported: Long): Long? = max.takeIf { it in choices(supported) }?.let {
        generations.filterKeys { generation -> generation <= max }.values.fold(0L, Long::or) and supported
    }

    internal fun bluetoothTethering(dump: String): Boolean? {
        val values = Regex("(?m)^\\s*(?:mTetherOn|isTetheringOn)\\s*[:=]\\s*(true|false)\\s*$")
            .findAll(dump).map { it.groupValues[1] == "true" }.toSet()
        return values.singleOrNull()
    }

    private fun bluetoothTethering(): Boolean? =
        shell("dumpsys", "-t", "1", "bluetooth_manager")?.let(::bluetoothTethering)

    @Synchronized
    fun respond(context: Context, packet: JSONObject): JSONObject {
        val action = packet.opt("action") as? String ?: return JSONObject()
        if (action in SenderWifiControl.actions) return SenderWifiControl.respond(context, action, packet)
        val id = packet.opt("id") as? String ?: ""
        val sub = SimRoutes.subscriptionID(packet.opt("sim"))
        val settings = JSONObject()
        val phonePermission = Process.myUid() == 0 || context.hasPermission("android.permission.MODIFY_PHONE_STATE")
        if (action == "airplane_ack") {
            val ok = synchronized(lock) {
                if (airplaneLease?.id != id || airplaneCommandState() != true || !bluetoothOn(context)) false
                else { airplaneLease = null; true }
            }
            return settings.put("outcome", if (ok) "ok" else "unknown")
        }
        if (action == "airplane") {
            val enabled = packet.opt("enabled") as? Boolean
            return settings.put("outcome", if (enabled == null || id.isEmpty()) "unsupported"
                else changeAirplane(context, enabled, id))
        }
        settings.put("airplane", airplaneCommandState())
        val isub = if (phonePermission) dataSubscriptionService() else null
        dataSim(isub)?.let { settings.put("data_sim", it) }
        settings.put("can_data_sim", isub?.javaClass?.methods?.any { it.name == "setDefaultDataSubId" } == true)
        val tether = if (context.packageManager.hasSystemFeature("android.hardware.bluetooth"))
            SenderNetworkControl.tetheringManager(context) else null
        if (tether != null) settings.put("bt_tether", bluetoothTethering())
        if (action == "bt_tether") {
            val target = packet.opt("enabled") as? Boolean
            val before = settings.opt("bt_tether") as? Boolean
            if (tether == null || target == null || before == null) return settings.put("outcome", "unsupported")
            val ok = target == before || runCatching {
                if (target) {
                    val result = SenderNetworkControl.startTethering(tether, 2, null)
                    verify { result.getNow(0) == 0 && bluetoothTethering() == target }
                } else {
                    SenderNetworkControl.stopTethering(tether, 2)
                    verify { bluetoothTethering() == target }
                }
            }.getOrDefault(false)
            return settings.put("outcome", if (ok) "ok" else "unknown")
        }
        if (action == "data_sim") {
            if (sub == null || isub == null || !settings.optBoolean("can_data_sim")) return settings.put("outcome", "unsupported")
            val ok = runCatching {
                isub.javaClass.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType).invoke(isub, sub)
                verify { dataSim(isub) == sub }
            }.getOrDefault(false)
            return settings.put("outcome", if (ok) "ok" else "unknown")
        }
        val simIDs = packet.optJSONArray("sims") ?: JSONArray()
        val networks = JSONObject()
        if (phonePermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (index in 0 until minOf(simIDs.length(), 8)) {
                val sim = SimRoutes.subscriptionID(simIDs.opt(index)) ?: continue
                val telephony = SenderNetworkControl.telephonyFor(context, sim) ?: continue
                val allowed = allowedTypes(telephony) ?: continue
                val supported = supportedTypes(telephony) ?: continue
                val maximum = generation(allowed and supported) ?: continue
                if (action == "network_type" && sim == sub) {
                    val requested = packet.opt("value") as? Int ?: break
                    val target = maskThrough(requested, supported) ?: break
                    val ok = requested == maximum || runCatching {
                        setTypes(telephony, target)
                        verify { allowedTypes(telephony)?.let { generation(it and supported) } == requested }
                    }.getOrDefault(false)
                    return settings.put("outcome", if (ok) "ok" else "unknown")
                }
                networks.put(sim.toString(), JSONObject().put("maximum", maximum).put("choices", JSONArray(choices(supported))))
            }
        }
        return if (action == "status") settings.put("networks", networks) else settings.put("outcome", "unsupported")
    }
}
