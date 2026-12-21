package app.ezcall.receiver

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/** Runs vault reads and writes for components that work without [ReceiverService] off the main thread. */
internal object ReceiverDiskIo {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ezcall-receiver-vault").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    internal data class VaultRead(val data: ReceiverData, val writable: Boolean)

    fun execute(task: () -> Unit) = executor.execute(task)

    fun onMain(task: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) task() else main.post(task)
    }

    /** Loads the saved relay data in the background and delivers it on the main thread, or null on failure. */
    fun load(context: Context, done: (ReceiverData?) -> Unit) =
        loadWithStatus(context, done = { done(it?.data) })

    /** Reads the vault or device contacts and reports whether an existing vault can still be written. */
    fun loadWithStatus(context: Context, paired: Boolean = true, removeScratch: Boolean = false,
                       done: (VaultRead?) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val result = runCatching {
                if (!paired) {
                    VaultRead(ReceiverData(deviceContacts = DeviceContactsStore(app).loadOrEmpty()), true)
                } else {
                    val vault = ReceiverVault(app)
                    VaultRead(vault.load(removeScratch), vault.writable)
                }
            }.getOrNull()
            main.post { done(result) }
        }
    }
}
