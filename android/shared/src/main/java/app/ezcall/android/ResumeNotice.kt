package app.ezcall.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal const val RESUME_NOTICE_ID = 18

/** Recovery for an existing pairing when Android requires the owner to reopen the app. */
internal fun Context.resumeNotice(activity: Class<*>, channel: String, channelName: Int,
                                  icon: Int, title: Int, message: Int) {
    val manager = getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    runCatching {
        val strings = ezcallContext()
        val text = strings.getString(message)
        manager.createNotificationChannel(NotificationChannel(channel, strings.getString(channelName),
            NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(this, RESUME_NOTICE_ID, Intent(this, activity)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(RESUME_NOTICE_ID, Notification.Builder(this, channel).setSmallIcon(icon)
            .setContentTitle(strings.getString(title)).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open)
            .setOnlyAlertOnce(true).setAutoCancel(true).build())
    }
}
