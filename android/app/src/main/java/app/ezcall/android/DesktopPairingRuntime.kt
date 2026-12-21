package app.ezcall.android

import android.content.Context
import android.os.Handler
import android.os.Looper

/** Process-local holder for the retained pairing coordinator. */
internal object DesktopPairingRuntime {
    @Volatile
    private var instance: DesktopPairingCoordinator? = null

    fun coordinator(context: Context): DesktopPairingCoordinator {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: DesktopPairingCoordinator(
                store = DesktopPairingStore(context.applicationContext),
                post = { runnable -> Handler(Looper.getMainLooper()).post(runnable) }
            ).also { instance = it }
        }
    }

    internal fun resetForTest() {
        synchronized(this) {
            instance?.shutdown()
            instance = null
        }
    }
}
