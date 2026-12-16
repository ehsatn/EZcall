package app.ezcall.android

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.ResultReceiver
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.edit
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

@SuppressLint("DiscouragedPrivateApi", "PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object SenderNetworkControl {
    // The previous opt-in covered hotspot and mobile data, without permission to turn off Wi-Fi.
    private const val NETWORK_PERMISSION = "internet_control_enabled"
    private const val HOTSPOT_PERMISSION = "hotspot_only_enabled"
    private const val HOTSPOT_START_MS = 16_000L

    enum class Access {
        INTERNET, HOTSPOT_ONLY;

        fun permits(setting: SenderNetwork) = this == INTERNET || setting == SenderNetwork.HOTSPOT
    }

    // This firmware reports Android 12 but implements the API 27 tethering interface.
    fun supportsHotspotOnly(sdk: Int = Build.VERSION.SDK_INT, model: String = Build.MODEL,
                            build: String = Build.VERSION.INCREMENTAL) =
        sdk == Build.VERSION_CODES.O_MR1 && SenderFirmware.profile(model, build) == SenderFirmware.HANOFER_5300_HOTSPOT

    fun access(context: Context): Access? {
        val prefs = preferences(context)
        return when {
            prefs.getBoolean(NETWORK_PERMISSION, false) -> Access.INTERNET
            prefs.getBoolean(HOTSPOT_PERMISSION, false) && supportsHotspotOnly() &&
                Settings.System.canWrite(context) -> Access.HOTSPOT_ONLY
            else -> null
        }
    }

    fun allow(context: Context, access: Access?) {
        preferences(context).edit {
            remove("enabled")
            putBoolean(NETWORK_PERMISSION, access == Access.INTERNET)
            putBoolean(HOTSPOT_PERMISSION, access == Access.HOTSPOT_ONLY)
        }
    }

    private fun preferences(context: Context) = context.getSharedPreferences("sender_network", Context.MODE_PRIVATE)

    private val telephonyReady by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@lazy true
        // Unlike an app spawned by Android, the app_process component must initialize this framework explicitly.
        runCatching {
            val initializer = Class.forName("android.telephony.TelephonyFrameworkInitializer")
            if (initializer.getMethod("getTelephonyServiceManager").invoke(null) == null) {
                val type = Class.forName("android.os.TelephonyServiceManager")
                initializer.getMethod("setTelephonyServiceManager", type)
                    .invoke(null, type.getConstructor().newInstance())
            }
        }.isSuccess
    }

    private var cachedTetheringManager: Any? = null

    private class LegacyTethering(val service: Any, val api: Class<*>, val caller: String)

    private fun legacyTethering(context: Context): LegacyTethering? = runCatching {
        val manager = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        val binder = manager.invoke(null, "connectivity") as? IBinder ?: return null
        val api = Class.forName("android.net.IConnectivityManager")
        val service = Class.forName("android.net.IConnectivityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        val caller = context.packageName
        if (api.getMethod("isTetheringSupported", String::class.java).invoke(service, caller) != true) return null
        LegacyTethering(service, api, caller)
    }.getOrNull()

    @Synchronized
    internal fun tetheringManager(context: Context): Any? {
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) return legacyTethering(context)
        if (Process.myUid() != 0 && !context.hasPermission("android.permission.TETHER_PRIVILEGED")) return null
        cachedTetheringManager?.let { return it }
        return runCatching {
            val service = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            val connector = Supplier { service.invoke(null, "tethering") as? IBinder }
            checkNotNull(connector.get())
            // The default manager retains the base system context and sends "android" as the shell caller.
            Class.forName("android.net.TetheringManager")
                .getConstructor(Context::class.java, Supplier::class.java).newInstance(context, connector)
        }.getOrNull()?.also { cachedTetheringManager = it }
    }

    internal fun telephonyFor(context: Context, sub: Int): TelephonyManager? =
        if (!telephonyReady || sub < 0) null else runCatching {
            TelephonyManager::class.java.getConstructor(Context::class.java).newInstance(context).createForSubscriptionId(sub)
        }.getOrNull()

    fun request(context: Context, access: Access, payload: ByteArray, authorized: () -> Boolean): JSONObject? = runCatching {
        val change = if (payload.isEmpty()) null else SenderNetwork.decode(payload) ?: return null
        if (change != null && !access.permits(change.first)) return null
        val link = when (access) {
            Access.INTERNET -> CallAudio.Setup.open(context) ?: return null
            Access.HOTSPOT_ONLY -> null
        }
        link?.socket.use {
            if (link?.networkControl == false || !authorized()) return null
            val timeout = when {
                change == null -> 3_000
                change.first == SenderNetwork.INTERNET || change.first == SenderNetwork.INTERNET_TOGGLE -> 30_000
                change.first == SenderNetwork.HOTSPOT && change.second -> 19_000
                else -> 12_000
            }
            // Keep the multi-step change running if the screen goes to sleep before Android confirms it.
            val wakeLock = change?.let {
                context.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:network-change")
            }
            try {
                wakeLock?.acquire(timeout.toLong())
                if (link == null) return directHotspot(context, change?.second, authorized)
                link.socket.soTimeout = timeout
                AudioBridge.write(link.output, AudioBridge.NETWORK, payload)
                val (type, response) = AudioBridge.read(link.input)
                check(type == AudioBridge.NETWORK)
                JSONObject(Wire.decode(response))
            } finally {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }.getOrNull()

    private fun directHotspot(context: Context, target: Boolean?, authorized: () -> Boolean): JSONObject {
        val reply = JSONObject().put("network_ready", false)
        val manager = legacyTethering(context) ?: return reply
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return reply
        fun state() = hotspotEnabled(readHotspotState(wifi))
        val result = checkHotspot(target, authorized, ::state) { setHotspot(manager, wifi, it, ::state) }
        return reply.put("network_ready", result.enabled != null)
            .put(SenderNetwork.HOTSPOT.field, result.enabled).put("ok", result.ok)
    }

    internal data class HotspotStatus(val enabled: Boolean?, val ok: Boolean? = null)

    internal fun checkHotspot(target: Boolean?, authorized: () -> Boolean, state: () -> Boolean?,
                              change: (Boolean) -> Boolean): HotspotStatus {
        val before = state()
        if (target == null) return HotspotStatus(before)
        if (before == null || !authorized()) return HotspotStatus(null, false)
        val accepted = before == target || runCatching { change(target) }.getOrDefault(false)
        val current = state()
        return HotspotStatus(current, accepted && current == target)
    }

    private fun readHotspotState(wifi: WifiManager): Int? = runCatching {
        WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as? Int
    }.getOrNull()

    internal fun hotspotEnabled(state: Int?): Boolean? = when (state) {
        11, 14 -> false // WIFI_AP_STATE_DISABLED or WIFI_AP_STATE_FAILED
        13 -> true // WIFI_AP_STATE_ENABLED
        else -> null // Changing state, or unavailable
    }

    private fun setHotspot(manager: Any, wifi: WifiManager, enabled: Boolean, state: () -> Boolean?): Boolean {
        if (enabled) {
            val result = startTethering(manager, 0, wifi)
            return waitForHotspotStart(result) { state() == true }
        }
        stopTethering(manager, 0)
        return waitForState { state() == false }
    }

    private var lastNetworkState: String? = null

    @Synchronized
    private fun logNetworkState(state: String, log: (String) -> Unit) {
        if (state == lastNetworkState) return
        lastNetworkState = state
        log("Network state: $state")
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun respond(context: Context, payload: ByteArray, log: (String) -> Unit): ByteArray {
        val change = if (payload.isEmpty()) null else requireNotNull(SenderNetwork.decode(payload))
        val wifi = runCatching { context.getSystemService(WifiManager::class.java) }.getOrNull()
        val tethering = tetheringManager(context)
        val telephony = runCatching {
            val sim = SubscriptionManager.getDefaultDataSubscriptionId()
            telephonyFor(context, sim)
        }.getOrNull()
        val canChangeData = telephony != null &&
            (Process.myUid() == 0 || context.hasPermission("android.permission.MODIFY_PHONE_STATE"))
        val canDisableWifi = Process.myUid() == 0 || context.hasPermission("android.permission.CHANGE_WIFI_STATE")

        fun wifiEnabled(): Boolean? = when (wifi?.wifiState) {
            WifiManager.WIFI_STATE_DISABLED -> false
            WifiManager.WIFI_STATE_ENABLED -> true
            else -> null
        }

        fun hotspotState(): Int? = if (tethering == null || wifi == null) null else readHotspotState(wifi)

        fun state(setting: SenderNetwork): Boolean? = runCatching {
            when (setting) {
                SenderNetwork.HOTSPOT -> hotspotEnabled(hotspotState())
                SenderNetwork.MOBILE_DATA -> when {
                    !canChangeData -> null
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                        telephony?.isDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER)
                    else -> telephony?.isDataEnabled
                }
                SenderNetwork.INTERNET -> if (canDisableWifi) {
                    val wifiOn = wifiEnabled() ?: return@runCatching null
                    val dataOn = state(SenderNetwork.MOBILE_DATA) ?: return@runCatching null
                    val hotspotOn = state(SenderNetwork.HOTSPOT) ?: return@runCatching null
                    dataOn && hotspotOn && !wifiOn
                } else null
                // Keep the switch on when a hotspot is still running without mobile data.
                SenderNetwork.INTERNET_TOGGLE -> if (canDisableWifi && state(SenderNetwork.MOBILE_DATA) != null) {
                    state(SenderNetwork.HOTSPOT)
                } else null
            }
        }.getOrNull()

        fun set(setting: SenderNetwork, enabled: Boolean): Boolean {
            val before = state(setting) ?: return false
            if (setting != SenderNetwork.INTERNET_TOGGLE && before == enabled) return true
            when (setting) {
                SenderNetwork.HOTSPOT -> return setHotspot(checkNotNull(tethering), checkNotNull(wifi), enabled) {
                    state(setting)
                }
                SenderNetwork.MOBILE_DATA -> {
                    val manager = checkNotNull(telephony)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        manager.setDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER, enabled)
                    } else {
                        manager.setDataEnabled(enabled)
                    }
                }
                SenderNetwork.INTERNET, SenderNetwork.INTERNET_TOGGLE -> return setInternet(
                    enabled, ensureWifiOff = {
                        wifiEnabled() == false || setWifiRadio(false) && waitForState { wifiEnabled() == false }
                    }, set = ::set
                ) && (!enabled || state(SenderNetwork.INTERNET) == true)
            }
            return waitForState { state(setting) == enabled }
        }

        val reply = JSONObject().put("network_ready", true)
        if (canDisableWifi && wifi != null) {
            reply.put("wifi_tools", true).put("wifi", runCatching { wifiEnabled() }.getOrNull())
        }
        if (change != null) {
            val (setting, enabled) = change
            val locked = runCatching { context.getSystemService(KeyguardManager::class.java).isDeviceLocked }.getOrNull()
            val interactive = runCatching { context.getSystemService(PowerManager::class.java).isInteractive }.getOrNull()
            log("Network change: ${setting.field}=$enabled locked=$locked interactive=$interactive")
            val ok = runCatching { set(setting, enabled) }.onFailure { error ->
                val cause = error.cause ?: error
                Log.w("EzcallNetwork", "${setting.field} change failed: ${cause.javaClass.simpleName}: ${cause.message.orEmpty()}")
                log("Network change failed: ${setting.field}, ${cause.javaClass.simpleName}")
            }.getOrDefault(false)
            reply.put("ok", ok)
            log("Network change: ${setting.field}=$enabled confirmed=$ok")
        }
        for (setting in SenderNetwork.entries) reply.put(setting.field, state(setting))
        val wifiOn = runCatching { wifiEnabled() }.getOrNull()
        logNetworkState("wifi=$wifiOn mobile_data=${reply.opt(SenderNetwork.MOBILE_DATA.field)} " +
            "hotspot_state=${hotspotState()}", log)
        return reply.toString().toByteArray()
    }

    internal fun setInternet(
        enabled: Boolean, ensureWifiOff: () -> Boolean, set: (SenderNetwork, Boolean) -> Boolean
    ): Boolean =
        if (enabled) set(SenderNetwork.MOBILE_DATA, true) && ensureWifiOff() && set(SenderNetwork.HOTSPOT, true)
        else set(SenderNetwork.HOTSPOT, false) && set(SenderNetwork.MOBILE_DATA, false)

    internal fun waitForHotspotStart(
        result: CompletableFuture<Int>,
        now: () -> Long = SystemClock::elapsedRealtime,
        pause: (Long) -> Unit = Thread::sleep,
        enabled: () -> Boolean
    ): Boolean = waitForState(HOTSPOT_START_MS, now, pause) {
        // Some builds report the start callback late. An explicit rejection still ends the wait.
        val code = result.getNow(0)
        check(code == 0) { "Tethering was rejected (code $code)" }
        enabled()
    }

    private fun waitForState(
        timeoutMs: Long = 5_000,
        now: () -> Long = SystemClock::elapsedRealtime,
        pause: (Long) -> Unit = Thread::sleep,
        matches: () -> Boolean
    ): Boolean {
        val deadline = now() + timeoutMs
        while (!matches()) {
            val remaining = deadline - now()
            if (remaining <= 0) return false
            pause(minOf(remaining, 100))
        }
        return true
    }

    internal fun setWifiRadio(enabled: Boolean): Boolean {
        // The Wi-Fi shell command uses Android's caller attribution for the privileged component.
        val command = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            arrayOf("/system/bin/svc", "wifi", if (enabled) "enable" else "disable")
        } else arrayOf("/system/bin/cmd", "wifi", "set-wifi-enabled", if (enabled) "enabled" else "disabled")
        val process = ProcessBuilder(*command).redirectOutput(java.io.File("/dev/null")).redirectErrorStream(true).start()
        return try {
            process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    internal fun stopTethering(manager: Any, transport: Int) {
        val type = Int::class.javaPrimitiveType
        if (manager is LegacyTethering) {
            manager.api.getMethod("stopTethering", type, String::class.java)
                .invoke(manager.service, transport, manager.caller)
        } else manager.javaClass.getMethod("stopTethering", type).invoke(manager, transport)
    }

    internal fun startTethering(manager: Any, transport: Int, wifi: WifiManager?): CompletableFuture<Int> {
        val type = Int::class.javaPrimitiveType
        val started = CompletableFuture<Int>()
        if (manager is LegacyTethering) {
            val callback = object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: android.os.Bundle?) {
                    started.complete(resultCode)
                }
            }
            manager.api.getMethod("startTethering", type, ResultReceiver::class.java,
                Boolean::class.javaPrimitiveType, String::class.java)
                .invoke(manager.service, transport, callback, false, manager.caller)
            return started
        }
        val request = Class.forName("android.net.TetheringManager\$TetheringRequest")
        val builderType = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val builder = builderType.getConstructor(type).newInstance(transport)
        if (wifi != null) {
            val configType = Class.forName("android.net.wifi.SoftApConfiguration")
            val setConfig = runCatching { builderType.getMethod("setSoftApConfiguration", configType) }.getOrNull()
            if (setConfig != null) {
                val saved = WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wifi)
                setConfig.invoke(builder, checkNotNull(saved))
            }
        } else {
            runCatching { builderType.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType)
                .invoke(builder, false) }
        }
        val callbackType = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val callback = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(callbackType)) { _, method, arguments ->
            when (method.name) {
                "onTetheringStarted" -> started.complete(0)
                "onTetheringFailed" -> started.complete(arguments?.firstOrNull() as? Int ?: -1)
            }
            null
        }
        manager.javaClass.getMethod("startTethering", request, Executor::class.java, callbackType)
            .invoke(manager, builderType.getMethod("build").invoke(builder), Executor { it.run() }, callback)
        return started
    }
}
