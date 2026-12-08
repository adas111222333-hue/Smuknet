package com.smuk.smuknet

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.VpnService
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
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** The other side: get internet from a phone that's sharing with SmukNet. */
class ConnectActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var col: LinearLayout
    private lateinit var power: PowerButton
    private lateinit var statusLine: TextView
    private lateinit var nameEdit: EditText
    private lateinit var passEdit: EditText
    private lateinit var liveCard: LinearLayout
    private lateinit var pingBig: TextView
    private lateinit var pingSub: TextView
    private lateinit var graph: PingGraph
    private lateinit var liveStats: TextView
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastT = 0L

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

    private fun edit(value: String, hint: String, mono: Boolean = false) = EditText(this).apply {
        setSingleLine()
        setText(value)
        this.hint = hint
        setTextColor(Ui.TEXT)
        setHintTextColor(Ui.DIM)
        textSize = 16f
        if (mono) typeface = Typeface.MONOSPACE
        background = Ui.round(0xFF0F141A.toInt(), dp(12).toFloat(), dp(1), Ui.STROKE)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = TetherService.prefs(this)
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

        power = PowerButton(this).apply { setOnClickListener { onToggle() } }
        col.addView(power, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        statusLine = text(15f, Ui.DIM).apply { gravity = Gravity.CENTER }
        col.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        card("Host phone").apply {
            addView(text(13f, Ui.DIM).apply {
                text = "Wi-Fi name — leave empty to join any SmukNet nearby"
                setPadding(0, 0, 0, dp(4))
            })
            nameEdit = edit(prefs.getString("client_name", "") ?: "", "${TetherService.NAME_PREFIX}…")
            addView(nameEdit)
            addView(text(13f, Ui.DIM).apply { text = "Password (shown on the other phone)"; setPadding(0, dp(12), 0, dp(4)) })
            passEdit = edit(prefs.getString("client_pass", "") ?: "", "password", true).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            addView(passEdit)
        }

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

        col.addView(text(12f, Ui.DIM).apply {
            text = "Android asks to connect to the other phone the first time, and asks once to allow " +
                "SmukNet's VPN. This phone's own Wi-Fi may disconnect while connected."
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
        refresh()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private val tick = Runnable { refresh() }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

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
        power.state = when {
            connected -> 2
            on -> 1
            err -> 3
            else -> 0
        }
        power.label = if (connected) "ON" else if (on) "…" else "START"
        power.sub = if (connected) "tap to disconnect" else if (on) "connecting" else "tap to connect"
        statusLine.text = when {
            connected -> "Online through the other phone"
            on -> st
            err -> st.removePrefix("Error: ")
            else -> "Off"
        }
        statusLine.setTextColor(if (err) Ui.RED else Ui.DIM)
        nameEdit.isEnabled = !on
        passEdit.isEnabled = !on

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
                if (lastT > 0 && lastRx >= 0 && now > lastT) {
                    val dt = (now - lastT) / 1000.0
                    speed = "↓ ${bytes(((rx - lastRx) / dt).toLong().coerceAtLeast(0))}/s   " +
                        "↑ ${bytes(((tx - lastTx) / dt).toLong().coerceAtLeast(0))}/s\n"
                }
                lastRx = rx
                lastTx = tx
                lastT = now
                liveStats.text = speed + "Used ${bytes(rx + tx)} this session"
            }
        } else {
            lastT = 0
            lastRx = -1
        }
        ui.removeCallbacks(tick)
        ui.postDelayed(tick, 1000)
    }

    private fun onToggle() {
        if (ClientVpnService.running) {
            startService(Intent(this, ClientVpnService::class.java).setAction(ClientVpnService.ACTION_STOP))
            return
        }
        if (TetherService.running) {
            toast("This phone is sharing right now — stop sharing first")
            return
        }
        val name = nameEdit.text.toString().trim()
        val pass = passEdit.text.toString()
        if (pass.length !in 8..63) {
            toast("Type the password shown on the other phone")
            return
        }
        TetherService.prefs(this).edit().putString("client_name", name).putString("client_pass", pass).apply()

        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need += Manifest.permission.NEARBY_WIFI_DEVICES
            need += Manifest.permission.POST_NOTIFICATIONS
        } else {
            need += Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 2)
            return
        }
        askVpn()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val wifiPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(wifiPerm) == PackageManager.PERMISSION_GRANTED) askVpn()
        else toast("SmukNet needs the Nearby devices permission to find the other phone")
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
        startForegroundService(Intent(this, ClientVpnService::class.java).setAction(ClientVpnService.ACTION_START))
        refresh()
    }
}
