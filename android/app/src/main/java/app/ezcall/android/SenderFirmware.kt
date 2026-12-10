package app.ezcall.android

/** Sender workarounds scoped to the firmware on which each was investigated. */
internal enum class SenderFirmware(
    private vararg val devices: Pair<String, String>,
    val automaticNormalOnly: Boolean = false,
    val normalUplinkExtraFrames: Int = 0,
    val pauseDiscoveryForAudio: Boolean = true,
    private val pairCocDownlink: Boolean = true,
    private val keepNormalMic: Boolean = false,
    private val keepGuidedNormalMic: Boolean = false,
    val requestFasterPhy: Boolean = true,
    private val deferOtherPeerSyncDuringAudio: Boolean = false,
    val retryDiagnosticPing: Boolean = false,
    val checkPstnInterceptionInCall: Boolean = false,
    private val bulkIndicationGapMs: Long = 0,
    val compareCalibrationModesPerTransport: Boolean = false,
    val tryOtherCalibrationModeOnMissingUplink: Boolean = false
) {
    STANDARD,
    GALAXY_A05_NORMAL_AUDIO("SM-A055F" to "A055FXXUJDZJ1", automaticNormalOnly = true,
        normalUplinkExtraFrames = 3, keepNormalMic = true),
    // shortcut: validate call-start stability and CoC downlink cadence before extending these settings to another build.
    GALAXY_A17_CALL_DISCOVERY("SM-A175F" to "A175FXXU7DZJ7", "SM-A175F" to "A175FXXU7DZJ7_OXM7DZJ7",
        pauseDiscoveryForAudio = false, pairCocDownlink = false),
    // shortcut: keep the mic change in guided Normal until a real call confirms both directions.
    GALAXY_A57_NORMAL_TRIAL("SM-A576B" to "A576BXXU1AZC2", "SM-A576B" to "A576BXXU1AZC2_OJM1AZC2",
        keepGuidedNormalMic = true),
    // shortcut: reduce optional BLE activity on the reported panic build until Nothing validates a firmware fix.
    NOTHING_PHONE_2A_BLE("A142" to "2611121938", requestFasterPhy = false, deferOtherPeerSyncDuringAudio = true),
    GALAXY_S22_ULTRA_ROUND_TRIP("SM-S908E" to "S908EXXSEGZH4", retryDiagnosticPing = true),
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

    fun allowsBulkSync(audioActive: Boolean, audioPeer: Boolean) =
        !audioActive || !(audioPeer || deferOtherPeerSyncDuringAudio)

    fun bulkIndicationDelayMs(acknowledgedBytes: Int, fragmentCapacity: Int, audioActive: Boolean): Long {
        val crossedKilobyte = acknowledgedBytes >= 1_024 && acknowledgedBytes % 1_024 < fragmentCapacity
        return if (!audioActive && crossedKilobyte) bulkIndicationGapMs else 0L
    }

    fun allowsPairedDownlink(media: CallMedia) = pairCocDownlink || media != CallMedia.COC

    fun requestsBalancedLink(receiverRole: String?) =
        this == GALAXY_A17_CALL_DISCOVERY && receiverRole == "iphone_receiver"

    fun gattSendWatchdogDelayMs(timeoutMs: Long, receiverRole: String?) =
        timeoutMs + if (requestsBalancedLink(receiverRole)) 250L else 0L

    fun keepsHandsetMicState(redirect: Boolean, guidedTrial: Boolean) =
        !redirect && (keepNormalMic || (guidedTrial && keepGuidedNormalMic))

    companion object {
        fun profile(model: String, build: String): SenderFirmware {
            val device = model to build
            return entries.firstOrNull { device in it.devices } ?: STANDARD
        }
    }
}
