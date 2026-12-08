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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.math.abs

class TetherService : Service() {

    companion object {
        const val ACTION_STOP = "com.smuk.smuknet.STOP"
        const val NAME_PREFIX = "DIRECT-sm-"
        const val DEFAULT_NAME = "SmukNet"
        const val SOCKS_PORT = 1080
        const val DNS_PORT = 5353
        private const val CHANNEL = "smuknet"
        private const val NOTIF_ID = 1
        const val HISTORY = 120 // 60 s at 0.5 s

        @Volatile var running = false
        @Volatile var state = "Off"
        @Volatile var ssid = ""
        @Volatile var pass = ""
        @Volatile var clients = 0
        @Volatile var pingMs = -1
        @Volatile var jitterMs = -1
        @Volatile var lossPct = 0
        @Volatile var onCellular = false
        @Volatile var netType = ""
        val stats = Stats()
        private val history = ArrayDeque<Int>()

        fun pingHistory(): List<Int> = synchronized(history) { history.toList() }

        private fun addPing(v: Int) = synchronized(history) {
            history.addLast(v)
            while (history.size > HISTORY) history.removeFirst()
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
    private var cm: ConnectivityManager? = null
    @Volatile private var cellular: Network? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var telCb: Any? = null
    private val servers = CopyOnWriteArrayList<Socks5Server>()
    private val dns = CopyOnWriteArrayList<DnsForwarder>()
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
        clearPings()
        val cm = getSystemService(ConnectivityManager::class.java).also { this.cm = it }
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
        watchNetworkType()

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmukNet::tether").apply { acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SmukNet::lowlat").apply {
            setReferenceCounted(false)
            acquire()
        }

        channel = p2p.initialize(this, mainLooper) { if (!stopping) fail("Wi-Fi Direct was shut off") }
        tries = 0
        createGroup()
    }

    /** 5G / 5G+ / LTE label, so jitter can be matched to the network type. */
    private fun watchNetworkType() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val tm = getSystemService(TelephonyManager::class.java)
            val cb = object : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
                override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                    netType = when (info.overrideNetworkType) {
                        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "5G+"
                        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "5G"
                        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "LTE-A Pro"
                        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> "LTE+"
                        else -> when (info.networkType) {
                            TelephonyManager.NETWORK_TYPE_NR -> "5G SA"
                            TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                            TelephonyManager.NETWORK_TYPE_UNKNOWN -> ""
                            else -> "Mobile"
                        }
                    }
                }
            }
            tm.registerTelephonyCallback(mainExecutor, cb)
            telCb = cb
        } catch (_: Exception) { // no permission on this phone: just no label
            netType = ""
        }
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
            // DNS for other devices: 5353 always, 53 too if Android allows it
            for (port in listOf(DNS_PORT, 53)) {
                try {
                    dns += DnsForwarder(go, port, net).also { it.start() }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            main.post { fail("Couldn't start the server: ${e.message}") }
            return
        }
        main.post {
            if (stopping) return@post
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
     * While the laptop is actually using the connection: a tiny DNS query over mobile
     * data every 0.5 s. Keeps the radio from dozing between game packets (low-latency
     * mode, ~1 MB/hour only while in use) and measures the real mobile ping + jitter.
     */
    private fun keepalive() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Exception) {
        }
        val q = byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1) // ". A?" — tiny
        val server = InetAddress.getByName("1.1.1.1")
        val buf = ByteArray(512)
        var sock: DatagramSocket? = null
        var wasActive = false
        while (!stopping) {
            val active = System.currentTimeMillis() - stats.lastActivity < 30_000
            val lowLat = prefs(this).getBoolean("lowlat", true)
            if (!active) {
                if (wasActive) clearPings()
                wasActive = false
                sock?.close()
                sock = null
                Thread.sleep(1000)
                continue
            }
            wasActive = true
            try {
                val s = sock ?: DatagramSocket().also {
                    cellular?.bindSocket(it)
                    it.soTimeout = 1500
                    sock = it
                }
                val t = System.nanoTime()
                s.send(DatagramPacket(q, q.size, server, 53))
                s.receive(DatagramPacket(buf, buf.size))
                addPing(((System.nanoTime() - t) / 1_000_000).toInt())
            } catch (_: SocketTimeoutException) {
                addPing(-1)
            } catch (_: Exception) {
                sock?.close()
                sock = null
                Thread.sleep(500)
            }
            Thread.sleep(if (lowLat) 500 else 3000)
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
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SmukNet", NotificationManager.IMPORTANCE_LOW))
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
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Stop", stop).build())
            .build()
    }

    private fun updateNotification() {
        if (stopping && !state.startsWith("Error")) return
        val mb = (stats.down.get() + stats.up.get()) / 1_048_576.0
        val text = if (state == "On") {
            "Sharing · $clients connected · %.1f MB".format(mb) + (if (pingMs >= 0) " · ${pingMs} ms" else "")
        } else state
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    override fun onDestroy() {
        stopping = true
        running = false
        servers.forEach { it.stop() }
        servers.clear()
        dns.forEach { it.stop() }
        dns.clear()
        channel?.let { p2p.removeGroup(it, null) }
        netCb?.let { try { cm?.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        if (Build.VERSION.SDK_INT >= 31) {
            (telCb as? TelephonyCallback)?.let {
                try { getSystemService(TelephonyManager::class.java).unregisterTelephonyCallback(it) } catch (_: Exception) {}
            }
        }
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        if (!state.startsWith("Error")) state = "Off"
        clients = 0
        clearPings()
        netType = ""
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
