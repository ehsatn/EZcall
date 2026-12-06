package app.ezcall.android

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.telephony.TelephonyManager
import androidx.core.content.pm.PackageInfoCompat
import rikka.shizuku.Shizuku

/**
 * What this phone offers the relay, gathered without a call or a paired receiver. The same report serves the
 * in-app support report and `adb shell am broadcast` on test devices. It holds no addresses, numbers, contacts,
 * messages or account names.
 */
internal object DeviceProfile {
    const val SCHEMA = 1
    const val PROBE_ACTION = "app.ezcall.android.PROBE"

    enum class Support { READY, NEEDS_SETUP, UNSUPPORTED, UNKNOWN }

    data class Verdict(val support: Support, val reason: String) {
        override fun toString() = "${support.name.lowercase()}: $reason"
    }

    fun relaySupport(hasAdapter: Boolean, enabled: Boolean?, peripheral: Boolean?) = when {
        !hasAdapter -> Verdict(Support.UNSUPPORTED, "no Bluetooth adapter")
        enabled != true -> Verdict(Support.UNKNOWN, "Bluetooth is off, so LE advertising support can't be read")
        peripheral == false -> Verdict(Support.UNSUPPORTED, "Bluetooth LE advertising unavailable")
        peripheral == true -> Verdict(Support.READY, "Bluetooth LE peripheral available")
        else -> Verdict(Support.UNKNOWN, "Bluetooth LE advertising support unreadable")
    }

    fun callAudioSupport(sdk: Int, telephony: Boolean, method: String?, interceptable: Boolean?) = when {
        !telephony -> Verdict(Support.UNSUPPORTED, "no telephony")
        sdk < Build.VERSION_CODES.TIRAMISU -> Verdict(Support.UNSUPPORTED, "SIM call audio needs Android 13 or later")
        interceptable == false -> Verdict(Support.UNSUPPORTED, "firmware doesn't expose telephony audio")
        method == null -> Verdict(Support.NEEDS_SETUP, "no call audio setup method")
        interceptable == null -> Verdict(Support.NEEDS_SETUP, "start call audio to check the firmware")
        else -> Verdict(Support.READY, "telephony audio interceptable through $method")
    }

    fun backgroundRisks(ignoringOptimizations: Boolean?, restricted: Boolean?, standbyBucket: Int?, xiaomi: Boolean,
                        notifications: Boolean?): List<String> = buildList {
        if (ignoringOptimizations == false) add("battery optimization on")
        if (restricted == true) add("background restricted")
        // UsageStatsManager.STANDBY_BUCKET_RARE is 40 and RESTRICTED is 45.
        if (standbyBucket != null && standbyBucket >= 40) add("standby bucket $standbyBucket")
        if (xiaomi) add("Xiaomi Autostart and battery saver can't be read; check them")
        if (notifications == false) add("notifications off")
    }

    /** ApplicationExitInfo reason names, by value, so they read the same on every Android version. */
    fun exitReason(reason: Int) = listOf(
        "unknown", "exit_self", "signaled", "low_memory", "crash", "crash_native", "anr", "initialization_failure",
        "permission_change", "excessive_resource_usage", "user_requested", "user_stopped", "dependency_died", "other",
        "freezer", "package_state_change", "package_updated"
    ).getOrElse(reason) { "reason_$reason" }

    fun interceptable(component: String?): Boolean? =
        component?.let { Regex("""Interceptable: (true|false)""").find(it)?.groupValues?.get(1)?.toBooleanStrict() }

    /** Profile, journal summary and recent events as one JSON object. [component] is the call audio component's text. */
    fun probe(context: Context, component: String?): String {
        val entries = ConnectionJournal.entries(context)
        val stats = ConnectionJournal.summarize(entries)
        return json(linkedMapOf(
            "schema" to SCHEMA,
            "collected_at" to System.currentTimeMillis(),
            "profile" to collect(context, component),
            "journal" to summary(stats),
            "recent_events" to entries.takeLast(40).map { ConnectionJournal.encode(it).replace('\t', ' ') },
            "call_audio_component" to component
        ))
    }

