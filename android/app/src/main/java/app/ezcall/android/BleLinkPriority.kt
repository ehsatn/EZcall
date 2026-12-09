package app.ezcall.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Briefly attaches a GATT client to the existing LE link to request the platform's balanced parameters. */
@SuppressLint("MissingPermission")
internal class BleLinkPriority(context: Context, private val device: BluetoothDevice) {
    private val worker = HandlerThread("ezcall-ble-priority").apply { start() }
    private val handler = Handler(worker.looper)
    private val closed = AtomicBoolean()
    private var client: BluetoothGatt? = null
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (closed.get() || client !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                close()
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                val requested = runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
                    .getOrDefault(false)
                Log.i("EzcallRelay", "A17 balanced BLE link parameters requested=$requested")
                if (requested) handler.postDelayed(::close, APPLY_WINDOW_MS) else close()
            }
        }
    }

    init {
        handler.post {
            if (closed.get()) return@post
            val manager = context.getSystemService(BluetoothManager::class.java)
            client = runCatching {
                if (manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED) {
                    device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE,
                        BluetoothDevice.PHY_LE_1M_MASK, handler)
                } else null
            }.getOrNull()
            if (client == null) close()
            else handler.postDelayed(::close, MAX_CLIENT_LIFETIME_MS)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            handler.removeCallbacksAndMessages(null)
            runCatching { client?.close() }
            client = null
            worker.quitSafely()
        }
    }

    private companion object {
        const val APPLY_WINDOW_MS = 6_000L
        const val MAX_CLIENT_LIFETIME_MS = 15_000L
    }
}
