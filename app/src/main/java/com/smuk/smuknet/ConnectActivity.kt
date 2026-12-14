package com.smuk.smuknet

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.LocationManager
import android.net.VpnService
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** The other side: pick a nearby phone that's sharing with SmukNet and get internet from it. */
class ConnectActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var col: LinearLayout
    private lateinit var power: PowerButton
    private lateinit var statusLine: TextView
    private lateinit var listCard: LinearLayout
    private lateinit var listBox: LinearLayout
    private lateinit var listHint: TextView
    private lateinit var liveCard: LinearLayout
    private lateinit var pingBig: TextView
    private lateinit var pingSub: TextView
    private lateinit var graph: PingGraph
    private lateinit var liveStats: TextView
    private lateinit var logCard: LinearLayout
    private lateinit var logText: TextView
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastT = 0L
    private var lastScanAsk = 0L
    private var shownList = ""
    private var pendingSsid: String? = null
    private var scanReceiver: BroadcastReceiver? = null

    private fun dp(v: Int) = Ui.dp(this, v.toFloat())

    private fun text(size: Float, color: Int = Ui.TEXT, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun card(title: String?): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.round(Ui.CARD, dp(20).toFloat(), dp(1), Ui.STROKE)
        setPadding(dp(18), dp(16), dp(18), dp(16))
        if (title != null) addView(text(12f, Ui.DIM, true).apply {
            text = title.uppercase()
            letterSpacing = 0.08f
            setPadding(0, 0, 0, dp(8))
        })
        col.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Ui.BG)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(22f, Ui.DIM).apply {
            text = "‹ "
            setOnClickListener { finish() }
        })
        header.addView(text(26f, Ui.TEXT, true).apply { text = "Connect" })
        col.addView(header)
        col.addView(text(14f, Ui.DIM).apply {
            text = "Get internet from another phone that's sharing with SmukNet. Games & UDP included."
        })

        power = PowerButton(this).apply { setOnClickListener { onPower() } }
        col.addView(power, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        statusLine = text(15f, Ui.DIM).apply { gravity = Gravity.CENTER }
        col.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        // nearby phones
        listCard = card("Nearby SmukNet phones").apply {
            addView(TextView(this@ConnectActivity).apply {
                text = "▣  Scan QR code"
                textSize = 16f
                setTextColor(android.graphics.Color.WHITE)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = Ui.round(Ui.BLUE, dp(14).toFloat())
                setPadding(0, dp(14), 0, dp(14))
                setOnClickListener { scanQr() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            listBox = LinearLayout(this@ConnectActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(listBox)
            listHint = text(13f, Ui.DIM).apply { setPadding(0, dp(8), 0, 0) }
            addView(listHint)
            addView(text(14f, Ui.BLUE, true).apply {
                text = "↻  Scan again"
                setPadding(0, dp(12), 0, 0)
                setOnClickListener { scan(force = true) }
            })
        }

        // live
        liveCard = card("Ping through the other phone").apply {
            val row = LinearLayout(this@ConnectActivity).apply { gravity = Gravity.BOTTOM }
            pingBig = text(38f, Ui.TEXT, true)
            pingSub = text(14f, Ui.DIM).apply { setPadding(dp(12), 0, 0, dp(8)) }
            row.addView(pingBig)
            row.addView(pingSub)
            addView(row)
            graph = PingGraph(this@ConnectActivity)
            addView(graph, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            liveStats = text(14f, Ui.DIM).apply { setPadding(0, dp(10), 0, 0) }
            addView(liveStats)
        }

        // connection log
        logCard = card("Connection log").apply {
            logText = text(12f, Ui.DIM).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            addView(logText)
            val row = LinearLayout(this@ConnectActivity).apply { setPadding(0, dp(10), 0, 0) }
            row.addView(text(13f, Ui.BLUE, true).apply {
                text = "Share log"
                setOnClickListener { shareLog() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text(13f, Ui.BLUE, true).apply {
                text = "Clear log"
                setOnClickListener {
                    ClientVpnService.clearLog(this@ConnectActivity)
                    refresh()
                }
            })
            addView(row)
        }

        col.addView(text(12f, Ui.DIM).apply {
            text = "If the connection drops you get a notification and it reconnects by itself. " +
                "This phone's own Wi-Fi may disconnect while connected."
            setPadding(dp(4), dp(16), dp(4), 0)
        })

        setContentView(scroll)
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars())
                top = b.top
                bottom = b.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            col.setPadding(dp(18), top + dp(12), dp(18), bottom + dp(24))
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        ClientVpnService.uiVisible = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) = showList()
        }
        val f = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(r, f)
        scanReceiver = r
        if (!ClientVpnService.running) {
            if (hasWifiPerms()) scan(force = false) else askPerms(3)
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        ClientVpnService.uiVisible = false
        ui.removeCallbacks(tick)
        scanReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        scanReceiver = null
    }

    private val tick = Runnable { refresh() }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------ permissions
    private fun wifiPerm() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
    else Manifest.permission.ACCESS_FINE_LOCATION

    private fun hasWifiPerms() = checkSelfPermission(wifiPerm()) == PackageManager.PERMISSION_GRANTED

    private fun askPerms(code: Int) {
        val need = mutableListOf(wifiPerm())
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) onPerms(code) else requestPermissions(missing.toTypedArray(), code)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasWifiPerms()) onPerms(requestCode)
        else toast("SmukNet needs the Nearby devices permission to find the other phone")
    }

    private fun onPerms(code: Int) {
        if (code == 3) scan(force = true) else askVpn()
    }

    // ------------------------------------------------------------ the list
    private fun scan(force: Boolean) {
        if (!hasWifiPerms()) {
            askPerms(3)
            return
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (!wm.isWifiEnabled) {
            listHint.text = "Wi-Fi is off — turn it on to see nearby phones."
            return
        }
        val now = System.currentTimeMillis()
        // Android only allows a few scans per 2 minutes; results from its own scans show up too
        if (force || now - lastScanAsk > 30_000) {
            lastScanAsk = now
            @Suppress("DEPRECATION")
            val ok = wm.startScan()
            if (force && !ok) toast("Android limits scans — the list still updates by itself")
        }
        showList()
    }

    private fun signal(level: Int) = ((level + 100) * 2).coerceIn(0, 100)

    @Suppress("DEPRECATION")
    private fun ssidOf(r: ScanResult): String =
        if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.removeSurrounding("\"") ?: "" else r.SSID ?: ""

    private fun showList() {
        if (!hasWifiPerms()) return
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        val results = try { wm.scanResults } catch (_: SecurityException) { emptyList() }
        val best = HashMap<String, ScanResult>()
        for (r in results) {
            val s = ssidOf(r)
            if (!s.startsWith(TetherService.NAME_PREFIX)) continue
            val cur = best[s]
            if (cur == null || r.level > cur.level) best[s] = r
        }
        val phones = best.values.sortedByDescending { it.level }
        val key = phones.joinToString("|") { ssidOf(it) + signal(it.level) / 10 }
        if (key == shownList) return // nothing changed: don't redraw under the user's finger
        shownList = key
        listBox.removeAllViews()
        val prefs = TetherService.prefs(this)
        val lastSsid = prefs.getString("client_ssid", "") ?: ""
        for (r in phones) {
            val s = ssidOf(r)
            val saved = prefs.getString("pw_$s", null) != null
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = Ui.round(0xFF0F141A.toInt(), dp(14).toFloat(), dp(1), if (s == lastSsid) Ui.BLUE else Ui.STROKE)
                setOnClickListener { pick(s) }
                setOnLongClickListener { forget(s); true }
            }
            val sig = signal(r.level)
            row.addView(text(18f, Ui.pingColor(if (sig > 60) 10 else if (sig > 35) 70 else 200), true).apply {
                text = when {
                    sig > 75 -> "▂▄▆█"
                    sig > 50 -> "▂▄▆_"
                    sig > 25 -> "▂▄__"
                    else -> "▂___"
                }
                setPadding(0, 0, dp(12), 0)
            })
            val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            names.addView(text(17f, Ui.TEXT, true).apply { text = ClientVpnService.shortName(s) })
            val band = if (r.frequency > 4900) "5 GHz" else "2.4 GHz"
            names.addView(text(12f, Ui.DIM).apply {
                text = "$band · $sig%" + (if (saved) " · password saved" else "") + (if (s == lastSsid) " · last used" else "")
            })
            row.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text(22f, Ui.DIM).apply { text = "›" })
            listBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        listHint.text = when {
            phones.isNotEmpty() -> "Tap a phone to connect. Long-press to forget its password."
            Build.VERSION.SDK_INT < 33 && !locationOn() -> "Turn on Location — older Android needs it to see nearby Wi-Fi."
            else -> "No SmukNet phone nearby yet. On the other phone, open SmukNet and tap the big button."
        }
    }

    private fun locationOn() = try {
        getSystemService(LocationManager::class.java).isLocationEnabled
    } catch (_: Exception) {
        true
    }

    private fun pick(ssid: String) {
        if (ClientVpnService.running) return
        if (TetherService.running) {
            toast("This phone is sharing right now — stop sharing first")
            return
        }
        val prefs = TetherService.prefs(this)
        val known = prefs.getString("pw_$ssid", null) ?: prefs.getString("client_pass", "") ?: ""
        val edit = EditText(this).apply {
            setSingleLine()
            setText(known)
            setSelection(known.length)
            hint = "password shown on the other phone"
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val show = CheckBox(this).apply {
            text = "Show password"
            setOnCheckedChangeListener { _, c ->
                edit.inputType = InputType.TYPE_CLASS_TEXT or
                    (if (c) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                edit.setSelection(edit.text.length)
            }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(edit)
            addView(show)
        }
        AlertDialog.Builder(this)
            .setTitle(ClientVpnService.shortName(ssid))
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val pw = edit.text.toString()
                if (pw.length !in 8..63) {
                    toast("Passwords are 8–63 characters")
                    return@setPositiveButton
                }
                prefs.edit().putString("pw_$ssid", pw).putString("client_pass", pw).putString("client_ssid", ssid).apply()
                pendingSsid = ssid
                askPerms(4)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Scan the QR on the sharing phone: saves its name + password and connects right away. */
    private fun scanQr() {
        if (ClientVpnService.running) return
        if (TetherService.running) {
            toast("This phone is sharing right now — stop sharing first")
            return
        }
        Qr.scan(this, onWifi = { ssid, pw ->
            if (pw.length !in 8..63) {
                toast("That QR code has no usable password")
            } else {
                TetherService.prefs(this).edit()
                    .putString("pw_$ssid", pw).putString("client_pass", pw).putString("client_ssid", ssid).apply()
                pendingSsid = ssid
                shownList = ""
                toast("Connecting to ${ClientVpnService.shortName(ssid)}…")
                askPerms(4)
            }
        }, onError = { toast(it) })
    }

    private fun shareLog() {
        val entries = ClientVpnService.connectionLog(this)
        if (entries.isEmpty()) {
            toast("Log is empty — connect and let it run a bit first")
            return
        }
        val header = "SmukNet ${packageManager.getPackageInfo(packageName, 0).versionName} · " +
            "${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}\n" +
            "newest first:\n\n"
        val text = header + entries.joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "SmukNet connection log")
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Share SmukNet log"))
    }

    private fun forget(ssid: String) {
        AlertDialog.Builder(this)
            .setTitle("Forget ${ClientVpnService.shortName(ssid)}?")
            .setMessage("Removes the saved password for this phone.")
            .setPositiveButton("Forget") { _, _ ->
                TetherService.prefs(this).edit().remove("pw_$ssid").apply()
                shownList = ""
                showList()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ connecting
    private fun onPower() {
        if (ClientVpnService.running) {
            startService(Intent(this, ClientVpnService::class.java).setAction(ClientVpnService.ACTION_STOP))
            return
        }
        // big button = reconnect to the last phone
        val last = TetherService.prefs(this).getString("client_ssid", "") ?: ""
        if (last.isEmpty()) toast("Pick a phone from the list below")
        else pick(last)
    }

    private fun askVpn() {
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (!wm.isWifiEnabled) {
            toast("Turn Wi-Fi on first")
            startActivity(Intent(Settings.Panel.ACTION_WIFI))
            return
        }
        val consent = VpnService.prepare(this)
        if (consent != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(consent, 7)
        } else go()
    }

    @Deprecated("Activity result for the VPN consent dialog")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7) {
            if (resultCode == RESULT_OK) go() else toast("SmukNet needs the VPN permission to route this phone's apps")
        }
    }

    private fun go() {
        val s = pendingSsid ?: TetherService.prefs(this).getString("client_ssid", "") ?: return
        startForegroundService(
            Intent(this, ClientVpnService::class.java)
                .setAction(ClientVpnService.ACTION_START)
                .putExtra(ClientVpnService.EXTRA_SSID, s)
        )
        refresh()
    }

    // ------------------------------------------------------------ live state
    private fun bytes(b: Long) = when {
        b < 1_048_576 -> "%.0f KB".format(b / 1024.0)
        b < 1_073_741_824 -> "%.1f MB".format(b / 1_048_576.0)
        else -> "%.2f GB".format(b / 1_073_741_824.0)
    }

    private fun refresh() {
        val on = ClientVpnService.running
        val st = ClientVpnService.state
        val connected = on && st == "On"
        val err = !on && st.startsWith("Error")
        val name = ClientVpnService.shortName(ClientVpnService.hostSsid)
        power.state = when {
            connected -> 2
            on -> 1
            err -> 3
            else -> 0
        }
        val last = TetherService.prefs(this).getString("client_ssid", "") ?: ""
        power.label = if (connected) "ON" else if (on) "…" else "START"
        power.sub = when {
            connected -> "tap to disconnect"
            on -> "tap to cancel"
            last.isNotEmpty() -> "connect to ${ClientVpnService.shortName(last)}"
            else -> "pick a phone below"
        }
        statusLine.text = when {
            connected -> "Online through $name" + (if (ClientVpnService.drops > 0) " · reconnected ${ClientVpnService.drops}×" else "")
            on -> st
            err -> st.removePrefix("Error: ")
            else -> "Off"
        }
        statusLine.setTextColor(if (err) Ui.RED else Ui.DIM)
        listCard.visibility = if (on) View.GONE else View.VISIBLE
        if (!on && hasWifiPerms()) {
            if (System.currentTimeMillis() - lastScanAsk > 30_000) scan(force = false) else showList()
        }

        liveCard.visibility = if (connected) View.VISIBLE else View.GONE
        if (connected) {
            val p = ClientVpnService.pingMs
            pingBig.text = if (p >= 0) "$p ms" else "—"
            pingBig.setTextColor(if (p >= 0) Ui.pingColor(p) else Ui.DIM)
            val j = ClientVpnService.jitterMs
            pingSub.text = "jitter ${if (j >= 0) "$j ms" else "—"} · loss ${ClientVpnService.lossPct}%"
            graph.set(ClientVpnService.pingHistory())
            val s = ClientVpnService.tunnelStats()
            if (s != null && s.size >= 4) {
                val now = System.currentTimeMillis()
                val tx = s[1]
                val rx = s[3]
                var speed = ""
                if (lastT > 0 && lastRx in 0..rx && now > lastT) {
                    val dt = (now - lastT) / 1000.0
                    speed = "↓ ${bytes(((rx - lastRx) / dt).toLong())}/s   ↑ ${bytes(((tx - lastTx) / dt).toLong().coerceAtLeast(0))}/s\n"
                }
                lastRx = rx
                lastTx = tx
                lastT = now
                val mins = (System.currentTimeMillis() - ClientVpnService.connectedSince) / 60_000
                liveStats.text = speed + "Used ${bytes(rx + tx)} · connected ${mins} min"
            }
        } else {
            lastT = 0
            lastRx = -1
        }
        val entries = ClientVpnService.connectionLog(this)
        logCard.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        logText.text = entries.take(15).joinToString("\n")
        ui.removeCallbacks(tick)
        ui.postDelayed(tick, 1000)
    }
}
