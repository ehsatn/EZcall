package app.ezcall.android

/** A user choice or guided trial stays fixed. Automatic can try the other route once per call. */
internal data class CallAudioRoute(val callId: String, val normal: Boolean, val canSwitch: Boolean, val canRemember: Boolean) {
    fun alternate(): CallAudioRoute? = if (canSwitch) copy(normal = !normal, canSwitch = false) else null

    companion object {
        // shortcut: restrict the Normal workaround to the confirmed firmware until more builds are tested.
        fun prefersNormal(model: String, build: String) = model == "SM-A055F" && build == "A055FXXUJDZJ1"

        // shortcut: test the reported firmware without changing regular calls until a real call confirms the result.
        fun keepsHandsetMicState(model: String, build: String, redirect: Boolean, guidedTrial: Boolean) =
            !redirect && (prefersNormal(model, build) ||
                (guidedTrial && model == "SM-A576B" && build == "A576BXXU1AZC2_OJM1AZC2"))

        fun initial(callId: String, normalOnly: Boolean, trial: RealCallAudioTest.Mode?, model: String, build: String,
                    rememberedNormal: Boolean? = null): CallAudioRoute {
            val automatic = trial == null && !normalOnly && !prefersNormal(model, build)
            val normal = when {
                trial != null -> trial == RealCallAudioTest.Mode.NORMAL
                automatic -> rememberedNormal ?: true
                else -> true
            }
            return CallAudioRoute(callId, normal, canSwitch = automatic, canRemember = automatic)
        }
    }
}
