package app.ezcall.android

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission", "DiscouragedPrivateApi", "PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal object SenderWifiControl {
    val actions = setOf("wifi_scan", "wifi_set", "wifi_join")

    fun respond(context: Context, action: String, request: JSONObject): JSONObject = runCatching {
        if (Process.myUid() != 0 && !context.hasPermission("android.permission.CHANGE_WIFI_STATE")) {
            return result("unsupported")
        }
        val wifi = if (action == "wifi_set") context.getSystemService(WifiManager::class.java)
        else stationManager(context)
        wifi ?: return result("unsupported")
        when (action) {
            "wifi_set" -> {
                val enabled = request.opt("enabled") as? Boolean ?: return result("unsupported")
                val target = if (enabled) WifiManager.WIFI_STATE_ENABLED else WifiManager.WIFI_STATE_DISABLED
                val ok = wifi.wifiState == target ||
                    SenderNetworkControl.setWifiRadio(enabled) && waitUntil(6_000) { wifi.wifiState == target }
                result(if (ok) "ok" else "unknown").apply { if (ok) put("wifi", enabled) }
            }
            "wifi_scan" -> if (wifi.isWifiEnabled) scan(wifi) else result("wifi_off")
            "wifi_join" -> if (wifi.isWifiEnabled) join(wifi, request) else result("wifi_off")
            else -> result("unsupported")
        }
    }.getOrElse { result("unsupported") }

    private fun stationManager(context: Context): WifiManager {
        // Use the helper's actual shell attribution for APIs that send an op-package name to Wi-Fi.
        val manager = Class.forName("android.os.ServiceManager")
        val binder = manager.getMethod("getService", String::class.java).invoke(null, Context.WIFI_SERVICE)
        val api = Class.forName("android.net.wifi.IWifiManager")
        val service = Class.forName("android.net.wifi.IWifiManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        return try {
            WifiManager::class.java.getConstructor(Context::class.java, api).newInstance(context, service)
        } catch (_: NoSuchMethodException) {
            WifiManager::class.java.getConstructor(Context::class.java, api, Looper::class.java)
                .newInstance(context, service, Looper.getMainLooper())
        }
    }

    private fun scan(wifi: WifiManager): JSONObject {
        val saved = wifi.configuredNetworks.orEmpty().filter { validSsid(name(it)) && it.networkId >= 0 }
        val current = connectedNetwork(wifi)
        val previous = runCatching { wifi.scanResults.orEmpty() }.getOrDefault(emptyList())
        val lastSeen = previous.maxOfOrNull { it.timestamp } ?: 0
        if (runCatching { wifi.startScan() }.getOrDefault(false)) {
            waitUntil(2_000) { runCatching { wifi.scanResults.any { it.timestamp > lastSeen } }.getOrDefault(false) }
        }
        val nearby = runCatching { wifi.scanResults.orEmpty() }.getOrDefault(previous)
        val networks = saved.sortedWith(compareBy<WifiConfiguration> { it.networkId != current }.thenBy(::name))
            .map { entry(name(it), "saved", it.networkId, it.networkId == current) }.toMutableList()
        val savedNames = saved.map(::name).toHashSet()
        nearby.sortedByDescending { it.level }
            .distinctBy { it.SSID to scanSecurity(it.capabilities) }.forEach { network ->
                val ssid = network.SSID.orEmpty()
                val security = scanSecurity(network.capabilities)
                if (security != null && validSsid(ssid) && ssid !in savedNames) {
                    networks.add(entry(ssid, security))
                }
            }
        return result("ok").put("wifi_networks", JSONArray(networks.take(25)))
    }

    private fun join(wifi: WifiManager, request: JSONObject): JSONObject {
        val ssid = (request.opt("ssid") as? String)?.takeIf(::validSsid) ?: return result("unsupported")
        val saved = wifi.configuredNetworks.orEmpty()
        val existing = request.opt("network_id") as? Int
        val security = request.opt("security") as? String
        val networkId = if (existing != null) {
            if (existing < 0 || saved.none { it.networkId == existing && name(it) == ssid }) return result("wifi_missing")
            existing
        } else {
            if (saved.any { name(it) == ssid }) return result("wifi_missing")
            if (wifi.scanResults.none { it.SSID == ssid && scanSecurity(it.capabilities) == security }) {
                return result("wifi_missing")
            }
            val credential = request.opt("wifi_password") as? String
            val config = configuration(ssid, security, credential) ?: return result("wifi_password")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wifi.addNetworkPrivileged(config).networkId
            } else wifi.addNetwork(config)
        }
        if (networkId < 0) return result("wifi_join_failed")
        val connected = runCatching {
            connectedNetwork(wifi) == networkId ||
                wifi.enableNetwork(networkId, true) && waitUntil(16_000) { connectedNetwork(wifi) == networkId }
        }.getOrDefault(false)
        if (!connected && existing == null) runCatching { wifi.removeNetwork(networkId) }
        return result(if (connected) "ok" else "wifi_join_failed")
    }

    internal fun validSsid(value: String) = value.isNotBlank() && value.toByteArray(Charsets.UTF_8).size <= 32 &&
        value.none { it.isISOControl() }

    internal fun scanSecurity(capabilities: String, supportsSae: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R): String? = when {
        listOf("EAP", "WEP", "OWE", "WAPI", "DPP").any { it in capabilities } -> null
        "PSK" in capabilities -> "wpa2"
        "SAE" in capabilities && supportsSae -> "wpa3"
        OPEN_CAPABILITIES.matches(capabilities) -> "open"
        else -> null
    }

    private fun configuration(ssid: String, security: String?, password: String?): WifiConfiguration? {
        return WifiConfiguration().apply {
            SSID = quoted(ssid)
            when (security) {
                "open" -> allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                "wpa2", "wpa3" -> {
                    val pass = password ?: return null
                    val hexKey = security == "wpa2" && pass.length == 64 && pass.all { it in "0123456789abcdefABCDEF" }
                    val size = pass.toByteArray(Charsets.UTF_8).size
                    if (!hexKey && (size !in (if (security == "wpa3") 1 else 8)..63 || pass.any { it.isISOControl() })) return null
                    preSharedKey = if (hexKey) pass else quoted(pass)
                    if (security == "wpa3") {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
                        setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE)
                    } else allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                }
                else -> return null
            }
        }
    }

    private fun name(config: WifiConfiguration) = config.SSID.orEmpty().removeSurrounding("\"")
        .replace("\\\"", "\"").replace("\\\\", "\\")

    private fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun connectedNetwork(wifi: WifiManager): Int? =
        wifi.connectionInfo?.takeIf { it.supplicantState == SupplicantState.COMPLETED }?.networkId

    private fun waitUntil(timeoutMs: Long, done: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!done()) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            Thread.sleep(200)
        }
        return true
    }

    private fun result(outcome: String) = JSONObject().put("outcome", outcome)

    private fun entry(ssid: String, security: String, networkId: Int? = null, connected: Boolean = false) =
        JSONObject().put("ssid", ssid).put("security", security).put("network_id", networkId).put("connected", connected)

    private val OPEN_CAPABILITIES = Regex("(?:\\[(?:ESS|WPS)\\])+")
}
