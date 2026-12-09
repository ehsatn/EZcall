package app.ezcall.android

/** Sender workarounds scoped to the firmware on which each was investigated. */
internal enum class SenderFirmware(
    private val model: String? = null,
    private vararg val builds: String,
    val automaticNormalOnly: Boolean = false,
    val normalUplinkExtraFrames: Int = 0,
    val pauseDiscoveryForAudio: Boolean = true,
    private val pairCocDownlink: Boolean = true,
    private val keepNormalMic: Boolean = false,
    private val keepGuidedNormalMic: Boolean = false
) {
    STANDARD,
    GALAXY_A05_NORMAL_AUDIO("SM-A055F", "A055FXXUJDZJ1", automaticNormalOnly = true,
        normalUplinkExtraFrames = 3, keepNormalMic = true),
    // shortcut: validate call-start stability and CoC downlink cadence before extending these settings to another build.
    GALAXY_A17_CALL_DISCOVERY("SM-A175F", "A175FXXU7DZJ7", "A175FXXU7DZJ7_OXM7DZJ7",
        pauseDiscoveryForAudio = false, pairCocDownlink = false),
    // shortcut: keep the mic change in guided Normal until a real call confirms both directions.
    GALAXY_A57_NORMAL_TRIAL("SM-A576B", "A576BXXU1AZC2", "A576BXXU1AZC2_OJM1AZC2", keepGuidedNormalMic = true);

    fun allowsPairedDownlink(media: CallMedia) = pairCocDownlink || media != CallMedia.COC

    fun keepsHandsetMicState(redirect: Boolean, guidedTrial: Boolean) =
        !redirect && (keepNormalMic || (guidedTrial && keepGuidedNormalMic))

    companion object {
        fun profile(model: String, build: String) =
            entries.firstOrNull { it.model == model && build in it.builds } ?: STANDARD
    }
}
