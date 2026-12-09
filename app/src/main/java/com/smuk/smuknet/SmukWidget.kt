package com.smuk.smuknet

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Home screen widget: on/off, devices, data used today; button starts/stops sharing. */
class SmukWidget : AppWidgetProvider() {

    companion object {
        fun updateAll(c: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(c)
                val ids = mgr.getAppWidgetIds(ComponentName(c, SmukWidget::class.java))
                if (ids.isNotEmpty()) mgr.updateAppWidget(ids, views(c))
            } catch (_: Exception) {
            }
        }

        private fun views(c: Context): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget)
            val sharing = TetherService.running
            val connected = ClientVpnService.running
            val today = Usage.today(c) + if (sharing) TetherService.unflushed() else 0
            val (status, color) = when {
                sharing && TetherService.state == "On" -> "Sharing · ${TetherService.clients} connected" to Ui.GREEN
                sharing -> "Starting…" to Ui.AMBER
                connected && ClientVpnService.state == "On" ->
                    "Online via ${ClientVpnService.shortName(ClientVpnService.hostSsid)}" to Ui.GREEN
                connected -> "Connecting…" to Ui.AMBER
                else -> "Off" to Ui.DIM
            }
            v.setTextViewText(R.id.w_status, status)
            v.setTextColor(R.id.w_status, color)
            v.setTextViewText(R.id.w_sub, "Shared today: ${Usage.fmt(today)}")
            v.setTextViewText(R.id.w_button, if (sharing) "Stop" else if (connected) "Disconnect" else "Share")
            val action = if (connected && !sharing) TileActionActivity.CONNECT else TileActionActivity.SHARE
            val toggle = PendingIntent.getActivity(
                c, 20, Intent(c, TileActionActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.w_button, toggle)
            val open = PendingIntent.getActivity(
                c, 21, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            v.setOnClickPendingIntent(R.id.w_root, open)
            return v
        }
    }

    override fun onUpdate(c: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, views(c))
    }
}
