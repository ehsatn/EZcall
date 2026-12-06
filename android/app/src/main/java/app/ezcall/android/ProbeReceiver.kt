package app.ezcall.android

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Prints the device profile for test labs and support:
 * `adb shell am broadcast -a app.ezcall.android.PROBE -n app.ezcall.android/.ProbeReceiver`.
 * The manifest requires android.permission.DUMP, which ADB's shell user holds and ordinary apps can't get.
 */
class ProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DeviceProfile.PROBE_ACTION) return
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                val component = runCatching { CallAudio.Setup.diagnostics(app) }.getOrNull()
                val report = DeviceProfile.probe(app, component)
                report.chunked(3_000).forEach { Log.i(TAG, it) }
                pending.resultCode = Activity.RESULT_OK
                pending.resultData = report
            } finally {
                pending.finish()
            }
        }.start()
    }

    private companion object {
        const val TAG = "EzcallProbe"
    }
}
