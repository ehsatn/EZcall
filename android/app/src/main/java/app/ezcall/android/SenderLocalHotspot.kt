package app.ezcall.android

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Runtime permissions needed by Android's local-only hotspot API. */
internal object SenderHotspotPermissions {
    fun required(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        sdk >= Build.VERSION_CODES.O -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> emptyArray()
    }

    fun missing(context: Context): List<String> = required().filterNot {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun granted(context: Context): Boolean = missing(context).isEmpty()
}

internal interface SenderLocalHotspotCallbacks {
    /** Called on the main thread with an advertisement safe to send only over authenticated links. */
    fun onOffer(offer: HotspotOffer)
    fun onStatusChanged()
}

/**
 * Owns the sender's local-only hotspot. It never starts a mobile-data tethering hotspot, never changes
 * the user's Wi-Fi radio and never records hotspot credentials in logs, status or preferences.
 */
internal class SenderLocalHotspot(
    context: Context,
    private val handler: Handler,
    private val callbacks: SenderLocalHotspotCallbacks,
) {
    private val appContext = context.applicationContext
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val coordinator = SenderHotspotCoordinator()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var desired = false
    private var startToken = 0
    private var closingIntentional = false
    private var receiverRegistered = false
    private var startTimeout: Runnable? = null
    private var hostsCheck: Runnable? = null
    private var healthCheck: Runnable? = null
    private var tickRunnable: Runnable? = null

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!desired) return
            when (intent.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)) {
                    WifiManager.WIFI_STATE_ENABLED -> {
                        if (!SenderHotspotPermissions.granted(appContext)) {
                            act(coordinator.onPermissionMissing())
                            return
                        }
                        val phase = coordinator.snapshot().status
                        if (phase == LocalHotspotStatus.PERMISSION_REQUIRED) {
                            act(coordinator.onPermissionGranted(SystemClock.elapsedRealtime()))
                        } else if (phase == LocalHotspotStatus.RETRYING || phase == LocalHotspotStatus.UNAVAILABLE) {
                            act(coordinator.retryNow(SystemClock.elapsedRealtime()))
                        }
                    }
                    WifiManager.WIFI_STATE_DISABLED -> if (coordinator.needsHealthCheck()) {
                        // Local-only hotspots cannot stay up when the Wi-Fi radio is turned off.
                        handler.postDelayed({
                            if (coordinator.needsHealthCheck() && wifi?.wifiState != WifiManager.WIFI_STATE_ENABLED) {
                                unexpectedStop()
                            }
                        }, 800L)
                    }
                }
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == handler.looper) block() else handler.post(block)
    }

    fun setDesired(value: Boolean) = onMain { setDesiredMain(value) }

    private fun setDesiredMain(value: Boolean) {
        if (value == desired) {
            if (value) refreshPermission()
            return
        }
        desired = value
        if (!value) {
            unregisterBroadcast()
            cancelSchedules()
            act(coordinator.setDesired(false, SystemClock.elapsedRealtime()))
            return
        }
        registerBroadcast()
        if (!SenderHotspotPermissions.granted(appContext)) {
            val actions = coordinator.setDesired(true, SystemClock.elapsedRealtime())
                .filterNot { it is SenderHotspotAction.Start }
            act(actions)
            act(coordinator.onPermissionMissing())
            return
        }
        act(coordinator.setDesired(true, SystemClock.elapsedRealtime()))
    }

    fun refreshPermission() = onMain { refreshPermissionMain() }

    private fun refreshPermissionMain() {
        if (!desired) return
        val granted = SenderHotspotPermissions.granted(appContext)
        val status = coordinator.snapshot().status
        if (!granted) {
            if (status != LocalHotspotStatus.PERMISSION_REQUIRED) act(coordinator.onPermissionMissing())
            return
        }
        if (status == LocalHotspotStatus.PERMISSION_REQUIRED) {
            act(coordinator.onPermissionGranted(SystemClock.elapsedRealtime()))
        }
    }

    fun restart() = onMain { restartMain() }

    private fun restartMain() {
        if (!desired) return
        if (!SenderHotspotPermissions.granted(appContext)) {
            act(coordinator.onPermissionMissing())
            return
        }
        act(coordinator.onManualRestart(SystemClock.elapsedRealtime()))
    }

    fun retry() = onMain { retryMain() }

    private fun retryMain() {
        if (!desired) return
        if (!SenderHotspotPermissions.granted(appContext)) {
            act(coordinator.onPermissionMissing())
            return
        }
        val status = coordinator.snapshot().status
        act(if (status == LocalHotspotStatus.ACTIVE || status == LocalHotspotStatus.STARTING)
            coordinator.onManualRestart(SystemClock.elapsedRealtime())
        else coordinator.retryNow(SystemClock.elapsedRealtime()))
    }

    fun onReceiverReport(report: HotspotReport) = onMain {
        if (!desired) return@onMain
        act(coordinator.onReceiverReport(report, SystemClock.elapsedRealtime()))
    }

    fun snapshot(now: Long = SystemClock.elapsedRealtime()): LocalHotspotSnapshot = coordinator.snapshot(now)

    fun currentOffer(): HotspotOffer? = coordinator.currentOffer()

    fun close() = onMain { closeMain() }

    private fun closeMain() {
        desired = false
        cancelSchedules()
        unregisterBroadcast()
        act(coordinator.setDesired(false, SystemClock.elapsedRealtime()))
        releaseReservation()
        callbacks.onStatusChanged()
    }

    private fun act(actions: List<SenderHotspotAction>) {
        var statusChanged = false
        for (action in actions) {
            when (action) {
                is SenderHotspotAction.Advertise -> {
                    callbacks.onOffer(action.offer)
                    statusChanged = true
                }
                SenderHotspotAction.Stop -> {
                    cancelStartTimeout()
                    releaseReservation()
                    statusChanged = true
                }
                is SenderHotspotAction.Start -> {
                    startHotspot()
                    statusChanged = true
                }
            }
        }
        if (statusChanged) callbacks.onStatusChanged()
        scheduleNext()
    }

    private fun startHotspot() {
        cancelStartTimeout()
        releaseReservation()
        val manager = wifi
        if (manager == null) {
            failStart("unsupported")
            return
        }
        if (!SenderHotspotPermissions.granted(appContext)) {
            act(coordinator.onPermissionMissing())
            return
        }
        if (manager.wifiState != WifiManager.WIFI_STATE_ENABLED) {
            failStart("wifi_off")
            return
        }
        val token = ++startToken
        val timeout = Runnable {
            if (token != startToken) return@Runnable
            startToken++
            failStart("timeout")
        }
        startTimeout = timeout
        handler.postDelayed(timeout, START_TIMEOUT_MS)
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(active: WifiManager.LocalOnlyHotspotReservation) {
                handler.post {
                    if (token != startToken || !desired || coordinator.snapshot().status != LocalHotspotStatus.STARTING) {
                        runCatching { active.close() }
                        return@post
                    }
                    cancelStartTimeout()
                    reservation = active
                    val credentials = readCredentials(active)
                    if (credentials == null) {
                        releaseReservation()
                        failStart("invalid")
                        return@post
                    }
                    val hosts = localHosts()
                    act(coordinator.onStarted(credentials, hosts, SystemClock.elapsedRealtime()))
                    scheduleHostsCheck()
                    scheduleHealthCheck()
                }
            }

            override fun onFailed(reason: Int) {
                handler.post {
                    if (token != startToken) return@post
                    cancelStartTimeout()
                    failStart(mapError(reason))
                }
            }

            override fun onStopped() {
                handler.post {
                    if (token != startToken) return@post
                    if (closingIntentional) {
                        closingIntentional = false
                        return@post
                    }
                    reservation = null
                    startToken++
                    if (desired && coordinator.needsHealthCheck()) {
                        act(coordinator.onUnexpectedStop(SystemClock.elapsedRealtime()))
                    }
                }
            }
        }
        try {
            manager.startLocalOnlyHotspot(callback, handler)
        } catch (_: SecurityException) {
            cancelStartTimeout()
            act(coordinator.onPermissionMissing())
        } catch (_: UnsupportedOperationException) {
            cancelStartTimeout()
            failStart("unsupported")
        } catch (_: IllegalArgumentException) {
            cancelStartTimeout()
            failStart("incompatible")
        } catch (_: IllegalStateException) {
            cancelStartTimeout()
            failStart("incompatible")
        } catch (_: Exception) {
            cancelStartTimeout()
            failStart("failed")
        }
    }

    private fun failStart(reason: String) {
        if (!desired) return
        startToken++
        if (reason == "permission") act(coordinator.onPermissionMissing())
        else act(coordinator.onStartFailed(reason, SystemClock.elapsedRealtime()))
    }

    private fun unexpectedStop() {
        if (!desired || !coordinator.needsHealthCheck()) return
        startToken++
        cancelStartTimeout()
        releaseReservation()
        act(coordinator.onUnexpectedStop(SystemClock.elapsedRealtime()))
    }

    private fun releaseReservation() {
        val active = reservation ?: return
        reservation = null
        closingIntentional = true
        runCatching { active.close() }
        handler.postDelayed({ closingIntentional = false }, 500L)
    }

    private fun scheduleNext() {
        tickRunnable?.let(handler::removeCallbacks)
        tickRunnable = null
        val at = coordinator.nextWakeAt() ?: return
        val wait = (at - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val runnable = Runnable {
            tickRunnable = null
            if (!desired) return@Runnable
            act(coordinator.tick(SystemClock.elapsedRealtime()))
        }
        tickRunnable = runnable
        handler.postDelayed(runnable, wait.coerceAtMost(60_000L))
    }

    private fun scheduleHostsCheck() {
        hostsCheck?.let(handler::removeCallbacks)
        val runnable = Runnable {
            hostsCheck = null
            if (!desired || !coordinator.needsHealthCheck()) return@Runnable
            act(coordinator.onHostsChanged(localHosts(), SystemClock.elapsedRealtime()))
        }
        hostsCheck = runnable
        handler.postDelayed(runnable, 1_200L)
    }

    private fun scheduleHealthCheck() {
        healthCheck?.let(handler::removeCallbacks)
        val runnable = Runnable {
            healthCheck = null
            if (!desired) return@Runnable
            if (!coordinator.needsHealthCheck()) return@Runnable
            val active = reservation
            if (active == null || wifi?.wifiState != WifiManager.WIFI_STATE_ENABLED) {
                unexpectedStop()
                return@Runnable
            }
            val now = SystemClock.elapsedRealtime()
            act(coordinator.onHostsChanged(localHosts(), now))
            scheduleHealthCheck()
        }
        healthCheck = runnable
        handler.postDelayed(runnable, HEALTH_INTERVAL_MS)
    }

    private fun localHosts(): List<String> = runCatching {
        LanAudio.wifiAddresses(appContext).map { it.hostAddress ?: "" }
            .filter(LocalHotspotProtocol::validHost)
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION")
    private fun readCredentials(active: WifiManager.LocalOnlyHotspotReservation): HotspotCredentials? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = runCatching { active.softApConfiguration }.getOrNull()
            if (config != null) {
                val ssid = config.ssid ?: return@runCatching null
                val password = config.passphrase ?: return@runCatching null
                val security = when (config.securityType) {
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "wpa3"
                    else -> "wpa2"
                }
                return@runCatching HotspotCredentials(ssid, password, security).takeIf { it.valid }
            }
        }
        val config: WifiConfiguration = active.wifiConfiguration ?: return@runCatching null
        val ssid = unquote(config.SSID)
        val password = unquote(config.preSharedKey)
        HotspotCredentials(ssid, password, "wpa2").takeIf { it.valid }
    }.getOrNull()

    private fun unquote(value: String?): String {
        val text = value.orEmpty()
        return if (text.length >= 2 && text.first() == '"' && text.last() == '"') {
            text.substring(1, text.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        } else text
    }

    private fun mapError(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "incompatible"
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no_channel"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "disabled"
        else -> "failed"
    }

    private fun cancelStartTimeout() {
        startTimeout?.let(handler::removeCallbacks)
        startTimeout = null
    }

    private fun cancelSchedules() {
        cancelStartTimeout()
        hostsCheck?.let(handler::removeCallbacks)
        hostsCheck = null
        healthCheck?.let(handler::removeCallbacks)
        healthCheck = null
        tickRunnable?.let(handler::removeCallbacks)
        tickRunnable = null
    }

    private fun registerBroadcast() {
        if (receiverRegistered) return
        val filter = IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(broadcasts, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(broadcasts, filter)
            }
            receiverRegistered = true
        }
    }

    private fun unregisterBroadcast() {
        if (!receiverRegistered) return
        receiverRegistered = false
        runCatching { appContext.unregisterReceiver(broadcasts) }
    }

    private companion object {
        const val START_TIMEOUT_MS = 20_000L
        const val HEALTH_INTERVAL_MS = 8_000L
    }
}