    /** Text for the shared support report: the journal summary, recent events and the profile as JSON. */
    fun reportSection(context: Context, component: String?): String {
        val entries = ConnectionJournal.entries(context)
        return buildString {
            appendLine("Connection summary (schema $SCHEMA): " + json(summary(ConnectionJournal.summarize(entries))))
            appendLine("Device profile: " + json(collect(context, component)))
            appendLine("Recent connection events:")
            entries.takeLast(40).forEach { appendLine(ConnectionJournal.encode(it).replace('\t', ' ')) }
        }
    }

    fun summary(summary: ConnectionJournal.Summary) = linkedMapOf(
        "since" to summary.since, "events" to summary.events, "relay_starts" to summary.relayStarts,
        "unclean_restarts" to summary.uncleanRestarts, "reboots" to summary.reboots,
        "links_authenticated" to summary.authenticated, "links_dropped" to summary.drops,
        "drops_per_connected_hour" to summary.dropsPerHour?.let { "%.2f".format(java.util.Locale.ROOT, it) },
        "connected_minutes" to summary.connectedMs / 60_000, "handshake_timeouts" to summary.handshakeTimeouts,
        "server_restarts" to summary.serverRestarts, "bluetooth_off" to summary.bluetoothOff,
        "audio_offered" to summary.audioOffered, "audio_active" to summary.audioActive,
        "audio_failed" to summary.audioFailed, "audio_route_switches" to summary.routeSwitches,
        "drop_reasons" to summary.dropReasons.associate { it }, "audio_failures" to summary.audioFailures.associate { it }
    )

