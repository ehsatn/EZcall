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
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * What this phone offers the relay, gathered without a call or a paired receiver. The same report serves the
 * in-app support report and `adb shell am broadcast` on test devices. It holds no addresses, numbers, contacts,
 * messages or account names.
 */
internal object DeviceProfile {
    const val SCHEMA = 1
    const val PROBE_ACTION = "app.ezcall.android.PROBE"

    fun reportFileName(model: String, time: java.time.LocalDateTime = java.time.LocalDateTime.now()): String {
        val safeModel = model.replace(Regex("[^\\p{L}\\p{N}_+-]+"), "-").take(64).trim('-', '_', '+')
            .ifEmpty { "Android" }
        val stamp = time.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", java.util.Locale.ROOT))
        return "$safeModel-EZcall-$stamp.json"
    }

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
        !supportsPstnCallAudio(sdk) -> Verdict(Support.UNSUPPORTED, "SIM call audio needs a compatible Android version")
        legacyRecorderSdk(sdk) && method == null -> Verdict(Support.NEEDS_SETUP, "select a call audio setup method")
        android12Audio(sdk) && method == "ROOT" -> Verdict(Support.UNKNOWN, "test both telephony ports during a SIM call")
        legacyRecorderSdk(sdk) -> Verdict(Support.UNKNOWN, "test the call recorder and telephony output during a SIM call")
        sdk == 27 && method != "ROOT" -> Verdict(Support.NEEDS_SETUP, "Hanofer 5300 call audio requires root")
        method == null -> Verdict(Support.NEEDS_SETUP, "no call audio setup method")
        interceptable == null -> Verdict(Support.NEEDS_SETUP, "start call audio to check the firmware")
        interceptable == false -> Verdict(Support.UNKNOWN, "telephony audio unavailable at sample time, check during a SIM call")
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

    // Wireless pairing can be used for network features even when SIM audio is unavailable.
    // The upload schema accepts only the original setup states.
    internal fun audioSetupForReport(setup: Map<String, Any>, localFile: Boolean, sdk: Int): Map<String, Any> =
        if (localFile && !supportsPstnCallAudio(sdk)) setup + ("state" to "unsupported_android") else setup

    /** Profile, journal summary and recent events as one JSON object. [component] is the call audio component's text. */
    fun probe(context: Context, component: String?): String {
        val allEntries = ConnectionJournal.entries(context)
        val entries = allEntries.filter { it.code != ConnectionJournal.Code.AUDIO_EVIDENCE && it.code != ConnectionJournal.Code.AUDIO_CALIBRATION }
        val stats = ConnectionJournal.summarize(entries)
        return json(linkedMapOf(
            "schema" to SCHEMA,
            "collected_at" to System.currentTimeMillis(),
            "profile" to collect(context, component),
            "journal" to summary(stats),
            "recent_events" to entries.takeLast(40).map { ConnectionJournal.encode(it).replace('\t', ' ') },
            "call_audio_component" to component,
            "audio_setup" to audioSetupForReport(AudioSetupDiagnostics.collect(context, component), true, Build.VERSION.SDK_INT),
            "audio_tests" to ConnectionJournal.reportCalibration(allEntries),
            "audio_attempts" to ConnectionJournal.reportAudioAttempts(allEntries, allEntries.firstOrNull()?.at)
        ))
    }

