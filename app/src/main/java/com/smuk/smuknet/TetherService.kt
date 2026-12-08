package com.smuk.smuknet

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import kotlin.concurrent.thread

class TetherService : Service() {

    companion object {
        const val ACTION_STOP = "com.smuk.smuknet.STOP"
        const val NAME_PREFIX = "DIRECT-sm-"
        const val DEFAULT_NAME = "SmukNet"
        const val SOCKS_PORT = 1080
        private const val CHANNEL = "smuknet"
        private const val NOTIF_ID = 1

        @Volatile var running = false
        @Volatile var state = "Off"
        @Volatile var ssid = ""
        @Volatile var pass = ""
        @Volatile var clients = 0
        @Volatile var pingMs = -1
        @Volatile var onCellular = false
        val stats = Stats()

        fun prefs(c: Context) = c.getSharedPreferences("smuknet", Context.MODE_PRIVATE)

        fun networkName(c: Context) = NAME_PREFIX + (prefs(c).getString("name", null) ?: DEFAULT_NAME)

        /** "auto", "2" or "5" */
        fun band(c: Context) = prefs(c).getString("band", "5") ?: "5"

        fun passphrase(c: Context): String {
            val p = prefs(c)
            p.getString("pass", null)?.let { return it }
            val chars = "abcdefghjkmnpqrstuvwxyz23456789"
            val r = SecureRandom()
            val s = (1..10).map { chars[r.nextInt(chars.length)] }.joinToString("")
            p.edit().putString("pass", s).apply()
            return s
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var p2p: WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private lateinit var cm: ConnectivityManager
    @Volatile private var cellular: Network? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private val servers = mutableListOf<Socks5Server>()
    private var dns: DnsForwarder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var stopping = false
    private var tries = 0

    private val net: () -> Network? = { cellular }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!running) {
            running = true
            stopping = false
            setup()
        }
        return START_STICKY
    }

    private fun setup() {
        state = "Starting…"
        cm = getSystemService(ConnectivityManager::class.java)
        p2p = getSystemService(WifiP2pManager::class.java)

        // keep mobile data up and use it for everything, even if the phone's Wi-Fi is on
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        netCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cellular = network
                onCellular = true
            }