    @SuppressLint("MissingPermission")
    fun collect(context: Context, component: String?): Map<String, Any?> {
        val pm = context.packageManager
        val info = runCatching { pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        val bluetoothOn = adapter?.let { runCatching { it.isEnabled }.getOrNull() }
        val peripheral = adapter?.takeIf { bluetoothOn == true }?.let { runCatching { it.isMultipleAdvertisementSupported }.getOrNull() }
        val telephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val phone = context.getSystemService(TelephonyManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val ignoring = runCatching { power.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull()
        val restricted = if (Build.VERSION.SDK_INT >= 28) runCatching { activity.isBackgroundRestricted }.getOrNull() else null
        val bucket = if (Build.VERSION.SDK_INT >= 28) runCatching {
            context.getSystemService(UsageStatsManager::class.java).appStandbyBucket
        }.getOrNull() else null
        val notifications = runCatching { context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() }.getOrNull()
        val method = runCatching { CallAudio.Setup.method(context)?.name }.getOrNull()
        val intercept = interceptable(component)
        val xiaomi = XiaomiBackground.applies()

        return linkedMapOf(
            "device" to linkedMapOf(
                "manufacturer" to Build.MANUFACTURER, "brand" to Build.BRAND, "model" to Build.MODEL,
                "device" to Build.DEVICE, "fingerprint" to Build.FINGERPRINT, "incremental" to Build.VERSION.INCREMENTAL,
                "sdk" to Build.VERSION.SDK_INT, "release" to Build.VERSION.RELEASE,
                "security_patch" to Build.VERSION.SECURITY_PATCH,
                "soc" to if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
            ),
            "app" to linkedMapOf(
                "version" to info?.versionName,
                "version_code" to info?.let(PackageInfoCompat::getLongVersionCode)
            ),
            "bluetooth" to linkedMapOf(
                "adapter" to (adapter != null), "enabled" to bluetoothOn, "le_peripheral" to peripheral,
                "le_2m_phy" to adapter?.let { runCatching { it.isLe2MPhySupported }.getOrNull() },
                "le_coded_phy" to adapter?.let { runCatching { it.isLeCodedPhySupported }.getOrNull() },
                "le_extended_advertising" to adapter?.let { runCatching { it.isLeExtendedAdvertisingSupported }.getOrNull() },
                "le_max_advertising_data" to adapter?.let { runCatching { it.leMaximumAdvertisingDataLength }.getOrNull() }
            ),
            "telephony" to linkedMapOf(
                "feature" to telephony,
                "sim_state" to runCatching { simState(phone.simState) }.getOrNull(),
                "modems" to runCatching {
                    if (Build.VERSION.SDK_INT >= 30) phone.activeModemCount else @Suppress("DEPRECATION") phone.phoneCount
                }.getOrNull()
            ),
            "call_audio" to linkedMapOf(
                "pstn_audio_api" to supportsPstnCallAudio(), "handset_isolation_api" to supportsHandsetAudioIsolation(),
                "method" to method, "enabled" to runCatching { CallAudio.Setup.enabled(context) }.getOrNull(),
                "normal_mode_only" to runCatching { CallAudio.Setup.normalCallMode(context) }.getOrNull(),
                "root_available" to runCatching { CallAudio.Setup.offersRoot() }.getOrNull(),
                "shizuku_running" to runCatching { Shizuku.pingBinder() }.getOrNull(),
                "shizuku_supported" to runCatching { Shizuku.pingBinder() && ShizukuAudioLauncher.supported() }.getOrNull(),
                "interceptable" to intercept,
                "remembered_route" to when (UplinkHealth.lastAutomaticRouteIsNormal(context)) {
                    true -> "normal"; false -> "redirect"; null -> null
                },
                "uplink_confirmed_normal" to UplinkHealth.confirmed(context, redirect = false),
                "uplink_confirmed_redirect" to UplinkHealth.confirmed(context, redirect = true),
                "guided_tests" to RealCallAudioTest.Mode.entries.associate { it.name to UplinkHealth.heard(context, it)?.name }
            ),
            "power" to linkedMapOf(
                "ignoring_battery_optimizations" to ignoring, "background_restricted" to restricted,
                "standby_bucket" to bucket, "power_save" to runCatching { power.isPowerSaveMode }.getOrNull(),
                "device_idle" to runCatching { power.isDeviceIdleMode }.getOrNull(),
                "notifications_enabled" to notifications, "xiaomi_family" to xiaomi
            ),
            "network" to linkedMapOf("wifi" to wifiConnected(context)),
            "permissions" to info?.let { permissions(pm, it) },
            "recent_exits" to recentExits(context, activity),
            "verdict" to linkedMapOf(
                "relay" to relaySupport(adapter != null, bluetoothOn, peripheral).toString(),
                "call_audio" to callAudioSupport(Build.VERSION.SDK_INT, telephony, method, intercept).toString(),
                "background_risks" to backgroundRisks(ignoring, restricted, bucket, xiaomi, notifications)
            )
        )
    }

    private fun simState(state: Int) = when (state) {
        TelephonyManager.SIM_STATE_ABSENT -> "absent"
        TelephonyManager.SIM_STATE_READY -> "ready"
        TelephonyManager.SIM_STATE_PIN_REQUIRED, TelephonyManager.SIM_STATE_PUK_REQUIRED -> "locked"
        TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "network_locked"
        else -> "other_$state"
    }

    private fun wifiConnected(context: Context) = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrNull()

    private fun permissions(pm: PackageManager, info: PackageInfo): Map<String, Boolean> {
        val names = info.requestedPermissions ?: return emptyMap()
        val flags = info.requestedPermissionsFlags ?: return emptyMap()
        return names.indices.filter { index ->
            runCatching {
                pm.getPermissionInfo(names[index], 0).protectionLevel and PermissionInfo.PROTECTION_MASK_BASE ==
                    PermissionInfo.PROTECTION_DANGEROUS
            }.getOrDefault(false)
        }.associate { index ->
            names[index].substringAfterLast('.') to (flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0)
        }
    }

    private fun recentExits(context: Context, activity: ActivityManager): List<String>? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            activity.getHistoricalProcessExitReasons(context.packageName, 0, 8).map {
                "${it.timestamp} ${exitReason(it.reason)} importance=${it.importance} " +
                    "process=${it.processName.substringAfter(context.packageName).ifEmpty { "main" }}"
            }
        }.getOrNull()
    }

    fun json(value: Any?): String = buildString { writeJson(this, value) }

    private fun writeJson(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean, is Int, is Long -> out.append(value)
            is Number -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                value.entries.forEachIndexed { index, (key, item) ->
                    if (index > 0) out.append(',')
                    writeJson(out, key.toString())
                    out.append(':')
                    writeJson(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    writeJson(out, item)
                }
                out.append(']')
            }
            else -> {
                out.append('"')
                value.toString().forEach { char ->
                    when {
                        char == '"' -> out.append("\\\"")
                        char == '\\' -> out.append("\\\\")
                        char == '\n' -> out.append("\\n")
                        char == '\r' -> out.append("\\r")
                        char == '\t' -> out.append("\\t")
                        char < ' ' -> out.append("\\u%04x".format(char.code))
                        else -> out.append(char)
                    }
                }
                out.append('"')
            }
        }
    }
}
