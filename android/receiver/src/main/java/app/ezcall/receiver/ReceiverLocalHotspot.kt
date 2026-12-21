package app.ezcall.receiver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import app.ezcall.android.HotspotCredentials
import app.ezcall.android.HotspotOffer
import app.ezcall.android.HotspotReport
import app.ezcall.android.ReceiverHotspotSnapshot
import app.ezcall.android.ReceiverHotspotJoinController
import app.ezcall.android.ReceiverJoinAction
import org.json.JSONObject

/** Runtime permissions needed for an app-scoped Wi-Fi request on the receiving phone. */
internal object ReceiverHotspotPermissions {
    fun required(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun missing(context: Context): List<String> = required().filterNot {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun granted(context: Context): Boolean = missing(context).isEmpty()
}

/**
 * App-scoped Wi-Fi request for the sender's local-only hotspot. The request is held only while call
 * audio needs the local link and released afterwards so normal Wi-Fi is restored.
 */
internal class ReceiverLocalHotspot(
    context: Context,
    private val handler: Handler,
    private val report: (HotspotReport) -> Unit,
    private val onChange: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val controller = ReceiverHotspotJoinController()
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null
    private var requestTimeout: Runnable? = null
    private var retryRunnable: Runnable? = null
    private var broadcastRegistered = false
    private var closed = false

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
            when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)) {
                WifiManager.WIFI_STATE_ENABLED -> execute(controller.setWifiAvailable(true, now()))
                WifiManager.WIFI_STATE_DISABLED -> execute(controller.setWifiAvailable(false, now()))
            }
        }
    }

    fun start() {
        if (closed) return
        if (!broadcastRegistered) {
            val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(broadcasts, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appContext.registerReceiver(broadcasts, filter)
                }
                broadcastRegistered = true
            }
        }
        execute(controller.setPermission(ReceiverHotspotPermissions.granted(appContext), now()))
        execute(controller.setWifiAvailable(wifi?.isWifiEnabled == true, now()))
    }

    fun onOffer(message: JSONObject) {
        if (closed) return
        val offer = HotspotOffer.read(message) ?: return
        execute(controller.onOffer(offer, now()))
    }

    fun onSenderCapability(supported: Boolean) {
        if (closed) return
        execute(if (supported) controller.onSenderConnected(now()) else controller.onSenderDisconnected(now()))
    }

    fun onSenderConnected() {
        if (closed) return
        execute(controller.onSenderConnected(now()))
    }

    fun onSenderDisconnected() {
        if (closed) return
        execute(controller.onSenderDisconnected(now()))
    }

    fun setNeed(reason: String, active: Boolean) {
        if (closed) return
        execute(controller.setNeed(reason, active, now()))
    }

    fun refreshPermission() {
        if (closed) return
        execute(controller.setPermission(ReceiverHotspotPermissions.granted(appContext), now()))
    }

    fun refreshWifi() {
        if (closed) return
        execute(controller.setWifiAvailable(wifi?.isWifiEnabled == true, now()))
    }

    fun manualRetry() {
        if (closed) return
        refreshPermission()
        refreshWifi()
        execute(controller.manualRetry(now()))
    }

    fun snapshot(): ReceiverHotspotSnapshot = controller.snapshot()

    fun close() {
        if (closed) return
        closed = true
        if (broadcastRegistered) {
            broadcastRegistered = false
            runCatching { appContext.unregisterReceiver(broadcasts) }
        }
        retryRunnable?.let(handler::removeCallbacks)
        retryRunnable = null
        closeActive()
        controller.onSenderDisconnected(now())
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun execute(actions: List<ReceiverJoinAction>) {
        for (action in actions) {
            when (action) {
                is ReceiverJoinAction.Close -> closeActive()
                is ReceiverJoinAction.Open -> open(action.credentials, action.revision)
                is ReceiverJoinAction.Report -> report(HotspotReport(action.revision, action.outcome))
                is ReceiverJoinAction.Schedule -> scheduleRetry(action.at)
            }
        }
        onChange()
    }

    private fun open(credentials: HotspotCredentials, revision: Int) {
        if (closed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            execute(controller.onUnsupported(now()))
            return
        }
        val manager = connectivity
        if (manager == null) {
            execute(controller.onUnsupported(now()))
            return
        }
        if (!ReceiverHotspotPermissions.granted(appContext)) {
            execute(controller.setPermission(false, now()))
            return
        }
        closeActive()
        val specifier = runCatching {
            val builder = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid)
            when (credentials.security) {
                "wpa3" -> builder.setWpa3Passphrase(credentials.password)
                "wpa2" -> builder.setWpa2Passphrase(credentials.password)
                else -> return@runCatching null
            }
            builder.build()
        }.getOrNull()
        if (specifier == null) {
            execute(controller.onUnavailable(now()))
            return
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()
        lateinit var callback: ConnectivityManager.NetworkCallback
        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (closed || activeCallback !== callback) return
                cancelTimeout()
                activeNetwork = network
                execute(controller.onAvailable(now()))
            }

            override fun onUnavailable() {
                if (closed || activeCallback !== callback) return
                cancelTimeout()
                activeCallback = null
                activeNetwork = null
                runCatching { manager.unregisterNetworkCallback(callback) }
                execute(controller.onUnavailable(now()))
            }

            override fun onLost(network: Network) {
                if (closed || activeCallback !== callback) return
                cancelTimeout()
                activeCallback = null
                activeNetwork = null
                runCatching { manager.unregisterNetworkCallback(callback) }
                execute(controller.onLost(now()))
            }
        }
        activeCallback = callback
        activeNetwork = null
        val timeout = Runnable {
            if (activeCallback !== callback) return@Runnable
            closeActive()
            execute(controller.onUnavailable(now(), timeout = true))
        }
        requestTimeout = timeout
        handler.postDelayed(timeout, REQUEST_TIMEOUT_MS)
        try {
            manager.requestNetwork(request, callback, handler)
        } catch (_: SecurityException) {
            closeActive()
            execute(controller.setPermission(false, now()))
        } catch (_: UnsupportedOperationException) {
            closeActive()
            execute(controller.onUnsupported(now()))
        } catch (_: IllegalArgumentException) {
            closeActive()
            execute(controller.onUnsupported(now()))
        } catch (_: Exception) {
            closeActive()
            execute(controller.onUnavailable(now()))
        }
    }

    private fun closeActive() {
        cancelTimeout()
        val callback = activeCallback ?: return
        activeCallback = null
        activeNetwork = null
        runCatching { connectivity?.unregisterNetworkCallback(callback) }
    }

    private fun cancelTimeout() {
        requestTimeout?.let(handler::removeCallbacks)
        requestTimeout = null
    }

    private fun scheduleRetry(at: Long) {
        retryRunnable?.let(handler::removeCallbacks)
        retryRunnable = null
        val runnable = Runnable {
            retryRunnable = null
            if (!closed) execute(controller.tick(now()))
        }
        retryRunnable = runnable
        handler.postDelayed(runnable, (at - now()).coerceAtLeast(0L).coerceAtMost(60_000L))
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 12_000L
    }
}
