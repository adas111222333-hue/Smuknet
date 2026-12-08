package com.smuk.smuknet

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var col: LinearLayout
    private lateinit var power: PowerButton
    private lateinit var statusLine: TextView
    private lateinit var netChip: TextView
    private lateinit var wifiName: TextView
    private lateinit var wifiPass: TextView
    private lateinit var liveCard: LinearLayout
    private lateinit var pingBig: TextView
    private lateinit var pingSub: TextView
    private lateinit var graph: PingGraph
    private lateinit var liveStats: TextView
    private lateinit var batteryCard: LinearLayout
    private lateinit var wifiCard: LinearLayout

    // the phone's own Wi-Fi connection (not SmukNet's Wi-Fi Direct network)
    private val wifiNets = mutableSetOf<Network>()
    private val wifiConnected get() = synchronized(wifiNets) { wifiNets.isNotEmpty() }
    private var wifiCb: ConnectivityManager.NetworkCallback? = null
    private var pendingStart = false // went to disconnect Wi-Fi, start when back
    private var resumed = false
    private var showPass = false
    private var lastDown = 0L
    private var lastUp = 0L
    private var lastT = 0L

    // black screen
    private lateinit var cover: FrameLayout
    private lateinit var coverControls: LinearLayout
    private lateinit var coverStatus: TextView
    private lateinit var slider: UnlockSlider
    private var sleeping = false

    private fun dp(v: Int) = Ui.dp(this, v.toFloat())

    // ------------------------------------------------------------ building the screen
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

    private fun button(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(Color.WHITE)
        background = Ui.round(color, dp(14).toFloat())
        minHeight = dp(48)
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun switch(label: String, key: String, def: Boolean, onChange: () -> Unit = {}) = Switch(this).apply {
        text = label
        textSize = 15f
        setTextColor(Ui.TEXT)
        isChecked = TetherService.prefs(this@MainActivity).getBoolean(key, def)
        setPadding(0, dp(6), 0, dp(6))
        setOnCheckedChangeListener { _, c ->
            TetherService.prefs(this@MainActivity).edit().putBoolean(key, c).apply()
            onChange()
        }
    }

    private fun edit(value: String, mono: Boolean = false) = EditText(this).apply {
        setSingleLine()
        setText(value)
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
        val root = FrameLayout(this)
        root.addView(scroll)

        // header
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(28f, Ui.TEXT, true).apply { text = "SmukNet" }, LinearLayout.LayoutParams(0, -2, 1f))
        netChip = text(13f, Ui.TEXT, true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = Ui.round(Ui.STROKE, dp(12).toFloat())
            visibility = View.GONE
        }
        header.addView(netChip)
        col.addView(header)
        col.addView(text(14f, Ui.DIM).apply { text = "Phone data → laptop over Wi-Fi Direct. Games & UDP included." })

        // power
        power = PowerButton(this).apply { setOnClickListener { onToggle() } }
        col.addView(power, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        statusLine = text(15f, Ui.DIM).apply { gravity = Gravity.CENTER }
        col.addView(statusLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        // phone is on Wi-Fi
        wifiCard = card(null).apply {
            background = Ui.round(0xFF2A1F0A.toInt(), dp(20).toFloat(), dp(1), Ui.AMBER)
            addView(text(14f, Ui.AMBER).apply {
                text = "Your phone is also connected to a Wi-Fi network. SmukNet still uses mobile data, " +
                    "but the phone's Wi-Fi radio has to share time with that network, which can cause lag spikes."
            })
            addView(button("Disconnect phone Wi-Fi", Ui.AMBER) { openWifiSettings() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            visibility = View.GONE
        }

        // connect
        card("Connect from the laptop").apply {
            wifiName = text(17f, Ui.TEXT).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
            wifiPass = text(17f, Ui.TEXT).apply {
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(6), 0, 0)
                setOnClickListener { showPass = !showPass; refresh(false) }
            }
            addView(wifiName)
            addView(wifiPass)
            addView(text(13f, Ui.DIM).apply {
                text = "Wi-Fi AP Picker → Connect phone. It finds the phone and asks for this password once."
                setPadding(0, dp(8), 0, 0)
            })
        }

        // live
        liveCard = card("Mobile network ping (phone → internet)").apply {
            val row = LinearLayout(this@MainActivity).apply { gravity = Gravity.BOTTOM }
            pingBig = text(38f, Ui.TEXT, true)
            pingSub = text(14f, Ui.DIM).apply { setPadding(dp(12), 0, 0, dp(8)) }
            row.addView(pingBig)
            row.addView(pingSub)
            addView(row)
            graph = PingGraph(this@MainActivity)
            addView(graph, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            liveStats = text(14f, Ui.DIM).apply { setPadding(0, dp(10), 0, 0) }
            addView(liveStats)
        }

        // game boost
        card("Game boost").apply {
            addView(switch("Low-latency mode — keeps the radio awake while in use (~1 MB/hour)", "lowlat", true))
            addView(switch("Keep screen on while sharing (keeps Wi-Fi in low-latency mode)", "keepon", true) { refresh(false) })
            addView(button("☾  Black screen", 0xFF1F2937.toInt()) { startSleep() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            addView(button("Mobile network settings", 0xFF1F2937.toInt()) { openNetworkSettings() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(text(13f, Ui.DIM).apply {
                text = "Jitter every few seconds? 5G often hops between 5G and 4G. " +
                    "Set Preferred network type to 4G/LTE and compare the graph above."
                setPadding(0, dp(8), 0, 0)
            })
        }

        // battery warning
        batteryCard = card(null).apply {
            background = Ui.round(0xFF2A1F0A.toInt(), dp(20).toFloat(), dp(1), Ui.AMBER)
            addView(text(14f, Ui.AMBER).apply { text = "Android may kill SmukNet in the background." })
            addView(button("Allow running in background", Ui.AMBER) { askBattery() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        // settings (collapsible)
        card(null).apply {
            val body = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
            val head = text(16f, Ui.TEXT, true).apply { text = "Settings  ▸" }
            head.setOnClickListener {
                body.visibility = if (body.visibility == View.GONE) View.VISIBLE else View.GONE
                head.text = if (body.visibility == View.GONE) "Settings  ▸" else "Settings  ▾"
            }
            addView(head)
            addView(body)

            body.addView(text(13f, Ui.DIM).apply {
                text = "Wi-Fi name (Android always puts ${TetherService.NAME_PREFIX} in front)"
                setPadding(0, dp(12), 0, dp(4))
            })
            val nameEdit = edit(prefs.getString("name", TetherService.DEFAULT_NAME) ?: TetherService.DEFAULT_NAME)
            body.addView(nameEdit)
            body.addView(text(13f, Ui.DIM).apply { text = "Password (8–63 characters)"; setPadding(0, dp(12), 0, dp(4)) })
            val passEdit = edit(TetherService.passphrase(this@MainActivity), true).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            body.addView(passEdit)
            body.addView(text(13f, Ui.DIM).apply { text = "Wi-Fi band"; setPadding(0, dp(12), 0, dp(4)) })
            val bands = listOf("5" to "5 GHz — fastest, lowest ping", "2" to "2.4 GHz — longer range", "auto" to "Auto")
            val bandGroup = RadioGroup(this@MainActivity)
            bands.forEachIndexed { i, (key, label) ->
                bandGroup.addView(RadioButton(this@MainActivity).apply {
                    id = 100 + i
                    text = label
                    setTextColor(Ui.TEXT)
                    isChecked = TetherService.band(this@MainActivity) == key
                })
            }
            body.addView(bandGroup)
            body.addView(button("Save", Ui.BLUE) {
                val name = nameEdit.text.toString().trim()
                val pass = passEdit.text.toString()
                when {
                    name.isEmpty() || name.length > 22 -> toast("Name must be 1–22 characters")
                    !name.all { it.isLetterOrDigit() || it in " -_." } -> toast("Name: letters, numbers, spaces, - _ . only")
                    pass.length !in 8..63 || !pass.all { it.code in 32..126 } -> toast("Password must be 8–63 normal characters")
                    else -> {
                        val band = bands.getOrNull(bandGroup.checkedRadioButtonId - 100)?.first ?: "5"
                        prefs.edit().putString("name", name).putString("pass", pass).putString("band", band).apply()
                        if (TetherService.running) {
                            toast("Saved — restarting sharing…")
                            restartService()
                        } else toast("Saved")
                    }
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }

        // the other side: this phone gets internet from another phone running SmukNet
        card("Need internet instead?").apply {
            addView(text(14f, Ui.DIM).apply {
                text = "Get internet from another Android phone that's sharing with SmukNet."
            })
            addView(button("Get internet from another phone  ›", 0xFF1F2937.toInt()) {
                startActivity(Intent(this@MainActivity, ConnectActivity::class.java))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }

        col.addView(text(12f, Ui.DIM).apply {
            text = "Other Android phones: install SmukNet → “Get internet from another phone”. " +
                "Anything else: join the Wi-Fi above and use SOCKS5 proxy 192.168.49.1:${TetherService.SOCKS_PORT}."
            setPadding(dp(4), dp(16), dp(4), 0)
        })

        buildCover(root)
        setContentView(root)

        // Android 15 draws behind the status/navigation bars: pad the content instead
        root.setOnApplyWindowInsetsListener { _, insets ->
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

    // ------------------------------------------------------------ black screen
    private fun buildCover(root: FrameLayout) {
        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true // a tap lights up the unlock slider, nothing behind it gets touched
            setOnClickListener { showSleepControls() }
            visibility = View.GONE
        }
        coverControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        coverStatus = text(15f, Ui.TEXT, true).apply { gravity = Gravity.CENTER }
        coverControls.addView(coverStatus)
        coverControls.addView(text(14f, Ui.DIM).apply {
            text = "SmukNet keeps sharing. Tap the screen to show this again."
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(6), dp(24), dp(14))
        })
        slider = UnlockSlider(this, "Slide to unlock", touched = { showSleepControls() }, unlocked = { stopSleep() })
        coverControls.addView(slider, LinearLayout.LayoutParams(dp(300), dp(56)))
        cover.addView(coverControls, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(48)
        })
        root.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun startSleep() {
        if (sleeping) return
        sleeping = true
        slider.reset()
        cover.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        showSleepControls()
    }

    /** The hint and the slider light up for a few seconds, then it all goes dark again. */
    private fun showSleepControls() {
        if (!sleeping) return
        coverControls.animate().cancel()
        coverControls.alpha = 1f
        coverControls.visibility = View.VISIBLE
        setBrightness(0.35f) // readable in the dark
        ui.removeCallbacks(sleepFade)
        ui.postDelayed(sleepFade, 5000)
    }

    private val sleepFade = Runnable {
        coverControls.animate().alpha(0f).setDuration(800).withEndAction {
            if (sleeping) {
                coverControls.visibility = View.INVISIBLE // hidden: a tap just shows it again
                setBrightness(0.01f)
            }
        }.start()
    }

    private fun stopSleep() {
        if (!sleeping) return
        sleeping = false
        ui.removeCallbacks(sleepFade)
        cover.visibility = View.GONE
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.systemBars())
        refresh(false)
    }

    private fun setBrightness(b: Float) {
        val a = window.attributes
        a.screenBrightness = b
        window.attributes = a
    }

    @Deprecated("Back on the black screen shows the slider instead of leaving")
    override fun onBackPressed() {
        if (sleeping) showSleepControls()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ------------------------------------------------------------ live state
    override fun onResume() {
        super.onResume()
        resumed = true
        watchWifi()
        refresh()
        // give the Wi-Fi callback a moment to report, then follow up on what the user went to do
        ui.postDelayed({ afterWifiSettings() }, 1500)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacks(tick)
        wifiCb?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        wifiCb = null
        synchronized(wifiNets) { wifiNets.clear() }
    }

    /** Tracks whether the phone itself is connected to a Wi-Fi network (Wi-Fi Direct doesn't count). */
    private fun watchWifi() {
        if (wifiCb != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(wifiNets) { wifiNets.add(network) }
            }

            override fun onLost(network: Network) {
                synchronized(wifiNets) { wifiNets.remove(network) }
            }
        }
        try {
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb
            )
            wifiCb = cb
        } catch (_: Exception) {
        }
    }

    private fun openWifiSettings() {
        toast("Tap your Wi-Fi network → Disconnect. Keep Wi-Fi itself ON.")
        try {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.Panel.ACTION_WIFI))
        }
    }

    /** Back from Wi-Fi settings: start sharing if Wi-Fi got disconnected; offer to rejoin after stopping. */
    private fun afterWifiSettings() {
        if (isFinishing || !resumed) return
        val prefs = TetherService.prefs(this)
        if (pendingStart) {
            pendingStart = false
            if (!wifiConnected) {
                prefs.edit().putBoolean("rejoin", true).apply()
                toast("Wi-Fi disconnected — starting SmukNet")
                start(checkWifi = false)
            } else start() // still connected: ask again (with "Start anyway")
        } else if (!TetherService.running && prefs.getBoolean("rejoin", false)) {
            offerRejoin()
        }
    }

    private fun offerRejoin() {
        val prefs = TetherService.prefs(this)
        prefs.edit().putBoolean("rejoin", false).apply()
        if (wifiConnected) return // Android already rejoined by itself
        AlertDialog.Builder(this)
            .setTitle("Reconnect to Wi-Fi?")
            .setMessage("You disconnected the phone's Wi-Fi for SmukNet. Want to rejoin it now?")
            .setPositiveButton("Open Wi-Fi") { _, _ ->
                try { startActivity(Intent(Settings.Panel.ACTION_WIFI)) } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private val tick = Runnable { refresh() }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun restartService() {
        startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
        ui.postDelayed({ start(checkWifi = false) }, 2500)
    }

    private fun bytes(b: Long) = when {
        b < 1_048_576 -> "%.0f KB".format(b / 1024.0)
        b < 1_073_741_824 -> "%.1f MB".format(b / 1_048_576.0)
        else -> "%.2f GB".format(b / 1_073_741_824.0)
    }

    private fun refresh(loop: Boolean = true) {
        val on = TetherService.running
        val st = TetherService.state
        val sharing = on && st == "On"
        val err = !on && st.startsWith("Error")

        power.state = when {
            sharing -> 2
            on -> 1
            err -> 3
            else -> 0
        }
        power.label = when {
            sharing -> "ON"
            on -> "…"
            else -> "START"
        }
        power.sub = when {
            sharing -> "tap to stop"
            on -> "starting"
            else -> "tap to share"
        }
        statusLine.text = when {
            sharing -> "Sharing · ${TetherService.clients} device${if (TetherService.clients == 1) "" else "s"} connected"
            on -> st
            err -> st.removePrefix("Error: ")
            else -> "Off"
        }
        statusLine.setTextColor(if (err) Ui.RED else Ui.DIM)

        val nt = TetherService.netType
        netChip.visibility = if (sharing && nt.isNotEmpty()) View.VISIBLE else View.GONE
        netChip.text = nt

        val ssid = if (sharing) TetherService.ssid else TetherService.networkName(this)
        val pw = if (sharing) TetherService.pass else TetherService.passphrase(this)
        wifiName.text = "Wi-Fi     $ssid"
        wifiPass.text = "Password  " + if (showPass) pw else "•".repeat(pw.length) + "   tap to show"

        // live numbers
        liveCard.visibility = if (sharing) View.VISIBLE else View.GONE
        val s = TetherService.stats
        val now = System.currentTimeMillis()
        val down = s.down.get()
        val up = s.up.get()
        var speed = ""
        if (lastT > 0 && now > lastT) {
            val dt = (now - lastT) / 1000.0
            speed = "↓ ${bytes(((down - lastDown) / dt).toLong())}/s   ↑ ${bytes(((up - lastUp) / dt).toLong())}/s\n"
        }
        lastDown = down
        lastUp = up
        lastT = now
        if (sharing) {
            val p = TetherService.pingMs
            pingBig.text = if (p >= 0) "$p ms" else "—"
            pingBig.setTextColor(if (p >= 0) Ui.pingColor(p) else Ui.DIM)
            val j = TetherService.jitterMs
            pingSub.text = if (p >= 0) "jitter ${if (j >= 0) "$j ms" else "—"} · loss ${TetherService.lossPct}%" else "idle"
            graph.set(TetherService.pingHistory())
            liveStats.text = speed + "Used ${bytes(down + up)} · ${s.conns.get()} connections" +
                (if (!TetherService.onCellular) "\n⚠ No mobile data — using whatever the phone has" else "")
        }
        coverStatus.text = if (sharing) {
            "Sharing" + (if (TetherService.pingMs >= 0) " · ${TetherService.pingMs} ms" else "")
        } else st

        wifiCard.visibility = if (on && wifiConnected) View.VISIBLE else View.GONE

        val pm = getSystemService(PowerManager::class.java)
        batteryCard.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE

        // screen: on while sharing (Android only keeps Wi-Fi low-latency while the app is on screen)
        val keepOn = sleeping || (on && TetherService.prefs(this).getBoolean("keepon", true))
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (sleeping && !on) stopSleep() // sharing stopped: show what happened

        if (loop) {
            ui.removeCallbacks(tick)
            ui.postDelayed(tick, 1000)
        }
    }

    // ------------------------------------------------------------ actions
    private fun onToggle() {
        if (!TetherService.running && ClientVpnService.running) {
            toast("This phone is getting internet from another phone — disconnect that first")
            return
        }
        if (TetherService.running) {
            startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
            if (TetherService.prefs(this).getBoolean("rejoin", false)) {
                // give Android a few seconds to rejoin by itself before asking
                ui.postDelayed({
                    // only if still on screen; otherwise it's offered when the app is opened again
                    if (resumed && !TetherService.running && TetherService.prefs(this).getBoolean("rejoin", false)) offerRejoin()
                }, 5000)
            }
            return
        }
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need += Manifest.permission.NEARBY_WIFI_DEVICES
            need += Manifest.permission.POST_NOTIFICATIONS
        } else {
            need += Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val wifiPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(wifiPerm) == PackageManager.PERMISSION_GRANTED) start()
        else toast("SmukNet needs the Nearby devices permission for Wi-Fi Direct")
    }

    private fun start(checkWifi: Boolean = true) {
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (!wm.isWifiEnabled) {
            toast("Turn Wi-Fi on first (it doesn't need to be connected to anything)")
            startActivity(Intent(Settings.Panel.ACTION_WIFI))
            return
        }
        if (checkWifi && wifiConnected) {
            AlertDialog.Builder(this)
                .setTitle("Phone is on Wi-Fi")
                .setMessage(
                    "SmukNet always uses mobile data, but the phone's Wi-Fi radio would have to share time " +
                        "with that network — that can cause lag spikes.\n\n" +
                        "Disconnect it first (keep Wi-Fi itself ON). SmukNet starts by itself when you come back, " +
                        "and offers to reconnect when you stop."
                )
                .setPositiveButton("Disconnect Wi-Fi") { _, _ ->
                    pendingStart = true
                    openWifiSettings()
                }
                .setNegativeButton("Start anyway") { _, _ -> start(checkWifi = false) }
                .show()
            return
        }
        startForegroundService(Intent(this, TetherService::class.java))
        refresh(false)
    }

    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /** Hidden "Phone info" menu first (has Preferred network type), normal settings otherwise. */
    private fun openNetworkSettings() {
        val tries = listOf(
            Intent().setClassName("com.android.phone", "com.android.phone.settings.RadioInfo"),
            Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
        toast("Couldn't open network settings")
    }
}
