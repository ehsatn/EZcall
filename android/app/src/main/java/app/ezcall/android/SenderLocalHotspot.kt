package app.ezcall.android

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings

/** Runtime permissions and Location services needed by Android's local-only hotspot API. */
internal object SenderHotspotPermissions {
    enum class Availability { READY, PERMISSION_MISSING, LOCATION_DISABLED }

    fun required(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        sdk >= Build.VERSION_CODES.O -> arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        else -> emptyArray()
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
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { manager.isLocationEnabled }.getOrDefault(false)
        } else {
            runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE) !=
                    Settings.Secure.LOCATION_MODE_OFF
            }.getOrDefault(false)
        }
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
    private val startTracker = HotspotStartTracker()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var reservationToken = 0
    private var desired = false
    private var receiverRegistered = false
    private var startTimeout: Runnable? = null
    private var hostsCheck: Runnable? = null
    private var healthCheck: Runnable? = null
    private var tickRunnable: Runnable? = null
    private var missingHostChecks = 0
    private var refreshInProgress = false
    private var refreshGeneration = 0
    private val pendingOffers = mutableListOf<HotspotOffer>()
    private var pendingStatusChange = false
    private var dispatchScheduled = false

    private val broadcasts = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!desired) return
            when (intent.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)) {
                    WifiManager.WIFI_STATE_ENABLED -> {
                        when (SenderHotspotPermissions.availability(appContext)) {
                            SenderHotspotPermissions.Availability.PERMISSION_MISSING ->
                                act(coordinator.onPermissionMissing())
                            SenderHotspotPermissions.Availability.LOCATION_DISABLED ->
                                act(coordinator.onEnvironmentUnavailable("location"))
                            SenderHotspotPermissions.Availability.READY -> {
                                val phase = coordinator.snapshot().status
                                if (phase == LocalHotspotStatus.PERMISSION_REQUIRED) {
                                    act(coordinator.onPermissionGranted(SystemClock.elapsedRealtime()))
                                } else if (phase == LocalHotspotStatus.RETRYING || phase == LocalHotspotStatus.UNAVAILABLE) {
                                    act(coordinator.retryNow(SystemClock.elapsedRealtime()))
                                }
                            }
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
            stopIfRunning()
            return
        }
        registerBroadcast()
        val availability = SenderHotspotPermissions.availability(appContext)
        if (availability != SenderHotspotPermissions.Availability.READY) {
            val actions = coordinator.setDesired(true, SystemClock.elapsedRealtime())
                .filterNot { it is SenderHotspotAction.Start }
            act(actions)
            if (availability == SenderHotspotPermissions.Availability.PERMISSION_MISSING) {
                act(coordinator.onPermissionMissing())
            } else {
                act(coordinator.onEnvironmentUnavailable("location"))
            }
            return
        }
        act(coordinator.setDesired(true, SystemClock.elapsedRealtime()))
    }

    private fun stopIfRunning() {
        if (reservation != null || startTimeout != null) stopStart()
    }

    fun refreshPermission() = onMain { refreshPermissionMain() }

    private fun refreshPermissionMain() {
        if (!desired || refreshInProgress) return
        refreshInProgress = true
        val generation = ++refreshGeneration
        try {
            if (generation != refreshGeneration) return
            val snapshot = coordinator.snapshot()
            when (SenderHotspotPermissions.availability(appContext)) {
                SenderHotspotPermissions.Availability.PERMISSION_MISSING ->
                    if (snapshot.status != LocalHotspotStatus.PERMISSION_REQUIRED) act(coordinator.onPermissionMissing())
                SenderHotspotPermissions.Availability.LOCATION_DISABLED ->
                    if (snapshot.status != LocalHotspotStatus.UNAVAILABLE || snapshot.reason != "location") {
                        act(coordinator.onEnvironmentUnavailable("location"))
                    }
                SenderHotspotPermissions.Availability.READY -> when {
                    snapshot.status == LocalHotspotStatus.PERMISSION_REQUIRED ->
                        act(coordinator.onPermissionGranted(SystemClock.elapsedRealtime()))
                    snapshot.status == LocalHotspotStatus.UNAVAILABLE &&
                        snapshot.reason in setOf("location", "restricted") ->
                        act(coordinator.retryNow(SystemClock.elapsedRealtime()))
                }
            }
        } finally {
            if (generation == refreshGeneration) refreshInProgress = false
        }
    }

    fun restart() = onMain { restartMain() }

    private fun restartMain() {
        if (!desired) return
        when (SenderHotspotPermissions.availability(appContext)) {
            SenderHotspotPermissions.Availability.PERMISSION_MISSING -> act(coordinator.onPermissionMissing())
            SenderHotspotPermissions.Availability.LOCATION_DISABLED -> act(coordinator.onEnvironmentUnavailable("location"))
            SenderHotspotPermissions.Availability.READY -> act(coordinator.onManualRestart(SystemClock.elapsedRealtime()))
        }
    }

    fun retry() = onMain { retryMain() }

    private fun retryMain() {
        if (!desired) return
        when (SenderHotspotPermissions.availability(appContext)) {
            SenderHotspotPermissions.Availability.PERMISSION_MISSING -> act(coordinator.onPermissionMissing())
            SenderHotspotPermissions.Availability.LOCATION_DISABLED -> act(coordinator.onEnvironmentUnavailable("location"))
            SenderHotspotPermissions.Availability.READY -> {
                val status = coordinator.snapshot().status
                act(if (status == LocalHotspotStatus.ACTIVE || status == LocalHotspotStatus.STARTING)
                    coordinator.onManualRestart(SystemClock.elapsedRealtime())
                else coordinator.retryNow(SystemClock.elapsedRealtime()))
            }
        }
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
        stopIfRunning()
        dispatchStatus()
    }

    private fun act(actions: List<SenderHotspotAction>) {
        var statusChanged = false
        for (action in actions) {
            when (action) {
                is SenderHotspotAction.Advertise -> {
                    enqueueOffer(action.offer)
                    statusChanged = true
                }
                SenderHotspotAction.Stop -> {
                    stopStart()
                    statusChanged = true
                }
                is SenderHotspotAction.Start -> {
                    startHotspot()
                    statusChanged = true
                }
            }
        }
        if (statusChanged) dispatchStatus()
        scheduleNext()
    }

    /** Defer callbacks until after the state mutation/action loop to avoid re-entrant refresh loops. */
    private fun enqueueOffer(offer: HotspotOffer) {
        pendingOffers += offer
        scheduleDispatch()
    }

    private fun dispatchStatus() {
        pendingStatusChange = true
        scheduleDispatch()
    }

    private fun scheduleDispatch() {
        if (dispatchScheduled) return
        dispatchScheduled = true
        handler.post {
            dispatchScheduled = false
            val offers = pendingOffers.toList()
            pendingOffers.clear()
            val status = pendingStatusChange
            pendingStatusChange = false
            offers.forEach(callbacks::onOffer)
            if (status) callbacks.onStatusChanged()
        }
    }

    private fun startHotspot() {
        cancelStartTimeout()
        if (reservation != null) stopStart()
        when (SenderHotspotPermissions.availability(appContext)) {
            SenderHotspotPermissions.Availability.PERMISSION_MISSING -> {
                failStart("permission")
                return
            }
            SenderHotspotPermissions.Availability.LOCATION_DISABLED -> {
                failStart("location")
                return
            }
            SenderHotspotPermissions.Availability.READY -> Unit
        }
        val manager = wifi
        if (manager == null) {
            failStart("unsupported")
            return
        }
        if (manager.wifiState != WifiManager.WIFI_STATE_ENABLED) {
            failStart("wifi_off")
            return
        }
        val token = startTracker.begin()
        val timeout = Runnable {
            if (!startTracker.isCurrent(token)) return@Runnable
            failStart("timeout")
        }
        startTimeout = timeout
        handler.postDelayed(timeout, START_TIMEOUT_MS)
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(active: WifiManager.LocalOnlyHotspotReservation) {
                handler.post {
                    if (!startTracker.isCurrent(token) || !desired ||
                        coordinator.snapshot().status != LocalHotspotStatus.STARTING) {
                        runCatching { active.close() }
                        return@post
                    }
                    cancelStartTimeout()
                    startTracker.markStarted(token)
                    reservation = active
                    reservationToken = token
                    missingHostChecks = 0
                    val credentials = readCredentials(active)
                    if (credentials == null) {
                        stopStart()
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
                    if (!startTracker.isCurrent(token)) return@post
                    cancelStartTimeout()
                    failStart(mapError(reason))
                }
            }

            override fun onStopped() {
                handler.post {
                    if (startTracker.consumeIntentional(token)) return@post
                    if (!startTracker.isCurrent(token)) return@post
                    startTracker.clearActive(token)
                    startTracker.invalidate()
                    if (reservationToken == token) {
                        reservation = null
                        reservationToken = 0
                    }
                    missingHostChecks = 0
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
            when (SenderHotspotPermissions.availability(appContext)) {
                SenderHotspotPermissions.Availability.PERMISSION_MISSING -> failStart("permission")
                SenderHotspotPermissions.Availability.LOCATION_DISABLED -> failStart("location")
                SenderHotspotPermissions.Availability.READY -> failStart("restricted")
            }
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
        startTracker.invalidate()
        cancelStartTimeout()
        if (reason == "permission") act(coordinator.onPermissionMissing())
        else act(coordinator.onStartFailed(reason, SystemClock.elapsedRealtime()))
    }

    private fun unexpectedStop() {
        if (!desired || !coordinator.needsHealthCheck()) return
        startTracker.invalidate()
        cancelStartTimeout()
        stopStart()
        act(coordinator.onUnexpectedStop(SystemClock.elapsedRealtime()))
    }

    /** Intentional close invalidates the specific start/reservation token and always clears its handle. */
    private fun stopStart() {
        val hadPendingStart = startTimeout != null
        cancelStartTimeout()
        val active = reservation
        val token = reservationToken.takeIf { it != 0 }
        reservation = null
        reservationToken = 0
        if (active != null || token != null || hadPendingStart || startTracker.activeToken() != null) {
            startTracker.stopIntentionally(token)
        } else {
            startTracker.invalidate()
        }
        if (active != null) runCatching { active.close() }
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
            val now = SystemClock.elapsedRealtime()
            act(coordinator.onHostsChanged(localHosts(), now))
        }
        hostsCheck = runnable
        handler.postDelayed(runnable, 1_200L)
    }

    private fun scheduleHealthCheck() {
        healthCheck?.let(handler::removeCallbacks)
        val runnable = Runnable {
            healthCheck = null
            if (!desired || !coordinator.needsHealthCheck()) return@Runnable
            when (SenderHotspotPermissions.availability(appContext)) {
                SenderHotspotPermissions.Availability.PERMISSION_MISSING -> {
                    missingHostChecks = 0
                    act(coordinator.onPermissionMissing())
                    return@Runnable
                }
                SenderHotspotPermissions.Availability.LOCATION_DISABLED -> {
                    missingHostChecks = 0
                    act(coordinator.onEnvironmentUnavailable("location"))
                    return@Runnable
                }
                SenderHotspotPermissions.Availability.READY -> Unit
            }
            val hosts = localHosts()
            val verdict = SenderHotspotHealthPolicy.check(
                reservationPresent = reservation != null,
                wifiEnabled = wifi?.wifiState == WifiManager.WIFI_STATE_ENABLED,
                hosts = hosts,
                consecutiveMissing = missingHostChecks,
            )
            when (verdict) {
                SenderHotspotHealth.STOPPED -> {
                    missingHostChecks = 0
                    unexpectedStop()
                }
                SenderHotspotHealth.WAITING -> {
                    missingHostChecks++
                    scheduleHealthCheck()
                }
                SenderHotspotHealth.HEALTHY -> {
                    missingHostChecks = 0
                    val now = SystemClock.elapsedRealtime()
                    act(coordinator.onHostsChanged(hosts, now))
                    scheduleHealthCheck()
                }
            }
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
