package app.ezcall.android

import android.bluetooth.BluetoothStatusCodes

// BluetoothStatusCodes.ERROR_DEVICE_NOT_CONNECTED is hidden from the Android SDK.
internal const val GATT_SUBMIT_DEVICE_NOT_CONNECTED = 4

internal fun bleWriteRetryDelay(status: Int, legacy: Boolean, attempts: Int, retryDisconnected: Boolean = false): Long? {
    if (retryDisconnected && status == GATT_SUBMIT_DEVICE_NOT_CONNECTED && attempts in 0..2) {
        return 40L shl attempts
    }
    val rejected = status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY ||
        (legacy && status == BluetoothStatusCodes.ERROR_UNKNOWN)
    if (!rejected || attempts !in 0..7) return null
    return (40L shl attempts).coerceAtMost(320L)
}
