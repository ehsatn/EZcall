package app.ezcall.android

/** A user choice stays fixed. Automatic can try the other route once per call. */
internal data class CallAudioRoute(val callId: String, val normal: Boolean, val canSwitch: Boolean, val canRemember: Boolean,
                                   val useSystem: Boolean = false, val usingBackup: Boolean = false) {
    fun afterFailure(path: SimPath, primary: CallAudioCalibration.Route? = null,
                     backup: CallAudioCalibration.Route? = null): CallAudioRoute? {
        if (!usingBackup && !useSystem && primary != null && primary.normal == normal && primary.sim == path &&
            backup != null && backup != primary && backup.method == HandsetMethod.MUTE &&
            backup.media == primary.media && (backup.normal == normal || canSwitch)) {
            return copy(normal = backup.normal, canSwitch = canSwitch && normal == backup.normal,
                canRemember = false, usingBackup = true)
        }
        // Do not cycle back to the primary when the backup itself fails.
        val triedSystem = usingBackup && primary?.normal == normal && primary.sim == SimPath.SYSTEM
        if (path != SimPath.SYSTEM && !useSystem && !triedSystem) return copy(useSystem = true, usingBackup = false)
        return alternate()?.copy(usingBackup = false, useSystem = usingBackup || useSystem)
    }

    fun alternate(): CallAudioRoute? = if (canSwitch) copy(normal = !normal, canSwitch = false) else null

    fun handsetMethod(firmware: SenderFirmware, selected: CallAudioCalibration.Route?, media: CallMedia,
                      internet: Boolean, testing: Boolean): HandsetMethod {
        if (normal && !usingBackup && !useSystem && media != CallMedia.WIFI &&
            firmware.sharesBluetoothMinimum(selected, internet, testing))
            return HandsetMethod.LOW
        if (selected != null) return selected.methodFor(normal, media, internet)
        if (normal && !testing && !usingBackup && !useSystem && firmware.minimumVolumeByDefault &&
            (firmware != SenderFirmware.REDMI_OCEAN_AUDIO || (!internet && media == CallMedia.COC)))
            return HandsetMethod.LOW
        return HandsetMethod.DEFAULT
    }

    companion object {
        fun initial(callId: String, normalOnly: Boolean, model: String, build: String,
                    rememberedNormal: Boolean? = null, calibratedNormal: Boolean? = null,
                    manualNormal: Boolean? = null): CallAudioRoute {
            val firmware = SenderFirmware.profile(model, build)
            val lockedNormal = normalOnly || (manualNormal == null && firmware.automaticNormalOnly)
            val automatic = !lockedNormal && manualNormal == null
            val normal = when {
                lockedNormal -> true
                manualNormal != null -> manualNormal
                calibratedNormal != null -> calibratedNormal
                firmware.minimumVolumeByDefault -> true
                else -> rememberedNormal ?: true
            }
            return CallAudioRoute(callId, normal, canSwitch = automatic, canRemember = automatic && calibratedNormal == null)
        }
    }
}
