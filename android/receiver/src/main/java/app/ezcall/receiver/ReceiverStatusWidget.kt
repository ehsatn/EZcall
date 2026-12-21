package app.ezcall.receiver

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import app.ezcall.android.ezcallContext
import app.ezcall.shared.R as SharedR

class ReceiverStatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context, status()))
    }

    companion object {
        internal fun status(): Int = ReceiverState.callTransport?.label
            ?: if (ReceiverState.connected) R.string.r_sender_connected else R.string.r_wait_sender

        internal fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ReceiverStatusWidget::class.java))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context, status()))
        }

        private fun views(context: Context, status: Int) = RemoteViews(context.packageName, R.layout.receiver_status_widget).apply {
            val locale = context.ezcallContext()
            val wifi = ReceiverState.senderWifi?.takeIf { ReceiverState.connected }?.let {
                if (it) R.string.ez_tools_wifi_on_status else R.string.ez_tools_wifi_off_status
            }
            setTextViewText(R.id.widget_app_title, locale.getString(R.string.r_receiver_name))
            setTextViewText(R.id.widget_connection, locale.getString(status))
            setTextViewText(R.id.widget_tools, locale.getString(wifi ?: SharedR.string.ez_tools_title))
            setOnClickPendingIntent(R.id.widget_status, PendingIntent.getActivity(context, 0,
                Intent(context, ReceiverActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            setOnClickPendingIntent(R.id.widget_tools, toolsIntent(context))
        }
    }
}

class ReceiverPhoneToolsTile : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = ezcallContext().getString(R.string.ez_tools_tile)
            if (Build.VERSION.SDK_INT >= 29) subtitle = ezcallContext().getString(ReceiverStatusWidget.status())
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        if (isLocked) unlockAndRun(::openTools) else openTools()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated") // The PendingIntent overload starts in API 34.
    @Suppress("DEPRECATION")
    private fun openTools() {
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(toolsIntent(this))
        else startActivityAndCollapse(toolsScreen(this))
    }
}

private fun toolsScreen(context: Context) = Intent(context, PhoneToolsActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

private fun toolsIntent(context: Context) = PendingIntent.getActivity(context, 0,
    toolsScreen(context), PendingIntent.FLAG_IMMUTABLE)
