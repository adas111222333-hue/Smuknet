package com.smuk.smuknet

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Invisible: started by a Quick Settings tile or the widget, does the start/stop, closes.
 * If something needs the user (permission, VPN "allow", nothing picked yet) it opens the real screen.
 */
class TileActionActivity : Activity() {
    companion object {
        const val SHARE = "com.smuk.smuknet.TILE_SHARE"
        const val CONNECT = "com.smuk.smuknet.TILE_CONNECT"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            SHARE -> share()
            CONNECT -> connect()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun perms(): Boolean {
        val need = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED
    }

    private fun wifiOn() = applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled

    private fun share() {
        if (TetherService.running) {
            startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
            return
        }
        if (ClientVpnService.running) {
            Toast.makeText(this, "Disconnect “Get internet” first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!perms() || !wifiOn()) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        startForegroundService(Intent(this, TetherService::class.java))
    }

    private fun connect() {
        if (ClientVpnService.running) {
            startService(Intent(this, ClientVpnService::class.java).setAction(ClientVpnService.ACTION_STOP))
            return
        }
        val prefs = TetherService.prefs(this)
        val ssid = prefs.getString("client_ssid", "") ?: ""
        val known = ssid.isNotEmpty() && prefs.getString("pw_$ssid", null) != null
        if (TetherService.running || !known || !perms() || !wifiOn() || VpnService.prepare(this) != null) {
            startActivity(Intent(this, ConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        startForegroundService(
            Intent(this, ClientVpnService::class.java)
                .setAction(ClientVpnService.ACTION_START)
                .putExtra(ClientVpnService.EXTRA_SSID, ssid)
        )
    }
}
