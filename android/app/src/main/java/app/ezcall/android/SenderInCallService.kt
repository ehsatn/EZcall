package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.UUID
import app.ezcall.shared.R as SharedR

@SuppressLint("MissingPermission")
internal class SenderInCallService : InCallService() {
    private val handler = Handler(Looper.getMainLooper())
    private var toneCall: Call? = null
    private val stopTone = Runnable { toneCall?.stopDtmfTone(); toneCall = null }
    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = changed()
        override fun onDetailsChanged(call: Call, details: Call.Details) = changed()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        current = this
        live[call] = UUID.randomUUID().toString()
        call.registerCallback(callback, handler)
        changed()
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        if (toneCall == call) {
            handler.removeCallbacks(stopTone)
            stopTone.run()
        }
        live.remove(call)
        changed()
        super.onCallRemoved(call)
    }

    @Deprecated("Deprecated in Android framework")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: android.telecom.CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        // The call screen shows mute and speaker as toggles; keep them in step with Telecom.
        audioListeners.toList().forEach { it() }
    }

    override fun onBringToForeground(showDialpad: Boolean) {
        startActivity(callScreen().putExtra(SHOW_DIALPAD, showDialpad))
    }

    override fun onDestroy() {
        handler.removeCallbacks(stopTone)
        stopTone.run()
        live.keys.forEach { it.unregisterCallback(callback) }
        live.clear()
        current = null
        changed()
        super.onDestroy()
    }

    fun tone(call: Call, digit: Char) {
        handler.removeCallbacks(stopTone)
        stopTone.run()
        call.playDtmfTone(digit)
        toneCall = call
        handler.postDelayed(stopTone, 180)
    }

    private fun changed() {
        refreshNotices()
        listeners.toList().forEach { it() }
    }

    private var silencedRingingCall: Call? = null

    fun receiverPresentedRing(id: String) {
        if (!roleHeld(this) || !notificationOnlyWhenLinked(this)) return
        val ringing = calls().entries.singleOrNull { it.key.stateCompat == Call.STATE_RINGING } ?: return
        if (ringing.value != id || ringing.key === silencedRingingCall ||
            emergency(this, ringing.key.details.handle?.schemeSpecificPart.orEmpty())) return
        if (runCatching { getSystemService(TelecomManager::class.java).silenceRinger() }.isSuccess) {
            silencedRingingCall = ringing.key
            refreshNotices()
        }
    }

    fun refreshNotices() {
        val notifications = getSystemService(NotificationManager::class.java)
        val calls = calls().keys
        val ringing = calls.firstOrNull { it.stateCompat == Call.STATE_RINGING }
        if (silencedRingingCall?.stateCompat != Call.STATE_RINGING) silencedRingingCall = null
        val call = ringing ?: calls.firstOrNull { it.stateCompat != Call.STATE_DISCONNECTED }
        if (call == null) {
            notifications.cancel(INCOMING_NOTICE)
            notifications.cancel(ONGOING_NOTICE)
            return
        }
        val fullScreen = ringing != null && ringing !== silencedRingingCall
        val (channel, importance) = when {
            fullScreen -> "sender_incoming" to NotificationManager.IMPORTANCE_HIGH
            ringing != null -> "sender_incoming_linked" to NotificationManager.IMPORTANCE_DEFAULT
            else -> "sender_ongoing_controls" to ongoingNotificationImportance(notifications)
        }
        notifications.createNotificationChannel(NotificationChannel(channel, getString(R.string.s_native_calls), importance).apply {
            // Telecom plays the system ringtone for this InCallService.
            setSound(null, null)
        })
        val open = PendingIntent.getActivity(this, 0, callScreen(), PendingIntent.FLAG_IMMUTABLE)
        val status = getString(if (ringing != null) R.string.s_native_incoming else R.string.s_native_ongoing)
        // A secure lock screen shows this version, without the caller's name or number.
        val lockScreen = Notification.Builder(this, channel)
            .setSmallIcon(SharedR.drawable.ic_call)
            .setContentTitle(getString(R.string.s_native_calls))
            .setContentText(status)
            .setCategory(Notification.CATEGORY_CALL)
            .build()
        val notice = Notification.Builder(this, channel)
            .setSmallIcon(SharedR.drawable.ic_call)
            .setContentTitle(callerName(this, call))
            .setContentText(status)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(lockScreen)
            .setContentIntent(open)
            .setOngoing(true)
            .apply { if (fullScreen) setFullScreenIntent(open, true) }
        val id = live[call] ?: return
        fun action(name: String) = PendingIntent.getBroadcast(this, 0,
            Intent(this, SenderCallNoticeAction::class.java).setAction(name).setData(Uri.fromParts("ezcall", id, null)),
            PendingIntent.FLAG_IMMUTABLE)
        val activeId = if (ringing != null) INCOMING_NOTICE else ONGOING_NOTICE
        notifications.cancel(if (ringing != null) ONGOING_NOTICE else INCOMING_NOTICE)
        if (Build.VERSION.SDK_INT >= 31 && (fullScreen || ringing == null)) {
            val caller = Person.Builder().setName(callerName(this, call)).setImportant(true).build()
            notice.setStyle(if (ringing != null) Notification.CallStyle.forIncomingCall(caller, action("decline"), action("answer"))
                else Notification.CallStyle.forOngoingCall(caller, action("end")))
            if (runCatching { notifications.notify(activeId, notice.build()) }.isSuccess) return
            notice.setStyle(null)
        }
        fun addAction(label: Int, name: String) {
            notice.addAction(Notification.Action.Builder(null, getString(label), action(name)).build())
        }
        if (ringing != null) {
            addAction(R.string.s_native_decline, "decline")
            addAction(R.string.s_native_answer, "answer")
        } else addAction(R.string.s_native_end, "end")
        runCatching { notifications.notify(activeId, notice.build()) }
    }

    private fun ongoingNotificationImportance(notifications: NotificationManager): Int {
        val previous = notifications.getNotificationChannel("sender_ongoing")
        if (previous != null && (previous.importance == NotificationManager.IMPORTANCE_NONE ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && previous.hasUserSetImportance()))) {
            return previous.importance
        }
        return NotificationManager.IMPORTANCE_DEFAULT
    }

    private fun callScreen() = Intent(this, SenderDialerActivity::class.java).setAction(SHOW_CALL)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    companion object {
        fun notificationOnlyWhenLinked(context: Context) =
            context.getSharedPreferences("sharing", Context.MODE_PRIVATE).getBoolean("linked_call_notification_only", false)

        fun setNotificationOnlyWhenLinked(context: Context, enabled: Boolean) {
            context.getSharedPreferences("sharing", Context.MODE_PRIVATE).edit()
                .putBoolean("linked_call_notification_only", enabled).apply()
            current?.refreshNotices()
        }

        const val SHOW_CALL = "app.ezcall.android.SHOW_NATIVE_CALL"
        const val SHOW_DIALPAD = "app.ezcall.android.SHOW_DIALPAD"
        private const val INCOMING_NOTICE = 91
        private const val ONGOING_NOTICE = 92
        var current: SenderInCallService? = null
            private set
        private val live = linkedMapOf<Call, String>()
        val listeners = mutableSetOf<() -> Unit>()
        val audioListeners = mutableSetOf<() -> Unit>()
        fun calls(): Map<Call, String> = live.filterKeys { call ->
            call.details.handle?.schemeSpecificPart?.let(UssdMenu::resemblesCode) != true
        }
        // The contact name Telecom resolved, then the network's caller name, then the formatted number.
        fun callerName(context: Context, call: Call): String {
            val details = call.details
            val contact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) details.contactDisplayName else null
            contact?.takeIf(String::isNotBlank)?.let { return it }
            details.callerDisplayName?.takeIf(String::isNotBlank)?.let { return it }
            val number = details.handle?.schemeSpecificPart?.takeIf(String::isNotBlank)
                ?: return context.getString(R.string.s_native_unknown)
            val country = runCatching {
                context.getSystemService(TelephonyManager::class.java)?.networkCountryIso?.takeIf(String::isNotBlank)
            }.getOrNull() ?: context.resources.configuration.locales[0].country
            return PhoneNumberUtils.formatNumber(number, country.uppercase(java.util.Locale.ROOT)) ?: number
        }

        fun roleHeld(context: Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_DIALER) == true

        @Suppress("DEPRECATION")
        fun emergency(context: Context, number: String): Boolean {
            val networkNumber = PhoneNumberUtils.extractNetworkPortion(number)
            if (networkNumber.isNullOrEmpty()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { context.getSystemService(TelephonyManager::class.java).isEmergencyNumber(networkNumber) }
                    .getOrNull()?.let { return it }
            }
            return runCatching { PhoneNumberUtils.isLocalEmergencyNumber(context, networkNumber) }.getOrDefault(false)
        }
    }
}

internal class SenderCallNoticeAction : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!SenderInCallService.roleHeld(context)) return
        val id = intent.data?.schemeSpecificPart ?: return
        val call = SenderInCallService.calls().entries.firstOrNull { it.value == id }?.key ?: return
        if (call.stateCompat == Call.STATE_RINGING) {
            when (intent.action) {
                "answer" -> call.answerAudio()
                "decline" -> call.reject(false, null)
            }
        } else if (intent.action == "end" && call.stateCompat != Call.STATE_DISCONNECTED) {
            call.disconnect()
        }
    }
}

@Suppress("DEPRECATION")
internal val Call.stateCompat: Int get() = if (Build.VERSION.SDK_INT >= 31) details.state else state

internal fun Call.answerAudio() = answer(VideoProfile.STATE_AUDIO_ONLY)

@SuppressLint("MissingPermission")
internal fun Call.sendableSim(context: Context): Int? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !context.hasPermission(permission.READ_PHONE_STATE)) return null
    val handle = details.accountHandle ?: return null
    return runCatching { context.getSystemService(TelephonyManager::class.java).getSubscriptionId(handle) }
        .getOrNull()?.let(SimRoutes::subscriptionID)
}
