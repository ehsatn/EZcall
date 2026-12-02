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
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.UUID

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

    private fun refreshNotices() {
        val notifications = getSystemService(NotificationManager::class.java)
        val calls = calls().keys
        val ringing = calls.firstOrNull { it.stateCompat == Call.STATE_RINGING }
        val call = ringing ?: calls.firstOrNull { it.stateCompat != Call.STATE_DISCONNECTED }
        if (call == null) {
            notifications.cancel(INCOMING_NOTICE)
            notifications.cancel(ONGOING_NOTICE)
            return
        }
        val channel = if (ringing != null) "sender_incoming" else "sender_ongoing"
        val importance = if (ringing != null) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW
        notifications.createNotificationChannel(NotificationChannel(channel, getString(R.string.s_native_calls), importance).apply {
            // Telecom plays the system ringtone for this InCallService.
            setSound(null, null)
        })
        val open = PendingIntent.getActivity(this, 0, callScreen(), PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(getString(R.string.s_native_calls))
            .setContentText(getString(if (ringing != null) R.string.s_native_incoming else R.string.s_native_ongoing))
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setOngoing(true)
            .apply { if (ringing != null) setFullScreenIntent(open, true) }
        if (Build.VERSION.SDK_INT >= 31) {
            val caller = Person.Builder().setName(getString(R.string.s_native_calls)).build()
            val id = live[call] ?: return
            fun action(name: String) = PendingIntent.getBroadcast(this, 0,
                Intent(this, SenderCallNoticeAction::class.java).setAction(name).setData(Uri.fromParts("ezcall", id, null)),
                PendingIntent.FLAG_IMMUTABLE)
            notice.setStyle(if (ringing != null) Notification.CallStyle.forIncomingCall(caller, action("decline"), action("answer"))
                else Notification.CallStyle.forOngoingCall(caller, action("end")))
        }
        val activeId = if (ringing != null) INCOMING_NOTICE else ONGOING_NOTICE
        notifications.cancel(if (ringing != null) ONGOING_NOTICE else INCOMING_NOTICE)
        runCatching { notifications.notify(activeId, notice.build()) }
    }

    private fun callScreen() = Intent(this, SenderDialerActivity::class.java).setAction(SHOW_CALL)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    companion object {
        const val SHOW_CALL = "app.ezcall.android.SHOW_NATIVE_CALL"
        const val SHOW_DIALPAD = "app.ezcall.android.SHOW_DIALPAD"
        private const val INCOMING_NOTICE = 91
        private const val ONGOING_NOTICE = 92
        var current: SenderInCallService? = null
            private set
        private val live = linkedMapOf<Call, String>()
        val listeners = mutableSetOf<() -> Unit>()
        fun calls(): Map<Call, String> = live.filterKeys { call ->
            call.details.handle?.schemeSpecificPart?.let(UssdMenu::resemblesCode) != true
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
