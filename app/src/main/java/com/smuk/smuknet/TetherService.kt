package com.smuk.smuknet

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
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
import android.os.BatteryManager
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
        private const val ALERTS = "smuknet_host_alerts"
        private const val NOTIF_ID = 1
        private const val DEVICE_ALERT_ID = 11
        private const val STOP_ALERT_ID = 12
        private const val LIMIT_ALERT_ID = 13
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
        /** Sharing-side log: group up/down, channel, devices joining/leaving, screen, mobile data. */
        val log = EventLog("hostlog")
        /** Devices using the connection (by IP), with data used and kick/unblock. */
        val devices = Clients()
        /** The app's screen is open — only then is ping measured just for showing it. */
        @Volatile var uiVisible = false
        /** Wi-Fi devices on SmukNet right now: (name, MAC) */
        @Volatile var wifiDevices: List<Pair<String, String>> = emptyList()
        @Volatile private var flushedBytes = 0L
        /** Shared but not yet saved into today's usage. */
        fun unflushed() = (stats.down.get() + stats.up.get() - flushedBytes).coerceAtLeast(0)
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
    private var ticks = 0
    private var lastClientAt = 0L
    private var knownDevices = mapOf<String, String>() // MAC -> name
    private val joinedAt = mutableMapOf<String, Long>() // MAC -> when it joined
    private var groupFreq = 0
    private var groupGone = false
    private var stopReason = ""
    private var screenRx: BroadcastReceiver? = null

    private val net: () -> Network? = { cellular }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (stopReason.isEmpty()) stopReason = "stopped by you"
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!running) {
            running = true
            stopping = false
            stopReason = ""
            if (intent == null) log.add(this, "RESTART · Android had killed SmukNet and restarted it · ${lastExitReason()}")
            setup()
        }
        return START_STICKY
    }

    private fun setup() {
        state = "Starting…"
        clearPings()
        devices.clear()
        flushedBytes = stats.down.get() + stats.up.get()
        lastClientAt = System.currentTimeMillis()
        knownDevices = emptyMap()
        joinedAt.clear()
        groupFreq = 0
        groupGone = false
        Usage.prune(this)
        SmukWidget.updateAll(this)
        Tiles.refresh(this)
        val cm = getSystemService(ConnectivityManager::class.java).also { this.cm = it }
        p2p = getSystemService(WifiP2pManager::class.java)

        // keep mobile data up and use it for everything, even if the phone's Wi-Fi is on
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        netCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (cellular == null && state == "On") log.add(this@TetherService, "mobile data back")
                cellular = network
                onCellular = true
            }

            override fun onLost(network: Network) {
                if (cellular == network) {
                    cellular = null
                    onCellular = false
                    log.add(this@TetherService, "mobile data lost${if (netType.isNotEmpty()) " (was $netType)" else ""}")
                }
            }
        }
        cm.requestNetwork(req, netCb!!)
        watchNetworkType()
        AdBlock.start(this, net)

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmukNet::tether").apply { acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SmukNet::lowlat").apply {
            setReferenceCounted(false)
            acquire()
        }

        // screen on/off: Android may relax Wi-Fi when the screen goes off, so it's worth seeing next to drops
        screenRx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (state != "On") return
                log.add(c, if (i.action == Intent.ACTION_SCREEN_OFF) "screen off" else "screen on")
            }
        }.also {
            registerReceiver(it, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            })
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
            groupFreq = g.frequency
            log.add(this, "sharing started · ${EventLog.channel(g.frequency)} · band setting ${band(this)}" +
                (if (tries > 0) " (fell back to auto)" else "") + " · ${EventLog.screen(this)}")
            p2p.requestConnectionInfo(ch) { info ->
                val go = info?.groupOwnerAddress ?: InetAddress.getByName("192.168.49.1")
                thread { startServers(go) }
            }
        }
    }

    private fun startServers(go: InetAddress) {
        try {
            servers += Socks5Server(go, SOCKS_PORT, net, stats, devices).also { it.start() }
            try { // USB (adb forward) — TCP only
                servers += Socks5Server(InetAddress.getByName("127.0.0.1"), SOCKS_PORT, net, stats, devices).also { it.start() }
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
            lastClientAt = System.currentTimeMillis()
            SmukWidget.updateAll(this)
            Tiles.refresh(this)
            refreshLoop()
        }
        thread(name = "keepalive", isDaemon = true) { keepalive() }
    }

    @SuppressLint("MissingPermission")
    private fun refreshLoop() {
        if (stopping) return
        channel?.let { ch ->
            p2p.requestGroupInfo(ch) { g ->
                if (stopping) return@requestGroupInfo
                watchGroup(g)
                val now = g?.clientList?.associate { it.deviceAddress to (it.deviceName ?: "") } ?: emptyMap()
                wifiDevices = now.map { (mac, name) -> name to mac }
                deviceAlerts(now)
                knownDevices = now
                clients = now.size
                if (now.isNotEmpty()) lastClientAt = System.currentTimeMillis()
                updateNotification()
            }
        }
        ticks++
        if (ticks % 5 == 0) { // every ~15 s
            flushUsage()
            checkLimit()
            SmukWidget.updateAll(this)
        }
        checkAutoStop()
        main.postDelayed({ refreshLoop() }, 3000)
    }

    /** Why Android last killed this app (Android 11+), e.g. "killed for memory" or the OEM's own reason. */
    private fun lastExitReason(): String {
        if (Build.VERSION.SDK_INT < 30) return "reason unknown"
        return try {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val e = am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() ?: return "reason unknown"
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "user/OS force-stop"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "stopped from task manager"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal ${e.status}"
                android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR (froze)"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "too much CPU/battery"
                android.app.ApplicationExitInfo.REASON_FREEZER -> "frozen by Android"
                android.app.ApplicationExitInfo.REASON_OTHER -> "other"
                else -> "code ${e.reason}"
            }
            "why: $why" + (e.description?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                " · importance ${e.importance}"
        } catch (_: Exception) {
            "reason unknown"
        }
    }

    /** Log when the Wi-Fi Direct group disappears/comes back or hops channel. */
    private fun watchGroup(g: WifiP2pGroup?) {
        if (g == null || !g.isGroupOwner) {
            if (!groupGone) {
                groupGone = true
                log.add(this, "GROUP GONE · Android shut down the Wi-Fi Direct group · ${EventLog.screen(this)}")
            }
            return
        }
        if (groupGone) {
            groupGone = false
            log.add(this, "group back · ${EventLog.channel(g.frequency)}")
        }
        val f = g.frequency
        if (f > 0 && groupFreq > 0 && f != groupFreq) {
            log.add(this, "CHANNEL CHANGED · ${EventLog.channel(groupFreq)} → ${EventLog.channel(f)}")
        }
        if (f > 0) groupFreq = f
    }

    private fun deviceAlerts(now: Map<String, String>) {
        val joined = now.keys - knownDevices.keys
        val left = knownDevices.keys - now.keys
        if (joined.isEmpty() && left.isEmpty()) return
        val t = System.currentTimeMillis()
        for (mac in joined) {
            joinedAt[mac] = t
            log.add(this, "${now[mac]?.takeIf { it.isNotBlank() } ?: mac} joined · ${now.size} on now")
        }
        for (mac in left) {
            val was = joinedAt.remove(mac)?.let { " · was on ${EventLog.ago(t - it)}" } ?: ""
            log.add(this, "LEFT · ${knownDevices[mac]?.takeIf { it.isNotBlank() } ?: mac}$was · " +
                "${EventLog.channel(groupFreq)} · ${EventLog.screen(this)}")
        }
        if (!prefs(this).getBoolean("device_alerts", true)) return
        fun label(mac: String, name: String?) = name?.takeIf { it.isNotBlank() } ?: "A device"
        val title = when {
            joined.isNotEmpty() -> "${label(joined.first(), now[joined.first()])} connected"
            else -> "${label(left.first(), knownDevices[left.first()])} disconnected"
        }
        alert(DEVICE_ALERT_ID, title, "${now.size} device${if (now.size == 1) "" else "s"} on SmukNet", autoDismiss = true)
    }

    private fun flushUsage() {
        val total = stats.down.get() + stats.up.get()
        val delta = total - flushedBytes
        if (delta > 0) {
            Usage.add(this, delta)
            flushedBytes = total
        }
    }

    /** Warn at 80 % and 100 % of the monthly limit (once each per month); optionally stop at 100 %. */
    private fun checkLimit() {
        val limit = Usage.limitBytes(this)
        if (limit <= 0) return
        val used = Usage.cycleTotal(this)
        val cycle = Usage.cycleStart(this).toString()
        val p = prefs(this)
        if (used >= limit) {
            if (p.getString("warned100", "") != cycle) {
                p.edit().putString("warned100", cycle).putString("warned80", cycle).apply()
                val stop = p.getBoolean("limit_stop", false)
                alert(LIMIT_ALERT_ID, "Data limit reached", "${Usage.fmt(used)} of ${Usage.fmt(limit)} used this month" +
                    if (stop) " — sharing stopped" else "", autoDismiss = false)
                if (stop) { stopReason = "data limit reached"; stopSelf() }
            } else if (p.getBoolean("limit_stop", false)) { stopReason = "data limit reached"; stopSelf() }
        } else if (used >= limit * 8 / 10 && p.getString("warned80", "") != cycle) {
            p.edit().putString("warned80", cycle).apply()
            alert(LIMIT_ALERT_ID, "80% of your data limit used", "${Usage.fmt(used)} of ${Usage.fmt(limit)} this month", autoDismiss = false)
        }
    }

    /** Stop when nobody's used it for a while, or when the battery gets low (not while charging). */
    private fun checkAutoStop() {
        val p = prefs(this)
        val idleMin = p.getInt("idle_stop_min", 0)
        val now = System.currentTimeMillis()
        if (stats.conns.get() > 0) lastClientAt = now
        if (idleMin > 0 && clients == 0 && stats.conns.get() == 0 && now - lastClientAt > idleMin * 60_000L) {
            alert(STOP_ALERT_ID, "Sharing stopped", "No devices for $idleMin minutes", autoDismiss = false)
            stopReason = "auto-stop: no devices for $idleMin min"
            stopSelf()
            return
        }
        val batteryMin = p.getInt("battery_stop", 0)
        if (batteryMin > 0) {
            val bm = getSystemService(BatteryManager::class.java)
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (!bm.isCharging && level in 1..batteryMin) {
                alert(STOP_ALERT_ID, "Sharing stopped", "Battery at $level%", autoDismiss = false)
                stopReason = "auto-stop: battery at $level%"
                stopSelf()
            }
        }
    }

    private fun alert(id: Int, title: String, text: String, autoDismiss: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(ALERTS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(ALERTS, "Sharing alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Devices connecting/disconnecting, data limit, auto-stop"
                }
            )
        }
        val b = Notification.Builder(this, ALERTS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        if (autoDismiss) b.setTimeoutAfter(8000)
        try { nm.notify(id, b.build()) } catch (_: Exception) {}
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
            // low-latency mode: keep the radio awake while the connection is in use.
            // Otherwise ping is only measured while SmukNet's screen is open, just to show it.
            if (!active || (!lowLat && !uiVisible)) {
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
            Thread.sleep(if (lowLat) 500 else 2000)
        }
        sock?.close()
    }

    private fun fail(msg: String) {
        state = "Error: $msg"
        stopReason = "error: $msg"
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
        if (running) log.add(this, "sharing stopped · ${stopReason.ifEmpty { "app closed or Android stopped it" }}")
        screenRx?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        screenRx = null
        stopping = true
        running = false
        flushUsage()
        servers.forEach { it.stop() }
        servers.clear()
        // close connections that are still open too, or they'd keep waking the mobile radio after stopping
        devices.closeAll()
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
        devices.clear()
        wifiDevices = emptyList()
        clearPings()
        netType = ""
        main.removeCallbacksAndMessages(null)
        SmukWidget.updateAll(this)
        Tiles.refresh(this)
        super.onDestroy()
    }
}