            override fun onLost(network: Network) {
                if (cellular == network) {
                    cellular = null
                    onCellular = false
                }
            }
        }
        cm.requestNetwork(req, netCb!!)

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmukNet::tether").apply { acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SmukNet::lowlat").apply { acquire() }

        channel = p2p.initialize(this, mainLooper) { if (!stopping) fail("Wi-Fi Direct was shut off") }
        tries = 0
        createGroup()
    }

    @SuppressLint("MissingPermission")
    private fun createGroup() {
        val ch = channel ?: return
        val band = band(this)
        p2p.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = go()
            override fun onFailure(reason: Int) = go()
            fun go() {
                main.postDelayed({
                    if (stopping) return@postDelayed
                    val cfg = WifiP2pConfig.Builder()
                        .setNetworkName(networkName(this@TetherService))
                        .setPassphrase(passphrase(this@TetherService))
                        .enablePersistentMode(false)
                        .setGroupOperatingBand(
                            when {
                                tries > 0 -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO // fallback if the band failed
                                band == "5" -> WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                                band == "2" -> WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                                else -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                            }
                        )
                        .build()
                    p2p.createGroup(ch, cfg, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() = waitForGroup(0)
                        override fun onFailure(reason: Int) {
                            tries++
                            if (tries < 4 && !stopping) {
                                main.postDelayed({ createGroup() }, 1500)
                            } else {
                                fail(
                                    when (reason) {
                                        WifiP2pManager.P2P_UNSUPPORTED -> "This phone doesn't support Wi-Fi Direct"
                                        WifiP2pManager.BUSY -> "Wi-Fi is busy — turn Wi-Fi on and try again"
                                        else -> "Couldn't start Wi-Fi Direct (is Wi-Fi on?)"
                                    }
                                )
                            }
                        }
                    })
                }, 400)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun waitForGroup(n: Int) {
        val ch = channel ?: return
        p2p.requestGroupInfo(ch) { g: WifiP2pGroup? ->
            if (g == null || !g.isGroupOwner) {
                if (n < 20 && !stopping) main.postDelayed({ waitForGroup(n + 1) }, 500)
                else fail("Wi-Fi Direct group didn't come up")
                return@requestGroupInfo
            }
            ssid = g.networkName ?: networkName(this)
            pass = g.passphrase ?: passphrase(this)
            p2p.requestConnectionInfo(ch) { info ->
                val go = info?.groupOwnerAddress ?: InetAddress.getByName("192.168.49.1")
                thread { startServers(go) }
            }
        }
    }

    private fun startServers(go: InetAddress) {
        try {
            servers += Socks5Server(go, SOCKS_PORT, net, stats).also { it.start() }
            try { // USB (adb forward) — TCP only
                servers += Socks5Server(InetAddress.getByName("127.0.0.1"), SOCKS_PORT, net, stats).also { it.start() }
            } catch (_: Exception) {
            }
            dns = try {
                DnsForwarder(go, 53, net).also { it.start() }
            } catch (_: Exception) {
                DnsForwarder(go, 5353, net).also { it.start() }
            }
        } catch (e: Exception) {
            main.post { fail("Couldn't start the server: ${e.message}") }
            return
        }
        main.post {
            state = "On"
            refreshLoop()
        }
        thread(name = "keepalive", isDaemon = true) { keepalive() }
    }

    @SuppressLint("MissingPermission")
    private fun refreshLoop() {
        if (stopping) return
        channel?.let { ch ->
            p2p.requestGroupInfo(ch) { g ->
                clients = g?.clientList?.size ?: 0
                updateNotification()
            }
        }
        main.postDelayed({ refreshLoop() }, 3000)
    }

    /**
     * Low-latency mode: while someone is actually using the connection, send a tiny
     * DNS query every 0.5 s over mobile data so the radio never dozes off between
     * game packets (~1 MB/hour, only while in use). Also measures ping.
     */
    private fun keepalive() {
        val q = byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1) // ". A?" root query
        val server = InetAddress.getByName("1.1.1.1")
        val samples = ArrayDeque<Int>()
        var sock: DatagramSocket? = null
        while (!stopping) {
            val active = System.currentTimeMillis() - stats.lastActivity < 30_000
            val lowLat = prefs(this).getBoolean("lowlat", true)
            if (!active) {
                samples.clear()
                pingMs = -1
                Thread.sleep(1000)
                continue
            }
            try {
                if (sock == null) {
                    sock = DatagramSocket().also {
                        cellular?.bindSocket(it)
                        it.soTimeout = 2000
                    }
                }
                val t = System.nanoTime()
                sock!!.send(DatagramPacket(q, q.size, server, 53))
                val buf = ByteArray(512)
                sock!!.receive(DatagramPacket(buf, buf.size))
                samples.addLast(((System.nanoTime() - t) / 1_000_000).toInt())
                while (samples.size > 20) samples.removeFirst()
                pingMs = samples.average().toInt()
            } catch (_: Exception) {
                sock?.close()
                sock = null
            }
            Thread.sleep(if (lowLat) 500 else 5000)
        }
        sock?.close()
    }

    private fun fail(msg: String) {
        state = "Error: $msg"
        updateNotification()
        main.postDelayed({ stopSelf() }, 300)
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "SmukNet", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TetherService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("SmukNet")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Stop", stop).build())
            .build()
    }

    private fun updateNotification() {
        val mb = (stats.down.get() + stats.up.get()) / 1_048_576.0
        val text = when {
            state == "On" -> "Sharing · $clients connected · %.1f MB used".format(mb) +
                (if (pingMs >= 0) " · ${pingMs} ms" else "")
            else -> state
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    override fun onDestroy() {
        stopping = true
        running = false
        servers.forEach { it.stop() }
        servers.clear()
        dns?.stop()
        channel?.let { p2p.removeGroup(it, null) }
        netCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        if (!state.startsWith("Error")) state = "Off"
        clients = 0
        pingMs = -1
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