    /** The cloud report uses diagnostic fields and event codes without raw log lines or local timestamps. */
    fun cloudReport(context: Context, test: JSONObject? = null, receiverReports: List<JSONObject> = emptyList(),
                    localFile: Boolean = false): Payload {
        val allEntries = ConnectionJournal.entries(context)
        // Disconnect events are local diagnostics only. The upload schema rejects unknown codes.
        val (ends, timeline) = allEntries.partition {
            it.code == ConnectionJournal.Code.CELLULAR_ENDED || it.code == ConnectionJournal.Code.RECEIVER_END_REQUEST
        }
        val entries = timeline.filter { it.code != ConnectionJournal.Code.AUDIO_EVIDENCE &&
            it.code != ConnectionJournal.Code.AUDIO_CALIBRATION && it.code != ConnectionJournal.Code.LIVE_TEST_ACTION }
        val component = runCatching { CallAudio.Setup.diagnostics(context) }.getOrNull()
        val relay = RelayState.current
        val receivers = runCatching { PairedReceivers(context).records() }.getOrNull()
        val journal = summary(ConnectionJournal.summarize(entries)) -
            listOf("since", "drop_reasons", "audio_failures")
        val since = allEntries.firstOrNull()?.at
        val events = ConnectionJournal.reportEvents(entries, since, localFile)
        val audio = ConnectionJournal.reportEvents(entries.filter { it.code in ConnectionJournal.audioCodes }, since, localFile)
        val report = linkedMapOf(
            "schema" to SCHEMA,
            "profile" to (collect(context, component, forUpload = true) + ("relay" to linkedMapOf(
                "running" to relay.running, "connected" to relay.connected,
                "waiting_for_bluetooth" to relay.waitingForBluetooth, "paired_receivers" to receivers?.size,
                "paused_receivers" to receivers?.count { it.paused },
                "nearby_permission" to RelayService.hasBluetoothPermissions(context)
            ))),
            "journal" to journal,
            "recent_events" to entries.takeLast(40).map { it.code.name },
            "event_details" to events,
            "audio_details" to audio
        )
        if (localFile && ends.isNotEmpty()) report["call_end_events"] = ConnectionJournal.reportEvents(ends.takeLast(6), since)
        report["audio_setup"] = audioSetupForReport(AudioSetupDiagnostics.collect(context, component), localFile, Build.VERSION.SDK_INT)
        AudioDiagnostics.component(component)?.let { report["audio_component"] = it }
        val actions = if (localFile) timeline.filter { it.code == ConnectionJournal.Code.LIVE_TEST_ACTION } else emptyList()
        if (actions.isNotEmpty()) report["live_test_actions"] = ConnectionJournal.reportEvents(actions.takeLast(20), since)
        val attempts = if (localFile && actions.isNotEmpty()) ConnectionJournal.reportAudioAttempts(allEntries, since, limit = 16)
            else if (localFile) ConnectionJournal.reportAudioAttempts(allEntries, since)
            else ConnectionJournal.reportAudioAttempts(allEntries, since).map(AudioDiagnostics::forUpload)
        if (attempts.isNotEmpty()) report["audio_attempts"] = attempts
        val probes = ConnectionJournal.reportCalibration(allEntries)
        if (probes.isNotEmpty()) report["audio_tests"] = probes
        test?.let { report["connection_test"] = boundedTest(it) }
        if (receiverReports.isNotEmpty()) {
            val latest = probes.lastOrNull()?.get("diagnostic_id") as? String
            report["receiver_reports"] = receiverReports.take(2).sortedByDescending { receiver ->
                val observed = receiver.optJSONArray("audio_probes")
                latest != null && observed != null && (0 until observed.length()).any {
                    observed.optJSONObject(it)?.optString("diagnostic_id") == latest
                }
            }.map(::boundedTest)
        }
        if (localFile && (actions.isNotEmpty() || attempts.any { "output_survey" in it })) {
            // A saved file need not discard early test methods to meet the cloud upload limit.
            val data = json(report).toByteArray(Charsets.UTF_8)
            return Payload(data, null) { data }
        }
        return payload(report, events, audio, attempts)
    }

    // Keep the same snapshot if an older server rejects the new allowlisted fields.
    class Payload(val current: ByteArray, val previous: (() -> ByteArray)?, val legacy: () -> ByteArray)

    internal fun payload(report: Map<String, Any?>, events: List<Map<String, Any>>, audio: List<Map<String, Any>>,
                         attempts: List<Map<String, Any>>): Payload {
        val setup = report["audio_setup"] as? Map<*, *>
        val extended = setup?.containsKey("last_shizuku_issue") == true || attempts.any { "stall" in it } ||
            events.any { "subscribed" in it || "hello" in it }
        fun previous(): ByteArray {
            val fields = report.toMutableMap()
            if (setup != null) fields["audio_setup"] = setup.filterKeys { it != "last_shizuku_issue" }
            val general = events.map { it - "subscribed" - "hello" }
            fields["event_details"] = general
            if (attempts.isNotEmpty()) fields["audio_attempts"] = attempts.map { it - "stall" }
            return encodeCloudReport(fields, general, audio)
        }
        return Payload(encodeCloudReport(report, events, audio), if (extended) ::previous else null) {
            legacyPayload(report, events, audio, attempts)
        }
    }

    private fun legacyPayload(report: Map<String, Any?>, events: List<Map<String, Any>>, audio: List<Map<String, Any>>,
                              attempts: List<Map<String, Any>>): ByteArray {
        fun oldEvents(items: List<Map<String, Any>>) = items.map {
            val base = it - "direct" - "media" - "coc_close" - "handover" - "subscribed" - "hello"
            if (base["selection"] == "manual_redirect") base - "selection" else base
        }
        val old = report.toMutableMap()
        old.remove("audio_setup")
        val general = oldEvents(events)
        val timeline = oldEvents(audio)
        old["event_details"] = general
        old["audio_details"] = timeline
        if (attempts.isNotEmpty()) old["audio_attempts"] = attempts.map { it - AudioDiagnostics.extendedFields }
        return encodeCloudReport(old, general, timeline)
    }

    private val invalidBuildChar = Regex("[^A-Za-z0-9 _.,:/()+-]")
    internal fun buildLabel(value: String) = value.replace(invalidBuildChar, "_").trim().take(64).ifEmpty { "unknown" }

    private fun boundedTest(test: JSONObject): JSONObject {
        val copy = JSONObject(test.toString())
        val info = copy.optJSONObject("test") ?: return copy
        for (key in listOf("model", "os", "app", "app_build", "firmware")) {
            (info.opt(key) as? String)?.let { info.put(key, buildLabel(it)) }
        }
        return copy
    }

