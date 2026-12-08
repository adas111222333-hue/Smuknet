package com.smuk.smuknet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PatternMatcher
import hev.htproxy.TProxyService
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * "Get internet from another phone": joins the host phone's SmukNet Wi-Fi Direct network
 * and makes a VPN on this phone that sends everything — TCP and UDP — to the host's
 * SOCKS5 server (hev-socks5-tunnel, same engine as the laptop side). Games work too.
 */
class ClientVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.smuk.smuknet.CLIENT_START"
        const val ACTION_STOP = "com.smuk.smuknet.CLIENT_STOP"
        const val HOST = "192.168.49.1"
        private const val CHANNEL = "smuknet_client"
        private const val NOTIF_ID = 2

        @Volatile var running = false
        @Volatile var state = "Off"
        @Volatile var pingMs = -1
        @Volatile var jitterMs = -1
        @Volatile var lossPct = 0
        @Volatile private var tunnelUp = false
        private val history = ArrayDeque<Int>()

        fun pingHistory(): List<Int> = synchronized(history) { history.toList() }

        private fun addPing(v: Int) = synchronized(history) {
            history.addLast(v)
            while (history.size > TetherService.HISTORY) history.removeFirst()
            val recent = history.takeLast(20)
            val ok = recent.filter { it >= 0 }
            pingMs = if (ok.isEmpty()) -1 else ok.average().toInt()
            jitterMs = if (ok.size < 2) -1 else ok.zipWithNext { a, b -> abs(a - b) }.average().toInt()
            lossPct = recent.count { it < 0 } * 100 / recent.size
        }

        private fun clearPings() = synchronized(history) {
            history.clear()
            pingMs = -1
            jitterMs = -1
            lossPct = 0
        }

        /** [tx packets, tx bytes, rx packets, rx bytes] from the tunnel, or null when it's not up. */
        fun tunnelStats(): LongArray? = if (tunnelUp) try {
            TProxyService.TProxyGetStats()
        } catch (_: Throwable) {
            null
        } else null
    }

    private val main = Handler(Looper.getMainLooper())
    private var cm: ConnectivityManager? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var wifiNet: Network? = null
    private var pfd: ParcelFileDescriptor? = null
    @Volatile private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown(null)
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notification("Connecting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!running) {
            running = true
            stopping = false
            connect()
        }
        return START_NOT_STICKY
    }

    private fun connect() {
        state = "Looking for the host phone…"
        clearPings()
        val prefs = TetherService.prefs(this)
        val name = (prefs.getString("client_name", "") ?: "").trim()
        val pass = prefs.getString("client_pass", "") ?: ""
        // empty name = any SmukNet nearby (they all start with DIRECT-sm-)
        val pattern = when {
            name.isEmpty() -> PatternMatcher(TetherService.NAME_PREFIX, PatternMatcher.PATTERN_PREFIX)
            name.startsWith("DIRECT-") -> PatternMatcher(name, PatternMatcher.PATTERN_LITERAL)
            else -> PatternMatcher(TetherService.NAME_PREFIX + name, PatternMatcher.PATTERN_LITERAL)
        }
        val spec = try {
            WifiNetworkSpecifier.Builder().setSsidPattern(pattern).setWpa2Passphrase(pass).build()
        } catch (e: Exception) {
            shutdown("Check the password (8–63 characters)")
            return
        }
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // the host's Wi-Fi itself has none
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { onWifi(network) }
            }

            override fun onUnavailable() {
                main.post { shutdown("Couldn't join the host phone — not nearby, wrong password, or cancelled") }
            }

            override fun onLost(network: Network) {
                main.post { if (network == wifiNet) shutdown("Lost the host phone's Wi-Fi") }
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java).also { this.cm = it }
        netCb = cb
        try {
            cm.requestNetwork(req, cb, 60_000) // Android shows its "connect to this device?" prompt
        } catch (e: Exception) {
            shutdown("Couldn't ask Android to join: ${e.message}")
        }
    }

    private fun onWifi(network: Network) {
        if (stopping || wifiNet != null) return
        wifiNet = network
        // this app's own sockets (incl. the tunnel's) go over the host's Wi-Fi; everything else uses the VPN
        cm?.bindProcessToNetwork(network)
        state = "Connecting to SmukNet…"
        thread {
            var ok = false
            for (i in 0 until 10) {
                if (stopping) return@thread
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(HOST, TetherService.SOCKS_PORT), 2000)
                        s.soTimeout = 2000
                        s.getOutputStream().write(byteArrayOf(5, 1, 0))
                        val r = ByteArray(2)
                        val n = s.getInputStream().read(r)
                        ok = n == 2 && r[0].toInt() == 5 && r[1].toInt() == 0
                    }
                } catch (_: Exception) {
                }
                if (ok) break
                Thread.sleep(700)
            }
            main.post {
                if (stopping) return@post
                if (ok) startTunnel() else shutdown("Joined the Wi-Fi, but SmukNet isn't answering on the host phone")
            }
        }
    }

    private fun startTunnel() {
        val b = Builder()
            .setSession("SmukNet")
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
        try {
            b.addDisallowedApplication(packageName) // the tunnel's own traffic must not loop into itself
        } catch (_: Exception) {
        }
        val fd = try {
            b.establish()
        } catch (e: Exception) {
            null
        }
        if (fd == null) {
            shutdown("VPN permission was not given")
            return
        }
        pfd = fd
        val conf = File(filesDir, "tunnel.yml")
        conf.writeText(
            """
            tunnel:
              mtu: 8500
            socks5:
              port: ${TetherService.SOCKS_PORT}
              address: '$HOST'
              udp: 'udp'
            misc:
              task-stack-size: 81920
              udp-read-write-timeout: 30000
            """.trimIndent() + "\n"
        )
        val started = try {
            TProxyService.TProxyStartService(conf.absolutePath, fd.fd)
        } catch (e: Throwable) {
            false
        }
        if (!started) {
            shutdown("The tunnel didn't start")
            return
        }
        tunnelUp = true
        state = "On"
        updateNotification()
        thread(name = "client-ping", isDaemon = true) { pingLoop() }
    }

    /** Ping through the host to the internet (tiny DNS query to the host phone, which asks 1.1.1.1). */
    private fun pingLoop() {
        val q = byteArrayOf(0x56, 0x78, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1)
        val host = InetAddress.getByName(HOST)
        val buf = ByteArray(512)
        var tick = 0
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 1500
                while (!stopping && tunnelUp) {
                    try {
                        val t = System.nanoTime()
                        s.send(DatagramPacket(q, q.size, host, TetherService.DNS_PORT))
                        s.receive(DatagramPacket(buf, buf.size))
                        addPing(((System.nanoTime() - t) / 1_000_000).toInt())
                    } catch (_: SocketTimeoutException) {
                        addPing(-1)
                    }
                    if (++tick % 3 == 0) main.post { updateNotification() }
                    Thread.sleep(1000)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun shutdown(error: String?) {
        if (stopping && !running) return
        stopping = true
        if (tunnelUp) {
            tunnelUp = false
            try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
        }
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        try { cm?.bindProcessToNetwork(null) } catch (_: Exception) {}
        netCb?.let { try { cm?.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
        wifiNet = null
        running = false
        clearPings()
        state = if (error != null) "Error: $error" else "Off"
        main.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() { // VPN turned off from Android's settings
        shutdown(null)
        super.onRevoke()
    }

    override fun onDestroy() {
        if (running) shutdown(null)
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SmukNet connection", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, ConnectActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 3, Intent(this, ClientVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("SmukNet")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Disconnect", stop).build())
            .build()
    }

    private fun updateNotification() {
        if (!running || stopping) return
        val text = if (state == "On") {
            "Online through the other phone" + (if (pingMs >= 0) " · ${pingMs} ms" else "")
        } else state
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }
}
