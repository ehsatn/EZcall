package app.ezcall.android

/** Sender workarounds scoped to the firmware on which each was investigated. */
internal enum class SenderFirmware(
    private vararg val devices: Pair<String, String>,
    val initialIphoneLinkDelayMs: Long = AdaptiveLinkTiming.DEFAULT_MS,
    val automaticNormalOnly: Boolean = false,
    val normalUplinkExtraFrames: Int = 0,
    val normalBurstFrames: Int = 0,
    val pauseDiscoveryForAudio: Boolean = true,
    private val pairCocDownlink: Boolean = true,
    private val keepNormalMic: Boolean = false,
    private val requestFasterPhy: Boolean = true,
    private val deferOtherPeerSyncDuringAudio: Boolean = false,
    val retryDiagnosticPing: Boolean = false,
    val checkPstnInterceptionInCall: Boolean = false,
    private val bulkIndicationGapMs: Long = 0,
    val compareCalibrationModesPerTransport: Boolean = false,
    val tryOtherCalibrationModeOnMissingUplink: Boolean = false,
    val prioritizeTx: Boolean = false,
    val deferRedirect: Boolean = false
) {
    STANDARD,
    GALAXY_A05_NORMAL_AUDIO("SM-A055F" to "A055FXXUJDZJ1", automaticNormalOnly = true,
        normalUplinkExtraFrames = 3, keepNormalMic = true),
    // DZL1 showed burst losses and a CoC write timeout. Keep full handset isolation
    // while comparing modem outputs against the unconfirmed 48 kHz system uplink.
    GALAXY_A05_DZL1_AUDIO("SM-A055F" to "A055FXXSKDZL1", automaticNormalOnly = true,
        normalUplinkExtraFrames = 3, pairCocDownlink = false),
    // shortcut: validate call-start stability and CoC downlink cadence before extending these settings to another build.
    GALAXY_A17_CALL_DISCOVERY("SM-A175F" to "A175FXXU7DZJ7", "SM-A175F" to "A175FXXU7DZJ7_OXM7DZJ7",
        // Start early on builds with observed losses 1–1.5 s after authentication.
        initialIphoneLinkDelayMs = AdaptiveLinkTiming.FAST_MS, pairCocDownlink = false),
    // shortcut: reduce optional BLE activity on the reported panic build until Nothing validates a firmware fix.
    NOTHING_PHONE_2A_BLE("A142" to "2611121938", requestFasterPhy = false, deferOtherPeerSyncDuringAudio = true),
    NOTHING_PHONE_2A_CALIBRATION("A142" to "2612031127", requestFasterPhy = false,
        deferOtherPeerSyncDuringAudio = true, bulkIndicationGapMs = 15),
    GALAXY_S22_ULTRA_ROUND_TRIP("SM-S908E" to "S908EXXSEGZH4", retryDiagnosticPing = true,
        tryOtherCalibrationModeOnMissingUplink = true),
    GALAXY_S22_ULTRA_SILENT_UPLINK("SM-S908E" to "S908EXXSEGZK5", prioritizeTx = true),
    XIAOMI_MI_10T_PRO_AUDIO("M2007J3SG" to "5b283f610a", prioritizeTx = true,
        compareCalibrationModesPerTransport = true),
    // Normal capture reached the iPhone. Redirect stalled or produced little audio on this build.
    GALAXY_A52S_AUDIO("SM-A528B" to "A528BXXSBGYI3", prioritizeTx = true, deferRedirect = true),
    GALAXY_A73_AUDIO("SM-A736B" to "A736BXXSCGZL5", prioritizeTx = true, deferRedirect = true),
    // Keep CoC packets small enough for a negotiated live switch to GATT.
    GALAXY_A14_AUDIO("SM-A145P" to "A145PXXSFDZK1", prioritizeTx = true, pairCocDownlink = false),
    // The A71 accepted 48 kHz writes on all transports, but the caller heard no prompt.
    GALAXY_A71_AUDIO("SM-A715F" to "A715FXXSBDXB1", pairCocDownlink = false),
    // Short reconnects and bursty return audio on the otherwise verified normal CoC path.
    GALAXY_A25_AUDIO("SM-A256E" to "A256EXXSEFZK5",
        initialIphoneLinkDelayMs = AdaptiveLinkTiming.FAST_MS, normalUplinkExtraFrames = 3),
    // Both CoC and Wi-Fi overflowed on normal calls. Leave startup buffering unchanged.
    GALAXY_A54_AUDIO("SM-A546E" to "A546EXXSPGZL1", normalBurstFrames = 3),
    GALAXY_A52_AUDIO("SM-A526B" to "A526BXXSCGYC1", prioritizeTx = true, deferRedirect = true),
    GALAXY_A30S_RECORDER("SM-A307FN" to "A307FNXXS4CWH1"),
    REDMI_9S_RECORDER("Redmi Note 9S" to "V14.0.3.0.SJWMIXM"),
    EDGE_40_NEO_AUDIO("motorola edge 40 neo" to "4aaeba-0525d"),
    REDMI_14S_AUDIO("2502FRA65G" to "OS4.0.1.0.XFOMIXM"),
    REDMI_11S_AUDIO("2201117SY" to "V816.0.9.0.TKEMIXM"),
    POCO_X6_AUDIO("2311DRK48G" to "OS3.0.9.0.WNLMIXM"),
    REALME_3636_AUDIO("RMX3636" to "T.R4T2.230da25-42be"),
    MOTO_Z2_AUDIO("Moto Z (2)" to "10b08cba49"),
    OPPO_A77_AUDIO("CPH2339" to "S.270b831-12af1"),
    HONOR_RMO_AUDIO("RMO-NX1" to "7.1.0.337C185E7R2P4", normalBurstFrames = 3),
    GALAXY_A31_RECORDER("SM-A315F" to "A315FXXS5DXB1"),
    REDMI_OCEAN_AUDIO("2303CRA44A" to "OS2.0.215.0.VHZMIXM", normalBurstFrames = 3),
    NOKIA_61_PL2_AUDIO("Nokia 6.1" to "bb9b385075"),
    SAMSUNG_PSTN_INTERCEPTION_CHECK(
        "SM-A217F" to "8566166a23", "SM-A325F" to "A325FXXSCDYB2", "SM-A515F" to "A515FXXU8HWI1",
        "SM-A037F" to "A037FXXS8CYE2", "SM-A042F" to "A042FXXSIEZK6", "SM-N770F" to "N770FXXS9HXA3",
        "SM-G988B" to "2df3ec3e8a", "SM-S926B" to "S926BXXS8BYG1",
        "SM-A045F" to "A045FXXS4CWK2", "SM-A127F" to "A127FXXU7CVL2", "SM-A515F" to "1786976434",
        checkPstnInterceptionInCall = true),
    // shortcut: validate the idle bulk pacing against callback timeouts on the affected build before broadening it.
    REDMI_14C_GATT_PACING("2409BRN2CY" to "OS3.0.307.0.WGTMIXM", bulkIndicationGapMs = 15),
    REDMI_NOTE_9_PRO_CALIBRATION("Redmi Note 9 Pro" to "1796278719", compareCalibrationModesPerTransport = true),
    UNISOC_UPLINK_STALL_CALIBRATION(
        "25028RN03A" to "A15.0.33.0.VGWMIXM", "25028PC03G" to "A15.0.33.0.VGWMIXM",
        compareCalibrationModesPerTransport = true),
    UPLINK_CALIBRATION(
        "SM-S918B" to "S918BXXUAGZIF", "SM-A566B" to "A566BXXSFDZK1", "SM-A736B" to "A736BXXSCGZH1",
        "SM-F926B" to "F926BXXSJJZH3", "23129RAA4G" to "OS2.0.213.0.VNGMIXM",
        tryOtherCalibrationModeOnMissingUplink = true);

    // Both guided CoC offers lost the link before receiver readiness. Ordinary CoC calls started.
    fun calibrationMedia(preference: CallMediaPreference, paths: List<CallMedia>, guided: Boolean): CallMedia? {
        if (this == EDGE_40_NEO_AUDIO && preference == CallMediaPreference.HYBRID &&
            CallMedia.GATT in paths) return CallMedia.GATT
        if (this == NOTHING_PHONE_2A_CALIBRATION && guided && preference == CallMediaPreference.HYBRID &&
            CallMedia.GATT in paths) return CallMedia.GATT
        return preference.select(CallMedia.COC in paths, CallMedia.GATT in paths, CallMedia.WIFI in paths)
    }

    fun retryRecorderPort(sdk: Int) = (this == GALAXY_A31_RECORDER && sdk == 31) ||
        (this == GALAXY_A30S_RECORDER && sdk == 30)

    // Avoid a second recorder competing for call capture on these two builds.
    fun skipPassiveMonitor(calibration: Boolean) = !calibration &&
        (this == POCO_X6_AUDIO || this == REALME_3636_AUDIO)

    fun pinLegacyInput(sdk: Int) = this == REDMI_9S_RECORDER && sdk == 31

    val supportsLiveTest get() = this == REDMI_14S_AUDIO || this == REDMI_11S_AUDIO ||
        this == NOTHING_PHONE_2A_CALIBRATION || this == NOTHING_PHONE_2A_BLE ||
        this == GALAXY_A73_AUDIO || this == GALAXY_A14_AUDIO || this == XIAOMI_MI_10T_PRO_AUDIO ||
        this == REDMI_OCEAN_AUDIO || this == GALAXY_A71_AUDIO || this == NOKIA_61_PL2_AUDIO ||
        this == GALAXY_A05_DZL1_AUDIO || this == GALAXY_A54_AUDIO || this == GALAXY_A52_AUDIO ||
        this == GALAXY_A52S_AUDIO || this == MOTO_Z2_AUDIO || this == OPPO_A77_AUDIO || this == HONOR_RMO_AUDIO

    fun calibrationPaths(preference: CallMediaPreference, paths: List<CallMedia>, live: Boolean, guided: Boolean): List<CallMedia> {
        val ordered = (listOfNotNull(calibrationMedia(preference, paths, live || guided)) + paths).distinct()
        // Keep the limited test window for Bluetooth when the LAN offer never reached readiness.
        val bluetoothTest = (this == NOTHING_PHONE_2A_CALIBRATION || this == REDMI_OCEAN_AUDIO) && (live || guided)
        return if (bluetoothTest && preference == CallMediaPreference.HYBRID && paths.any { it != CallMedia.WIFI })
            ordered - CallMedia.WIFI else ordered
    }

    val minimumVolumeByDefault get() = this == NOTHING_PHONE_2A_CALIBRATION || this == REDMI_OCEAN_AUDIO

    fun defaultMedia(saved: CallMediaPreference?, calibrated: Boolean) =
        saved ?: if (this == REDMI_OCEAN_AUDIO && !calibrated) CallMediaPreference.COC else CallMediaPreference.HYBRID

    // Keep a second AudioRecord out of the first seconds of this handset's ordinary LOW calls.
    fun deferMonitor(calibration: Boolean, redirect: Boolean, sim: SimPath, method: HandsetMethod) =
        this == REDMI_OCEAN_AUDIO && !calibration && !redirect && sim == SimPath.SYSTEM && method == HandsetMethod.LOW

    // Both Bluetooth carriers produced downlink signal with LOW on A14 DZK1.
    // After reconnect GATT can be ready before the saved CoC socket.
    fun sharesBluetoothMinimum(saved: CallAudioCalibration.Route?, internet: Boolean, testing: Boolean) =
        this == GALAXY_A14_AUDIO && !internet && !testing && saved != null && saved.normal && !saved.internet &&
            saved.media != CallMedia.WIFI && saved.sim == SimPath.SYSTEM && saved.method == HandsetMethod.LOW

    val supportsLiveMicTrial get() = this == NOTHING_PHONE_2A_CALIBRATION || this == XIAOMI_MI_10T_PRO_AUDIO ||
        this == NOKIA_61_PL2_AUDIO
    val supportsLiveMinimumVolume get() = this == NOTHING_PHONE_2A_CALIBRATION || this == GALAXY_A14_AUDIO ||
        this == REDMI_OCEAN_AUDIO

    // Only tested Android 13 profiles may try a pinned output with full mute.
    // Keep the system recorder and normal call mode on both paths.
    fun supportsAndroid13Tx(sdk: Int) = (this == GALAXY_A71_AUDIO || this == HONOR_RMO_AUDIO ||
        this == REDMI_11S_AUDIO) && sdk == 33

    fun supportsAndroid15Tx(sdk: Int) = sdk == 35 &&
        (this == NOKIA_61_PL2_AUDIO || this == GALAXY_A05_DZL1_AUDIO || this == MOTO_Z2_AUDIO)

    fun supportsRateTrials(sdk: Int) = supportsAndroid15Tx(sdk) || (sdk == 34 && this == OPPO_A77_AUDIO)

    fun supportsPath(sim: SimPath, sdk: Int): Boolean = when (sim) {
        SimPath.TX_48 -> supportsAndroid13Tx(sdk) || supportsRateTrials(sdk)
        SimPath.TX_8 -> supportsAndroid13Tx(sdk) || supportsPath(SimPath.TX_16, sdk)
        SimPath.TX_16 -> (this == REDMI_OCEAN_AUDIO && sdk >= 34) || supportsRateTrials(sdk)
        SimPath.CALL_RX -> (this == REDMI_14S_AUDIO || this == NOTHING_PHONE_2A_CALIBRATION || this == GALAXY_A14_AUDIO ||
            this == REDMI_OCEAN_AUDIO) && sdk >= 34
        else -> true
    }

    // Both 48 and 16 kHz system writes completed silently on DXB1.
    fun systemUplinkRates(sim: SimPath) = when {
        // The system track accepted 48 kHz on this ROM but the far end heard silence.
        this == MOTO_Z2_AUDIO && sim == SimPath.SYSTEM -> listOf(16_000, 8_000, 48_000)
        this == GALAXY_A71_AUDIO && sim == SimPath.SYSTEM -> listOf(8_000, 16_000, 48_000)
        (this == XIAOMI_MI_10T_PRO_AUDIO || this == NOTHING_PHONE_2A_CALIBRATION) && sim == SimPath.RX ->
            TelephonyPcm.portRates(null)
        else -> TelephonyPcm.rates
    }

    fun allowsBulkSync(audioActive: Boolean, audioPeer: Boolean) =
        !audioActive || !(audioPeer || deferOtherPeerSyncDuringAudio)

    fun bulkIndicationDelayMs(acknowledgedBytes: Int, fragmentCapacity: Int, audioActive: Boolean): Long {
        val crossedKilobyte = acknowledgedBytes >= 1_024 && acknowledgedBytes % 1_024 < fragmentCapacity
        return if (!audioActive && crossedKilobyte) bulkIndicationGapMs else 0L
    }

    fun allowsPairedDownlink(media: CallMedia) = pairCocDownlink || media != CallMedia.COC

    // The iPhone moves the link to 2M itself about 0.4 s after connecting, so a request from Android is redundant.
    fun requestsFasterPhy(receiverRole: String?) = requestFasterPhy && receiverRole != "iphone_receiver"

    fun keepsHandsetMicState(redirect: Boolean) = !redirect && keepNormalMic

    companion object {
        fun profile(model: String, build: String): SenderFirmware {
            val device = model to build
            return entries.firstOrNull { device in it.devices } ?: STANDARD
        }
    }
}
