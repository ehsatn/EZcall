package app.ezcall.android

import android.content.Context
import android.os.Build

/** These Samsung builds reported modem input without a usable output during a SIM call. */
internal object A22CallAudio {
    fun matches(sdk: Int, model: String?, build: String?) =
        (sdk == 33 && model == "SM-A013G" && build == "eng.hyper.20221229.021052") ||
            (sdk == 33 && model == "SM-A226B" && build == "A226BXXSBDZC3") ||
            (sdk == 34 && model == "SM-N950F" && build == "eng.ivanme.20240619.135600") ||
            (sdk == 34 && model == "SM-A045F" && build == "A045FXXSGEZH2")

    fun device() = matches(Build.VERSION.SDK_INT, Build.MODEL, Build.VERSION.INCREMENTAL)

    fun shellDevice() = device() || A32CallAudio.device()

    fun selected(context: Context) = when (CallAudio.Setup.method(context)) {
        CallAudio.Setup.Method.SHIZUKU -> device()
        CallAudio.Setup.Method.WIRELESS -> wireless(Build.VERSION.SDK_INT, Build.MODEL, Build.VERSION.INCREMENTAL)
        else -> false
    }

    fun wireless(sdk: Int, model: String?, build: String?) = A32CallAudio.matches(sdk, model, build) ||
        (matches(sdk, model, build) && (model == "SM-A013G" || model == "SM-A045F"))

    // The existing isolated system redirect request has its own wire representation.
    // Do not enable Android 13 redirect generally, or relax the normal-only port trials.
    fun allowsRedirect(uid: Int, path: SimPath, redirect: Boolean, isolated: Boolean,
                       method: HandsetMethod, micTrial: Boolean) =
        uid == 2000 && path == SimPath.SYSTEM && redirect && isolated && method == HandsetMethod.MUTE && !micTrial

    // The setup method is checked by the app. Check the actual helper identity independently.
    fun allows(uid: Int, path: SimPath, normal: Boolean, isolated: Boolean, method: HandsetMethod,
               micTrial: Boolean) = uid == 2000 && normal && isolated && method == HandsetMethod.MUTE &&
        !micTrial && (path == SimPath.RX || path == SimPath.CALL_RX)
}
