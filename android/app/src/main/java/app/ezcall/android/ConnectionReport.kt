package app.ezcall.android

import android.content.Context
import org.json.JSONObject

internal object ConnectionReport {
    fun upload(context: Context, test: JSONObject?, receivers: List<JSONObject>): Boolean =
        uploadDiagnosticReport(DeviceProfile.cloudReport(context, test, receivers))
}
