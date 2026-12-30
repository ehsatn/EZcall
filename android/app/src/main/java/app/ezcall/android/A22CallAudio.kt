package app.ezcall.android

import android.content.Context
import android.os.Build

/** The A226B reports a modem input but no TX even while answering a SIM call. */
internal object A22CallAudio {
    fun matches(sdk: Int, model: String?, build: String?) =
        sdk == 33 && model == "SM-A226B" && build == "A226BXXSBDZC3"

    fun device() = matches(Build.VERSION.SDK_INT, Build.MODEL, Build.VERSION.INCREMENTAL)

    fun selected(context: Context) = device() && CallAudio.Setup.method(context) == CallAudio.Setup.Method.SHIZUKU

    // The setup method is checked by the app. Check the actual helper identity independently.
    fun allows(uid: Int, path: SimPath, normal: Boolean, isolated: Boolean, method: HandsetMethod,
               micTrial: Boolean) = uid == 2000 && normal && isolated && method == HandsetMethod.MUTE &&
        !micTrial && (path == SimPath.RX || path == SimPath.CALL_RX)
}
