package com.smuk.smuknet

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tiles: start/stop sharing and connect/disconnect from the notification shade. */
object Tiles {
    fun refresh(c: Context) {
        for (cls in listOf(ShareTileService::class.java, ConnectTileService::class.java)) {
            try { TileService.requestListeningState(c, ComponentName(c, cls)) } catch (_: Exception) {}
        }
    }

    /** Starting needs a screen for a moment (permissions, Android's background rules), so open a tiny invisible one. */
    fun launch(ts: TileService, action: String) {
        val i = Intent(ts, TileActionActivity::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            ts.startActivityAndCollapse(PendingIntent.getActivity(ts, action.hashCode(), i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            ts.startActivityAndCollapse(i)
        }
    }

    fun paint(t: Tile?, c: Context, active: Boolean, label: String, sub: String) {
        t ?: return
        t.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = label
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = sub
        t.icon = Icon.createWithResource(c, R.drawable.ic_notif)
        t.updateTile()
    }
}

class ShareTileService : TileService() {
    override fun onStartListening() {
        val on = TetherService.running
        val sub = when {
            !on -> "Off"
            TetherService.state == "On" -> "${TetherService.clients} connected"
            else -> "Starting…"
        }
        Tiles.paint(qsTile, this, on, "Share data", sub)
    }

    override fun onClick() {
        if (TetherService.running) {
            startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
            Tiles.paint(qsTile, this, false, "Share data", "Off")
        } else Tiles.launch(this, TileActionActivity.SHARE)
    }
}

class ConnectTileService : TileService() {
    override fun onStartListening() {
        val on = ClientVpnService.running
        val last = TetherService.prefs(this).getString("client_ssid", "") ?: ""
        val sub = when {
            !on -> if (last.isEmpty()) "Off" else ClientVpnService.shortName(last)
            ClientVpnService.state == "On" -> "Online"
            else -> "Connecting…"
        }
        Tiles.paint(qsTile, this, on, "Get internet", sub)
    }

    override fun onClick() {
        if (ClientVpnService.running) {
            startService(Intent(this, ClientVpnService::class.java).setAction(ClientVpnService.ACTION_STOP))
            Tiles.paint(qsTile, this, false, "Get internet", "Off")
        } else Tiles.launch(this, TileActionActivity.CONNECT)
    }
}
