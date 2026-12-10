package app.ezcall.android

/** A user choice or guided trial stays fixed. Automatic can try the other route once per call. */
internal data class CallAudioRoute(val callId: String, val normal: Boolean, val canSwitch: Boolean, val canRemember: Boolean) {
    fun alternate(): CallAudioRoute? = if (canSwitch) copy(normal = !normal, canSwitch = false) else null

    companion object {
        fun initial(callId: String, normalOnly: Boolean, trial: RealCallAudioTest.Mode?, model: String, build: String,
                    rememberedNormal: Boolean? = null, calibratedNormal: Boolean? = null,
                    manualNormal: Boolean? = null): CallAudioRoute {
            val lockedNormal = normalOnly || (manualNormal == null && SenderFirmware.profile(model, build).automaticNormalOnly)
            val automatic = trial == null && !lockedNormal && manualNormal == null
            val normal = when {
                trial != null -> trial == RealCallAudioTest.Mode.NORMAL
                lockedNormal -> true
                else -> manualNormal ?: calibratedNormal ?: rememberedNormal ?: true
            }
            return CallAudioRoute(callId, normal, canSwitch = automatic, canRemember = automatic && calibratedNormal == null)
        }
    }
}
