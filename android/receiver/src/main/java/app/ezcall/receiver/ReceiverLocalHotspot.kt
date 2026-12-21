package app.ezcall.receiver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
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
import app.ezcall.android.LocalHotspotRetryTiming
import app.ezcall.android.ReceiverHotspotSnapshot
import app.ezcall.android.ReceiverHotspotJoinController
import app.ezcall.android.ReceiverJoinAction
import org.json.JSONObject

/** Runtime permissions and Location services needed for an app-scoped Wi-Fi request. */
internal object ReceiverHotspotPermissions {
    enum class Availability { READY, PERMISSION_MISSING, LOCATION_DISABLED }

    fun required(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else -> arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
    }

    /** Android 10–12 also requires Location services to be enabled even when permission is granted. */
    fun locationServicesRequired(sdk: Int = Build.VERSION.SDK_INT) =
        sdk in Build.VERSION_CODES.Q..Build.VERSION_CODES.S_V2

    fun missing(context: Context): List<String> = required().filterNot {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun granted(context: Context): Boolean = missing(context).isEmpty()

    fun locationEnabled(context: Context): Boolean {
        if (!locationServicesRequired()) return true
        val manager = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching { manager.isLocationEnabled }.getOrDefault(false)
    }

    fun availability(runtimeGranted: Boolean, locationEnabled: Boolean): Availability = when {
        !runtimeGranted -> Availability.PERMISSION_MISSING
        !locationEnabled -> Availability.LOCATION_DISABLED
        else -> Availability.READY
    }

    fun availability(context: Context): Availability =
        availability(granted(context), locationEnabled(context))

    fun ready(context: Context): Boolean = availability(context) == Availability.READY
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
    private var refreshing = false
    private var refreshGeneration = 0
    private var executing = false
    private val queuedActions = ArrayDeque<ReceiverJoinAction>()
    private var lastSnapshot = controller.snapshot()
    private val pendingReports = mutableListOf<HotspotReport>()
    private var pendingStateChange = false
    private var dispatchScheduled = false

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
        execute(controller.setLocationAvailable(ReceiverHotspotPermissions.locationEnabled(appContext), now()))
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
        if (closed || refreshing) return
        refreshing = true
        val generation = ++refreshGeneration
        try {
            if (generation != refreshGeneration) return
            execute(controller.setLocationAvailable(ReceiverHotspotPermissions.locationEnabled(appContext), now()))
            execute(controller.setPermission(ReceiverHotspotPermissions.granted(appContext), now()))
        } finally {
            if (generation == refreshGeneration) refreshing = false
        }
    }

    fun refreshWifi() {
        if (closed || refreshing) return
        refreshing = true
        val generation = ++refreshGeneration
        try {
            if (generation != refreshGeneration) return
            execute(controller.setWifiAvailable(wifi?.isWifiEnabled == true, now()))
        } finally {
            if (generation == refreshGeneration) refreshing = false
        }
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
        pendingReports.clear()
        queuedActions.clear()
        closeActive()
        controller.onSenderDisconnected(now())
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun execute(actions: List<ReceiverJoinAction>) {
        if (closed) return
        if (actions.isNotEmpty()) queuedActions.addAll(actions)
        if (executing) return
        executing = true
        try {
            while (true) {
                val current = mutableListOf<ReceiverJoinAction>()
                while (queuedActions.isNotEmpty()) current += queuedActions.removeFirst()
                val reports = mutableListOf<HotspotReport>()
                for (action in current) {
                    when (action) {
                        is ReceiverJoinAction.Close -> closeActive()
                        is ReceiverJoinAction.Open -> open(action.credentials, action.revision)
                        is ReceiverJoinAction.Report -> reports += HotspotReport(action.revision, action.outcome)
                        is ReceiverJoinAction.Schedule -> Unit
                    }
                }
                val snapshot = controller.snapshot()
                val changed = current.isNotEmpty() || snapshot != lastSnapshot
                lastSnapshot = snapshot
                if (reports.isNotEmpty() || changed) dispatch(reports, changed)
                if (queuedActions.isEmpty()) break
            }
            syncRetrySchedule()
        } finally {
            executing = false
        }
    }

    /** Callbacks and status notifications run after the action loop, never inside it. */
    private fun dispatch(reports: List<HotspotReport>, changed: Boolean) {
        pendingReports += reports
        if (changed) pendingStateChange = true
        if (dispatchScheduled) return
        dispatchScheduled = true
        handler.post {
            dispatchScheduled = false
            if (closed) {
                pendingReports.clear()
                pendingStateChange = false
                return@post
            }
            val outReports = pendingReports.toList()
            pendingReports.clear()
            val changedNow = pendingStateChange
            pendingStateChange = false
            outReports.forEach(report)
            if (changedNow) onChange()
        }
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
        if (!ReceiverHotspotPermissions.locationEnabled(appContext)) {
            execute(controller.setLocationAvailable(false, now()))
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
            val failedAt = now()
            when {
                !ReceiverHotspotPermissions.granted(appContext) ->
                    execute(controller.setPermission(false, failedAt))
                !ReceiverHotspotPermissions.locationEnabled(appContext) ->
                    execute(controller.setLocationAvailable(false, failedAt))
                else -> execute(controller.onRestricted("restricted"))
            }
        } catch (_: UnsupportedOperationException) {
            closeActive()
            execute(controller.onUnsupported(now()))
        } catch (_: IllegalArgumentException) {
            // A rejected specifier is a failed join/offer, not a permanently unsupported phone.
            closeActive()
            execute(controller.onUnavailable(now()))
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

    private fun syncRetrySchedule() {
        if (closed) return
        val at = controller.nextWakeAt()
        if (at == null) {
            retryRunnable?.let(handler::removeCallbacks)
            retryRunnable = null
            return
        }
        scheduleRetry(at)
    }

    private fun scheduleRetry(at: Long) {
        retryRunnable?.let(handler::removeCallbacks)
        retryRunnable = null
        val runnable = Runnable {
            retryRunnable = null
            if (!closed) execute(controller.tick(now()))
        }
        retryRunnable = runnable
        handler.postDelayed(runnable, LocalHotspotRetryTiming.clampedDelay(now(), at))
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 12_000L
    }
}
