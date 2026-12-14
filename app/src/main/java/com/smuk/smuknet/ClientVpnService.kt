package com.smuk.smuknet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import hev.htproxy.TProxyService
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.min

/**
 * "Get internet from another phone": joins the host phone's SmukNet Wi-Fi Direct network
 * and makes a VPN on this phone that sends everything — TCP and UDP — to the host's
 * SOCKS5 server (hev-socks5-tunnel, same engine as the laptop side). Games work too.
 *
 * If the link drops, the VPN stays up (apps wait instead of leaking onto this phone's own
 * data), an alert goes out, and it reconnects by itself.
 */
class ClientVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.smuk.smuknet.CLIENT_START"
        const val ACTION_STOP = "com.smuk.smuknet.CLIENT_STOP"
        const val EXTRA_SSID = "ssid"
        const val HOST = "192.168.49.1"
        private const val CHANNEL = "smuknet_client"
        private const val ALERTS = "smuknet_alerts"
        private const val NOTIF_ID = 2
        private const val ALERT_ID = 3
        private const val MAX_ATTEMPTS = 30 // ≈ 6 minutes of trying

        @Volatile var running = false
        @Volatile var state = "Off"
        @Volatile var hostSsid = ""
        @Volatile var pingMs = -1
        @Volatile var jitterMs = -1
        @Volatile var lossPct = 0
        @Volatile var drops = 0
        @Volatile var connectedSince = 0L
        /** Connect screen is open — ping through the host is only measured then. */
        @Volatile var uiVisible = false
        @Volatile private var tunnelUp = false
        private val history = ArrayDeque<Int>()

        // ---- connection log: why each drop happened, so it can be tracked down
        private val log = ArrayDeque<String>()
        private var logLoaded = false
        private val stamp = DateTimeFormatter.ofPattern("MMM d HH:mm:ss")

        private fun loadLog(c: Context) {
            if (logLoaded) return
            logLoaded = true
            (TetherService.prefs(c).getString("droplog", "") ?: "").split('\n').filter { it.isNotBlank() }
                .forEach { log.addLast(it) }
        }

        fun addLog(c: Context, line: String) = synchronized(log) {
            loadLog(c)
            log.addLast("${LocalDateTime.now().format(stamp)} · $line")
            while (log.size > 40) log.removeFirst()
            TetherService.prefs(c).edit().putString("droplog", log.joinToString("\n")).apply()
        }

        /** Newest first. */
        fun connectionLog(c: Context): List<String> = synchronized(log) {
            loadLog(c)
            log.toList().asReversed()
        }

        fun clearLog(c: Context) = synchronized(log) {
            log.clear()
            logLoaded = true
            TetherService.prefs(c).edit().remove("droplog").apply()
        }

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

        /** "DIRECT-sm-SmukNet" → "SmukNet" */
        fun shortName(ssid: String) = ssid.removePrefix(TetherService.NAME_PREFIX).ifEmpty { ssid }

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
    @Volatile private var gen = 0 // bumps whenever the link changes; old helper threads see it and quit
    private var ssid = ""
    private var pass = ""
    private var attempt = 0
    private var everConnected = false
    private var linkUpAt = 0L   // when the current link came up
    private var lostAt = 0L     // when it last dropped
    @Volatile private var lastRssi = Int.MIN_VALUE
    @Volatile private var lastFreq = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (running) addLog(this, "stopped by you")
            shutdown(null)
            return START_NOT_STICKY
        }
        val prefs = TetherService.prefs(this)
        ssid = intent?.getStringExtra(EXTRA_SSID) ?: prefs.getString("client_ssid", "") ?: ""
        pass = prefs.getString("pw_$ssid", null) ?: prefs.getString("client_pass", "") ?: ""
        startForeground(NOTIF_ID, statusNotification("Connecting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (ssid.isEmpty()) {
            shutdown("Pick a phone from the list first")
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            stopping = false
            everConnected = false
            attempt = 0
            drops = 0
            hostSsid = ssid
            clearPings()
            nm().cancel(ALERT_ID)
            requestWifi()
            SmukWidget.updateAll(this)
            Tiles.refresh(this)
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------ joining the host's Wi-Fi
    private fun requestWifi() {
        if (stopping) return
        state = if (everConnected) "Reconnecting to ${shortName(ssid)}…" else "Joining ${shortName(ssid)}…"
        updateStatus()
        netCb?.let { try { cm?.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
        val spec = try {
            // exact name: after the first "allow", Android reconnects without asking again
            WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build()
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
                main.post { if (netCb === this) onWifi(network) }
            }

            override fun onUnavailable() {
                main.post { if (netCb === this) linkDown("not found") }
            }

            override fun onLost(network: Network) {
                main.post { if (netCb === this && network == wifiNet) linkDown("lost") }
            }
        }
        netCb = cb
        val cm = getSystemService(ConnectivityManager::class.java).also { this.cm = it }
        try {
            cm.requestNetwork(req, cb, 30_000)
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
        val myGen = ++gen
        thread {
            var ok = false
            for (i in 0 until 10) {
                if (stopping || gen != myGen) return@thread
                ok = hostAnswers(2000)
                if (ok) break
                Thread.sleep(700)
            }
            main.post {
                if (stopping || gen != myGen) return@post
                if (ok) tunnelReady() else linkDown("SmukNet isn't answering on the host phone")
            }
        }
    }

    private fun hostAnswers(timeout: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(HOST, TetherService.SOCKS_PORT), timeout)
            s.soTimeout = timeout
            s.getOutputStream().write(byteArrayOf(5, 1, 0))
            val r = ByteArray(2)
            s.getInputStream().read(r) == 2 && r[0].toInt() == 5 && r[1].toInt() == 0
        }
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------ the tunnel
    private fun tunnelReady() {
        if (pfd == null) { // first time: make the VPN (it stays up across reconnects)
            val b = Builder()
                .setSession("SmukNet")
                .setMtu(8500)
                .addAddress("198.18.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
            // Tell Android this VPN runs over the host's Wi-Fi. Without it the VPN looks like it has
            // no Wi-Fi/mobile network under it, and apps that check "am I on Wi-Fi or mobile data?"
            // (YouTube, Play Store…) say "offline" even though everything works.
            wifiNet?.let { b.setUnderlyingNetworks(arrayOf(it)) }
            try {
                b.addDisallowedApplication(packageName) // the tunnel's own traffic must not loop into itself
            } catch (_: Exception) {
            }
            pfd = try {
                b.establish()
            } catch (_: Exception) {
                null
            }
            if (pfd == null) {
                shutdown("VPN permission was not given")
                return
            }
        }
        if (!tunnelUp) {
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
                TProxyService.TProxyStartService(conf.absolutePath, pfd!!.fd)
            } catch (_: Throwable) {
                false
            }
            if (!started) {
                shutdown("The tunnel didn't start")
                return
            }
            tunnelUp = true
        }
        // after a reconnect the host's Wi-Fi is a new network object: point the VPN at it
        wifiNet?.let { try { setUnderlyingNetworks(arrayOf(it)) } catch (_: Exception) {} }
        val wasReconnect = everConnected
        // grab signal + channel right away so the log line has them
        (wifiNet?.let { try { cm?.getNetworkCapabilities(it) } catch (_: Exception) { null } }?.transportInfo as? WifiInfo)?.let {
            lastRssi = it.rssi
            lastFreq = it.frequency
        }
        if (wasReconnect && lostAt > 0) addLog(this, "back after ${(System.currentTimeMillis() - lostAt) / 1000}s · ${linkInfo()}")
        else if (!wasReconnect) addLog(this, "connected to ${shortName(ssid)} · ${linkInfo()}")
        linkUpAt = System.currentTimeMillis()
        everConnected = true
        attempt = 0
        state = "On"
        if (connectedSince == 0L || !wasReconnect) connectedSince = System.currentTimeMillis()
        if (wasReconnect) alert("Back online", "Reconnected to ${shortName(ssid)}", autoDismiss = true)
        updateStatus()
        SmukWidget.updateAll(this)
        Tiles.refresh(this)
        val myGen = gen
        thread(name = "client-health", isDaemon = true) { healthLoop(myGen) }
        thread(name = "client-ping", isDaemon = true) { pingLoop(myGen) }
    }

    private fun stopTunnel() {
        if (tunnelUp) {
            tunnelUp = false
            try { TProxyService.TProxyStopService() } catch (_: Throwable) {}
        }
    }

    /** The host's Wi-Fi can look "connected" while the host isn't reachable — catch that too. */
    private fun healthLoop(myGen: Int) {
        var fails = 0
        while (!stopping && gen == myGen) {
            Thread.sleep(2000)
            if (stopping || gen != myGen) return
            val net = wifiNet
            val caps = net?.let { try { cm?.getNetworkCapabilities(it) } catch (_: Exception) { null } }
            (caps?.transportInfo as? WifiInfo)?.let {
                lastRssi = it.rssi
                lastFreq = it.frequency
            }
            fails = if (hostAnswers(1500)) 0 else fails + 1
            // Wi-Fi still connected: give the host ~12 s before rejoining (a full rejoin is what
            // makes apps notice). Wi-Fi gone: don't wait.
            val wifiUp = caps != null
            if (fails >= (if (wifiUp) 6 else 2)) {
                main.post { if (gen == myGen) linkDown(if (wifiUp) "host stopped answering" else "lost") }
                return
            }
        }
    }

    private fun linkInfo(): String {
        val sig = if (lastRssi == Int.MIN_VALUE) "?" else "${((lastRssi + 100) * 2).coerceIn(0, 100)}%"
        return "signal $sig · ${EventLog.channel(lastFreq)}"
    }

    /** Is this tablet also on some other Wi-Fi network with internet? (can fight over the radio) */
    @Suppress("DEPRECATION")
    private fun ownWifiOn(): Boolean = try {
        val cm = cm
        cm != null && cm.allNetworks.any { n ->
            n != wifiNet && cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Ping through the host to the internet (tiny DNS query to the host phone, which asks 1.1.1.1).
     * Only while the Connect screen is open — it's just for showing.
     */
    private fun pingLoop(myGen: Int) {
        val q = byteArrayOf(0x56, 0x78, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1)
        val host = InetAddress.getByName(HOST)
        val buf = ByteArray(512)
        var tick = 0
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 1500
                while (!stopping && gen == myGen) {
                    if (!uiVisible) {
                        Thread.sleep(1000)
                        continue
                    }
                    try {
                        val t = System.nanoTime()
                        s.send(DatagramPacket(q, q.size, host, TetherService.DNS_PORT))
                        s.receive(DatagramPacket(buf, buf.size))
                        addPing(((System.nanoTime() - t) / 1_000_000).toInt())
                    } catch (_: SocketTimeoutException) {
                        addPing(-1)
                    }
                    if (++tick % 3 == 0) main.post { updateStatus() }
                    Thread.sleep(1000)
                }
            }
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ losing the link
    private fun linkDown(reason: String) {
        if (stopping) return
        gen++
        wifiNet = null
        try { cm?.bindProcessToNetwork(null) } catch (_: Exception) {}
        if (!everConnected) {
            // never got online: wrong password, out of range, or the "connect?" prompt was cancelled
            shutdown(
                if (reason == "not found") "Couldn't join ${shortName(ssid)} — wrong password, too far, or cancelled"
                else reason.replaceFirstChar { it.uppercase() }
            )
            return
        }
        stopTunnel() // the VPN itself stays up, so apps wait instead of using this phone's own data
        clearPings()
        val why = when (reason) {
            "lost" -> "Android dropped the Wi-Fi link"
            "not found" -> "couldn't see the host"
            "host stopped answering" -> "host stopped answering (Wi-Fi still up)"
            else -> reason
        }
        if (attempt == 0) {
            drops++
            lostAt = System.currentTimeMillis()
            val up = (lostAt - linkUpAt) / 1000
            addLog(this, "DROP · $why · was up ${up / 60}m ${up % 60}s · ${linkInfo()} · ${EventLog.screen(this)}" +
                (if (ownWifiOn()) " · tablet also on its own Wi-Fi" else ""))
            alert("Lost connection to ${shortName(ssid)}", "$why — reconnecting…", autoDismiss = false)
        } else if (reason != "not found") {
            addLog(this, "retry failed · $why")
        }
        attempt++
        if (attempt > MAX_ATTEMPTS) {
            alert("Couldn't reconnect to ${shortName(ssid)}", "Is SmukNet still sharing on the other phone?",
                autoDismiss = false, tryAgain = true)
            shutdown("Lost ${shortName(ssid)} and couldn't reconnect")
            return
        }
        state = "Reconnecting to ${shortName(ssid)}…"
        updateStatus()
        SmukWidget.updateAll(this)
        Tiles.refresh(this)
        main.postDelayed({ requestWifi() }, min(1000L * attempt, 10_000L))
    }

    private fun shutdown(error: String?) {
        if (stopping && !running) return
        if (running && error != null) addLog(this, "stopped · $error")
        stopping = true
        gen++
        stopTunnel()
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        try { cm?.bindProcessToNetwork(null) } catch (_: Exception) {}
        netCb?.let { try { cm?.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        netCb = null
        wifiNet = null
        running = false
        connectedSince = 0L
        clearPings()
        state = if (error != null) "Error: $error" else "Off"
        main.removeCallbacksAndMessages(null)
        if (error == null) nm().cancel(ALERT_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)
        SmukWidget.updateAll(this)
        Tiles.refresh(this)
        stopSelf()
    }

    override fun onRevoke() { // VPN turned off from Android's settings
        if (running) addLog(this, "STOPPED · VPN was turned off (another VPN took over, or Android settings)")
        shutdown(null)
        super.onRevoke()
    }

    override fun onDestroy() {
        if (running) {
            addLog(this, "STOPPED · Android closed SmukNet")
            shutdown(null)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------ notifications
    private fun nm(): NotificationManager {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "SmukNet connection", NotificationManager.IMPORTANCE_LOW))
        }
        if (nm.getNotificationChannel(ALERTS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(ALERTS, "Connection lost / back", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Tells you when the connection to the other phone drops and comes back"
                    enableVibration(true)
                }
            )
        }
        return nm
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 2, Intent(this, ConnectActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun statusNotification(text: String): Notification {
        nm()
        val stop = PendingIntent.getService(
            this, 3, Intent(this, ClientVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("SmukNet")
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Disconnect", stop).build())
            .build()
    }

    private fun alert(title: String, text: String, autoDismiss: Boolean, tryAgain: Boolean = false) {
        val b = Notification.Builder(this, ALERTS)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
        if (autoDismiss) b.setTimeoutAfter(6000)
        if (tryAgain) {
            val again = PendingIntent.getForegroundService(
                this, 4,
                Intent(this, ClientVpnService::class.java).setAction(ACTION_START).putExtra(EXTRA_SSID, ssid),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notif), "Try again", again).build())
        }
        try { nm().notify(ALERT_ID, b.build()) } catch (_: Exception) {}
    }

    private fun updateStatus() {
        if (!running || stopping) return
        val text = if (state == "On") {
            "Online through ${shortName(ssid)}" + (if (pingMs >= 0) " · ${pingMs} ms" else "")
        } else state
        try { nm().notify(NOTIF_ID, statusNotification(text)) } catch (_: Exception) {}
    }
}
