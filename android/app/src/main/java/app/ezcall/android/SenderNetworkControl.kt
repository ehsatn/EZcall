package app.ezcall.android

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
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
    private const val HOTSPOT_START_MS = 16_000L

    fun allowed(context: Context) = preferences(context).getBoolean(NETWORK_PERMISSION, false)

    fun allow(context: Context, enabled: Boolean) {
        preferences(context).edit().remove("enabled").putBoolean(NETWORK_PERMISSION, enabled).apply()
    }

    private fun preferences(context: Context) = context.getSharedPreferences("sender_network", Context.MODE_PRIVATE)

    private val telephonyReady by lazy {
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

    @Synchronized
    private fun tetheringManager(context: Context): Any? {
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

    /** This uses the same authenticated local component as call audio. */
    fun request(context: Context, payload: ByteArray, authorized: () -> Boolean): JSONObject? = runCatching {
        val change = if (payload.isEmpty()) null else SenderNetwork.decode(payload) ?: return null
        val link = CallAudio.Setup.open(context) ?: return null
        link.socket.use {
            if (!link.networkControl || !authorized()) return null
            it.soTimeout = when {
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
                wakeLock?.acquire(it.soTimeout.toLong())
                AudioBridge.write(link.output, AudioBridge.NETWORK, payload)
                val (type, response) = AudioBridge.read(link.input)
                check(type == AudioBridge.NETWORK)
                JSONObject(Wire.decode(response))
            } finally {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }.getOrNull()

    private var lastNetworkState: String? = null

    @Synchronized
    private fun logNetworkState(state: String, log: (String) -> Unit) {
        if (state == lastNetworkState) return
        lastNetworkState = state
        log("Network state: $state")
    }

    @SuppressLint("MissingPermission")
    fun respond(context: Context, payload: ByteArray, log: (String) -> Unit): ByteArray {
        val change = if (payload.isEmpty()) null else requireNotNull(SenderNetwork.decode(payload))
        val wifi = runCatching { context.getSystemService(WifiManager::class.java) }.getOrNull()
        val tethering = if (Process.myUid() == 0 || context.hasPermission("android.permission.TETHER_PRIVILEGED")) {
            tetheringManager(context)
        } else null
        val telephony = if (!telephonyReady) null else runCatching {
            val sim = SubscriptionManager.getDefaultDataSubscriptionId()
            if (!SubscriptionManager.isValidSubscriptionId(sim)) null
            else TelephonyManager::class.java.getConstructor(Context::class.java).newInstance(context)
                .createForSubscriptionId(sim)
        }.getOrNull()
        val canChangeData = telephony != null &&
            (Process.myUid() == 0 || context.hasPermission("android.permission.MODIFY_PHONE_STATE"))
        val canDisableWifi = Process.myUid() == 0 || context.hasPermission("android.permission.CHANGE_WIFI_STATE")

        fun wifiEnabled(): Boolean? = when (wifi?.wifiState) {
            WifiManager.WIFI_STATE_DISABLED -> false
            WifiManager.WIFI_STATE_ENABLED -> true
            else -> null
        }

        fun hotspotState(): Int? = runCatching {
            if (tethering == null || wifi == null) null
            else WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as? Int
        }.getOrNull()

        fun state(setting: SenderNetwork): Boolean? = runCatching {
            when (setting) {
                SenderNetwork.HOTSPOT -> when (hotspotState()) {
                    11, 14 -> false // WIFI_AP_STATE_DISABLED or WIFI_AP_STATE_FAILED
                    13 -> true // WIFI_AP_STATE_ENABLED
                    else -> null
                }
                SenderNetwork.MOBILE_DATA -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canChangeData) {
                    telephony?.isDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER)
                } else null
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
                SenderNetwork.HOTSPOT -> {
                    val manager = checkNotNull(tethering)
                    if (enabled) {
                        val result = startHotspot(manager, checkNotNull(wifi))
                        return waitForHotspotStart(result) { state(setting) == true }
                    }
                    manager.javaClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(manager, 0)
                }
                SenderNetwork.MOBILE_DATA -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
                    checkNotNull(telephony).setDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER, enabled)
                }
                SenderNetwork.INTERNET, SenderNetwork.INTERNET_TOGGLE -> return setInternet(
                    enabled, ensureWifiOff = {
                        wifiEnabled() == false || disableWifi() && waitForState { wifiEnabled() == false }
                    }, set = ::set
                ) && (!enabled || state(SenderNetwork.INTERNET) == true)
            }
            return waitForState { state(setting) == enabled }
        }

        val reply = JSONObject()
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

    private fun disableWifi(): Boolean {
        // The Wi-Fi shell command uses Android's caller attribution for the privileged component.
        val process = ProcessBuilder("/system/bin/cmd", "wifi", "set-wifi-enabled", "disabled")
            .redirectOutput(java.io.File("/dev/null")).redirectErrorStream(true).start()
        return try {
            process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun startHotspot(manager: Any, wifi: WifiManager): CompletableFuture<Int> {
        val type = Int::class.javaPrimitiveType
        val request = Class.forName("android.net.TetheringManager\$TetheringRequest")
        val builderType = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val builder = builderType.getConstructor(type).newInstance(0) // TETHERING_WIFI
        val configType = Class.forName("android.net.wifi.SoftApConfiguration")
        val setConfig = runCatching { builderType.getMethod("setSoftApConfiguration", configType) }.getOrNull()
        if (setConfig != null) {
            val saved = WifiManager::class.java.getMethod("getSoftApConfiguration").invoke(wifi)
            setConfig.invoke(builder, checkNotNull(saved))
        }
        val callbackType = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val started = CompletableFuture<Int>()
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
