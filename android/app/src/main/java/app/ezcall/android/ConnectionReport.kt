package app.ezcall.android

import android.content.Context
import org.json.JSONObject

internal object ConnectionReport {
    fun upload(context: Context, test: JSONObject?, receivers: List<JSONObject>): Boolean {
        val payload = DeviceProfile.cloudReport(context, test, receivers)
        return uploadDiagnosticReport(context, payload.current, payload.legacy, payload.previous)
    }
}
