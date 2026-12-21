package app.ezcall.android

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.muntashirakon.adb.LocalPairingConnection
import io.github.muntashirakon.adb.LocalPairingSocket
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import app.ezcall.shared.R as SharedR

@SuppressLint("MissingPermission")
class WirelessPairing : BroadcastReceiver() {
    override fun onReceive(receivedContext: Context, intent: Intent) {
        val context = receivedContext.applicationContext
        val expiresAt = intent.getLongExtra(EXPIRY, 0)
        if (expiresAt <= SystemClock.elapsedRealtime()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            context.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            showPrompt(context, expiresAt, context.ezcallContext().getString(R.string.s_wireless_leave_open))
            return
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        val input = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)
        val entry = parse(input)
        if (entry == null) {
            showPrompt(context, expiresAt, context.ezcallContext().getString(R.string.s_wireless_six_digits))
            return
        }
        if (pairingAttempt != null) {
            showPrompt(context, expiresAt, context.ezcallContext().getString(R.string.s_wireless_pairing))
            return
        }

        notifications.notify(NOTICE_ID, notification(context, context.ezcallContext().getString(R.string.s_wireless_pairing)).build())
        val result = goAsync()
        val now = SystemClock.elapsedRealtime()
        val deadline = minOf(expiresAt, now + ATTEMPT_TIMEOUT_MS)
        val attempt = PairingAttempt(deadline, result::finish)
        pairingAttempt = attempt
        val timeout = Runnable {
            finishAttempt(attempt) {
                showPrompt(context, expiresAt, context.ezcallContext().getString(R.string.s_wireless_failed))
            }
        }
        mainHandler.postAtTime(timeout, attempt, SystemClock.uptimeMillis() + deadline - now)
        attempt.worker = pairingWorker.submit {
            val (code, suppliedPort) = entry
            val port = if (attempt.isLive(SystemClock.elapsedRealtime())) {
                suppliedPort ?: runCatching { findPort(context) }.getOrNull()
            } else null
            val message = when {
                !attempt.isLive(SystemClock.elapsedRealtime()) -> R.string.s_wireless_failed
                port == null -> R.string.s_wireless_window
                tryPair(code, port, attempt) -> R.string.s_wireless_success
                else -> R.string.s_wireless_failed
            }
            mainHandler.post {
                val inTime = attempt.isLive(SystemClock.elapsedRealtime())
                finishAttempt(attempt) {
                    if (inTime && message == R.string.s_wireless_success) {
                        preferences(context).edit().putBoolean("paired", true).apply()
                        notifications.notify(NOTICE_ID, notification(context,
                            context.ezcallContext().getString(message)).setAutoCancel(true).build())
                    } else {
                        val notice = if (inTime) message else R.string.s_wireless_failed
                        showPrompt(context, expiresAt, context.ezcallContext().getString(notice))
                    }
                }
            }
        }
    }

    private fun findPort(context: Context): Int? =
        LocalAdb.findPort(context, LocalAdb.TLS_PAIRING, 3_000)

    private fun pair(code: String, port: Int, attempt: PairingAttempt): Boolean {
        val key = LocalAdb.key()
        val remaining = attempt.remaining(SystemClock.elapsedRealtime())
        if (remaining == 0) return false
        val password = code.toByteArray(Charsets.US_ASCII)
        try {
            LocalPairingConnection(attempt.socket, port, remaining, password, key.privateKey, key.certificate, "ezcall").use {
                it.start()
            }
        } finally {
            password.fill(0)
        }
        return true
    }

    private fun tryPair(code: String, port: Int, attempt: PairingAttempt): Boolean = runCatching { pair(code, port, attempt) }
        .onFailure { error ->
            Log.w("XcallPairing", generateSequence(error) { it.cause }.take(4)
                .joinToString(" caused by ") { it.javaClass.simpleName })
        }.getOrDefault(false)

    internal class PairingAttempt(private val deadline: Long, private val finishBroadcast: () -> Unit) {
        @Volatile private var finished = false
        val socket = LocalPairingSocket()
        var worker: Future<*>? = null

        fun remaining(now: Long) = if (finished) 0 else (deadline - now).coerceAtLeast(0).toInt()
        fun isLive(now: Long) = remaining(now) > 0

        // Called on the main thread by the timeout, completion, or a new prompt.
        fun finish(publish: () -> Unit = {}) {
            if (finished) return
            finished = true
            runCatching { socket.close() }
            worker?.cancel(true)
            try {
                publish()
            } finally {
                finishBroadcast()
            }
        }
    }

    companion object {
        private const val CHANNEL = "wireless_debug_pairing"
        private const val CODE = "pairing_code"
        private const val EXPIRY = "expires_at"
        private const val NOTICE_ID = 42
        private const val WINDOW_MS = 120_000L
        private const val ATTEMPT_TIMEOUT_MS = 8_000L
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
        private val pairingWorker by lazy {
            ScheduledThreadPoolExecutor(1) { task -> Thread(task, "ezcall-wireless-pairing") }
                .apply { removeOnCancelPolicy = true }
        }
        private var pairingAttempt: PairingAttempt? = null

        private fun finishAttempt(attempt: PairingAttempt, publish: () -> Unit = {}) {
            if (pairingAttempt !== attempt) return
            pairingAttempt = null
            mainHandler.removeCallbacksAndMessages(attempt)
            attempt.finish(publish)
        }

        private fun preferences(context: Context) =
            context.getSharedPreferences("wireless_debugging", Context.MODE_PRIVATE)

        fun isPaired(context: Context) = preferences(context).getBoolean("paired", false) && LocalAdb.hasKey()

        fun begin(context: Context): Boolean {
            val notifications = context.getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, context.ezcallContext().getString(R.string.s_wireless_channel), NotificationManager.IMPORTANCE_DEFAULT))
            if (!notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannel(CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) return false
            pairingAttempt?.let { finishAttempt(it) }
            showPrompt(context, SystemClock.elapsedRealtime() + WINDOW_MS,
                context.ezcallContext().getString(R.string.s_wireless_leave_open))
            return true
        }

        private fun showPrompt(context: Context, expiresAt: Long, message: String) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            val remaining = expiresAt - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                notifications.cancel(NOTICE_ID)
                return
            }
            val reply = PendingIntent.getBroadcast(context, NOTICE_ID,
                Intent(context, WirelessPairing::class.java).putExtra(EXPIRY, expiresAt),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT)
            val code = RemoteInput.Builder(CODE).setLabel(context.ezcallContext().getString(R.string.s_wireless_code)).build()
            val action = Notification.Action.Builder(null, context.ezcallContext().getString(R.string.s_wireless_enter), reply)
                .setAllowGeneratedReplies(false).addRemoteInput(code)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(true)
            notifications.notify(NOTICE_ID, notification(context, message).addAction(action.build()).setTimeoutAfter(remaining).build())
        }

        private fun notification(context: Context, message: String) = Notification.Builder(context, CHANNEL)
            .setSmallIcon(SharedR.drawable.ic_ezcall_notification)
            .setContentTitle(context.ezcallContext().getString(R.string.s_wireless_channel))
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)

        internal fun parse(input: CharSequence?): Pair<String, Int?>? {
            val value = input?.trim()?.takeIf { it.length in 6..12 } ?: return null
            val parts = value.split(':', limit = 2)
            val code = parts[0].map { it.digitToIntOrNull() ?: return null }.joinToString("")
            if (code.length != 6) return null
            val port = parts.getOrNull(1)?.let { value ->
                val normalized = value.map { it.digitToIntOrNull() ?: return null }.joinToString("")
                normalized.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
            }
            return code to port
        }
    }
}
