package app.ezcall.android

import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread

/**
 * One background job that outlives the Activity that started it. A recreated Activity sees that the job is still
 * running and receives its result, and a second start is refused while the first one runs. Use from the main thread.
 */
internal class SenderTask<T>(private val name: String, private val post: (Runnable) -> Unit = ::postToMain) {
    var running = false
        private set
    private var outcome: Result<T>? = null

    fun start(work: () -> T): Boolean {
        if (running) return false
        running = true
        outcome = null
        thread(name = "ezcall-$name", isDaemon = true) {
            val result = runCatching(work)
            post(Runnable { finish(result) })
        }
        return true
    }

    internal fun finish(result: Result<T>) {
        running = false
        outcome = result
        SenderTasks.changed()
    }

    /** Returns the unhandled result once, so it is shown by exactly one Activity instance. */
    fun takeOutcome(): Result<T>? = outcome.also { outcome = null }

    private companion object {
        private val main by lazy { Handler(Looper.getMainLooper()) }
        fun postToMain(task: Runnable) {
            main.post(task)
        }
    }
}

internal object SenderTasks {
    data class AudioSetupRun(val method: CallAudio.Setup.Method, val connectPort: Int?, val usb: Boolean) {
        @Volatile var rootGranted = false
        var canceled = false
    }

    val listeners = mutableSetOf<() -> Unit>()
    val audioSetup = SenderTask<CallAudio.Status>("audio-setup")
    var audioSetupRun: AudioSetupRun? = null
    val smsDeletion = SenderTask<SmsDeleteGrant>("sms-delete-access")
    val smsRead = SenderTask<SmsDeleteGrant>("sms-read-access")
    enum class ReportResult { SENT, SENDER_ONLY, SAVED, SAVE_FAILED, SEND_FAILED }
    val connectionReport = SenderTask<ReportResult>("connection-report")

    fun changed() {
        listeners.toList().forEach { it() }
    }
}