    internal fun encodeCloudReport(report: Map<String, Any?>, events: List<Map<String, Any>>,
                                   audio: List<Map<String, Any>>): ByteArray {
        fun encode(fields: Map<String, Any?>) = json(fields).toByteArray(Charsets.UTF_8)
        val body = encode(report)
        if (body.size <= 16 * 1024) return body
        // Audio has its own timeline. Drop the copies from the general timeline first.
        val fields = report.toMutableMap()
        val general = events.filterNot { it["code"] in ConnectionJournal.audioCodeNames }
        fields["event_details"] = general
        var reduced = encode(fields)
        for ((key, timeline) in listOf("event_details" to general, "audio_details" to audio)) {
            var count = timeline.size
            val minimum = if (key == "audio_details") minOf(count, 6) else 0
            while (count > minimum && reduced.size > 16 * 1024) {
                count = maxOf(minimum, count / 2)
                fields[key] = timeline.takeLast(count)
                reduced = encode(fields)
            }
        }
        // Keep the latest attempt and the matching receiver even for large bundled reports.
        fun trim(key: String, keep: Int, newest: Boolean = true) {
            val items = fields[key] as? List<*> ?: return
            var count = items.size
            while (count > keep && reduced.size > 16 * 1024) {
                count--
                fields[key] = if (newest) items.takeLast(count) else items.take(count)
                reduced = encode(fields)
            }
        }
        trim("receiver_reports", 1, newest = false)
        trim("audio_attempts", 1)
        trim("audio_tests", 1)
        trim("recent_events", 0)
        trim("audio_details", 1)
        for (key in listOf("connection_test", "receiver_reports")) {
            if (reduced.size > 16 * 1024 && fields.remove(key) != null) reduced = encode(fields)
        }
        return reduced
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
    fun collect(context: Context, component: String?, forUpload: Boolean = false): Map<String, Any?> {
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
        val normalModeOnly = runCatching { CallAudio.Setup.normalCallMode(context) }.getOrNull()
        val rememberedRoute = UplinkHealth.lastAutomaticRouteIsNormal(context)
        val peer = runCatching { PairedReceivers(context).records().singleOrNull { !it.paused }?.id }.getOrNull()
        val manual = peer?.let { UplinkHealth.overrides(context, it).mode }
        val next = CallAudioRoute.initial("report",
            !supportsHandsetAudioIsolation() || (normalModeOnly == true && manual == null),
            Build.MODEL, Build.VERSION.INCREMENTAL, UplinkHealth.preferredAutomaticRouteIsNormal(context, peer),
            peer?.let { UplinkHealth.calibration(context, it)?.normal }, manual?.let { it == CallAudioMode.NORMAL })

        return linkedMapOf<String, Any?>(
            "device" to linkedMapOf(
                "manufacturer" to Build.MANUFACTURER, "brand" to Build.BRAND, "model" to Build.MODEL,
                "device" to Build.DEVICE, "incremental" to Build.VERSION.INCREMENTAL,
                "sdk" to Build.VERSION.SDK_INT, "release" to Build.VERSION.RELEASE,
                "security_patch" to Build.VERSION.SECURITY_PATCH,
                "soc" to if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
            ).apply { if (!forUpload) put("fingerprint", Build.FINGERPRINT) }
                .mapValues { (_, v) -> if (forUpload && v is String) buildLabel(v) else v },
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
                "normal_mode_only" to normalModeOnly,
                "root_available" to runCatching { CallAudio.Setup.offersRoot() }.getOrNull(),
                "shizuku_running" to runCatching { Shizuku.pingBinder() }.getOrNull(),
                "shizuku_supported" to runCatching { Shizuku.pingBinder() && ShizukuAudioLauncher.supported() }.getOrNull(),
                "shizuku_authorized" to ShizukuAudioLauncher.authorized(),
                "interceptable" to intercept,
                "remembered_route" to when (rememberedRoute) {
                    true -> "normal"; false -> "redirect"; null -> null
                },
                "next_route" to if (next.normal) "normal" else "redirect",
                "uplink_confirmed_normal" to UplinkHealth.confirmed(context, redirect = false),
                "uplink_confirmed_redirect" to UplinkHealth.confirmed(context, redirect = true)
            ),
            "power" to linkedMapOf(
                "ignoring_battery_optimizations" to ignoring, "background_restricted" to restricted,
                "standby_bucket" to bucket, "power_save" to runCatching { power.isPowerSaveMode }.getOrNull(),
                "device_idle" to runCatching { power.isDeviceIdleMode }.getOrNull(),
                "notifications_enabled" to notifications, "xiaomi_family" to xiaomi
            ),
            "network" to linkedMapOf("wifi" to wifiConnected(context))
        ).apply {
            if (!forUpload) {
                put("firmware_profile", SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL).name.lowercase())
                put("permissions", info?.let { permissions(pm, it) })
                put("recent_exits", recentExits(context, activity))
                put("verdict", linkedMapOf(
                    "relay" to relaySupport(adapter != null, bluetoothOn, peripheral).toString(),
                    "call_audio" to callAudioSupport(Build.VERSION.SDK_INT, telephony, method, intercept).toString(),
                    "background_risks" to backgroundRisks(ignoring, restricted, bucket, xiaomi, notifications)
                ))
            }
        }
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
            is JSONObject -> out.append(value.toString())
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
