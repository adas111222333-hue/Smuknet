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
import android.widget.ImageView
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
    private lateinit var devicesCard: LinearLayout
    private lateinit var devicesHead: TextView
    private lateinit var devicesBox: LinearLayout
    private lateinit var logCard: LinearLayout
    private lateinit var adStatus: TextView
    private lateinit var logText: TextView
    private val deviceRows = HashMap<String, Triple<TextView, TextView, Button>>()
    private var deviceKey = ""
    private lateinit var usageToday: TextView
    private lateinit var usageMonth: TextView
    private lateinit var usageMeter: MeterView
    private lateinit var usageBars: BarsView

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
        card("Connect").apply {
            wifiName = text(17f, Ui.TEXT).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
            wifiPass = text(17f, Ui.TEXT).apply {
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(6), 0, 0)
                setOnClickListener { showPass = !showPass; refresh(false) }
            }
            addView(wifiName)
            addView(wifiPass)
            addView(text(13f, Ui.DIM).apply {
                text = "Laptop: Wi-Fi AP Picker → Connect SmukNet. Another phone: SmukNet → Get internet → scan the QR code."
                setPadding(0, dp(8), 0, 0)
            })
            addView(button("Show QR code", 0xFF1F2937.toInt()) { showQr() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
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

        // devices using the connection
        devicesCard = card("Devices").apply {
            devicesHead = text(13f, Ui.DIM).apply { setPadding(0, 0, 0, dp(4)) }
            addView(devicesHead)
            devicesBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(devicesBox)
            addView(text(12f, Ui.DIM).apply {
                text = "Long-press a device to name it. Kick = no internet for it until you unblock it."
                setPadding(0, dp(8), 0, 0)
            })
        }

        // sharing log: why devices dropped, from this phone's side
        logCard = card("Sharing log").apply {
            logText = text(12f, Ui.DIM).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            addView(logText)
            val row = LinearLayout(this@MainActivity).apply { setPadding(0, dp(10), 0, 0) }
            row.addView(text(13f, Ui.BLUE, true).apply {
                text = "Share log"
                setOnClickListener { shareLog() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text(13f, Ui.BLUE, true).apply {
                text = "Clear log"
                setOnClickListener {
                    TetherService.log.clear(this@MainActivity)
                    refresh(false)
                }
            })
            addView(row)
        }

        // data usage
        card("Data shared").apply {
            val row = LinearLayout(this@MainActivity).apply { gravity = Gravity.BOTTOM }
            usageToday = text(30f, Ui.TEXT, true)
            row.addView(usageToday)
            row.addView(text(14f, Ui.DIM).apply { text = "today"; setPadding(dp(10), 0, 0, dp(6)) })
            addView(row)
            usageMonth = text(14f, Ui.DIM).apply { setPadding(0, dp(4), 0, dp(6)) }
            addView(usageMonth)
            usageMeter = MeterView(this@MainActivity)
            addView(usageMeter, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            usageBars = BarsView(this@MainActivity)
            addView(usageBars)
        }

        // ad blocker
        card("Ad blocker").apply {
            addView(Switch(this@MainActivity).apply {
                text = "Block ads & trackers for connected devices"
                textSize = 15f
                setTextColor(Ui.TEXT)
                isChecked = AdBlock.enabled(this@MainActivity)
                setPadding(0, dp(6), 0, dp(6))
                setOnCheckedChangeListener { _, c ->
                    AdBlock.setEnabled(this@MainActivity, c, null)
                    refresh(false)
                }
            })
            adStatus = text(13f, Ui.DIM).apply { setPadding(0, dp(4), 0, 0) }
            addView(adStatus)
            addView(text(13f, Ui.BLUE, true).apply {
                text = "Update list now"
                setPadding(0, dp(10), 0, 0)
                setOnClickListener {
                    if (!AdBlock.enabled(this@MainActivity)) { toast("Turn the ad blocker on first"); return@setOnClickListener }
                    toast("Updating ad list (~5 MB)…")
                    Thread {
                        val ok = AdBlock.update(applicationContext, null)
                        ui.post { toast(if (ok) "Ad list updated" else "Update failed: ${AdBlock.lastError}"); refresh(false) }
                    }.start()
                }
            })
            addView(text(12f, Ui.DIM).apply {
                text = "Blocks ad and tracker domains on every device using SmukNet, which also saves data. " +
                    "Uses HaGeZi Pro, a worldwide list (~230k domains). Can't remove ads served by the site itself (YouTube, Twitch). Updates weekly (~5 MB)."
                setPadding(0, dp(8), 0, 0)
            })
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

            // these save right away
            body.addView(text(12f, Ui.DIM, true).apply {
                text = "AUTO-STOP & ALERTS"
                letterSpacing = 0.08f
                setPadding(0, dp(22), 0, dp(2))
            })
            choiceRow(body, "Stop when no devices for", "idle_stop_min", 0,
                listOf(0 to "Never", 5 to "5 min", 10 to "10 min", 30 to "30 min", 60 to "1 hour"))
            choiceRow(body, "Stop at low battery", "battery_stop", 0,
                listOf(0 to "Never", 10 to "10%", 15 to "15%", 20 to "20%", 30 to "30%"))
            body.addView(switch("Notify when devices connect / disconnect", "device_alerts", true))
            body.addView(text(12f, Ui.DIM, true).apply {
                text = "DATA LIMIT"
                letterSpacing = 0.08f
                setPadding(0, dp(18), 0, dp(2))
            })
            limitRow(body)
            choiceRow(body, "Month starts on day", "cycle_day", 1, (1..28).map { it to "$it" })
            body.addView(switch("Stop sharing when the limit is reached", "limit_stop", false))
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

    // ------------------------------------------------------------ settings rows
    private fun choiceRow(parent: LinearLayout, label: String, key: String, def: Int, options: List<Pair<Int, String>>) {
        val p = TetherService.prefs(this)
        val tv = text(15f, Ui.TEXT).apply { setPadding(0, dp(10), 0, dp(10)) }
        fun show() {
            val v = p.getInt(key, def)
            tv.text = "$label:  ${options.firstOrNull { it.first == v }?.second ?: v}  ›"
        }
        show()
        tv.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(label)
                .setSingleChoiceItems(options.map { it.second }.toTypedArray(), options.indexOfFirst { it.first == p.getInt(key, def) }) { d, i ->
                    p.edit().putInt(key, options[i].first).apply()
                    show()
                    d.dismiss()
                    refresh(false)
                }
                .show()
        }
        parent.addView(tv)
    }

    private fun limitRow(parent: LinearLayout) {
        val p = TetherService.prefs(this)
        val tv = text(15f, Ui.TEXT).apply { setPadding(0, dp(10), 0, dp(10)) }
        fun show() {
            val gb = p.getFloat("limit_gb", 0f)
            tv.text = "Monthly limit:  ${if (gb <= 0f) "None" else "%.1f GB".format(gb).replace(".0 ", " ")}  ›"
        }
        show()
        tv.setOnClickListener {
            val e = edit(p.getFloat("limit_gb", 0f).let { if (it <= 0f) "" else it.toString().removeSuffix(".0") }).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                hint = "GB, empty = no limit"
            }
            AlertDialog.Builder(this)
                .setTitle("Monthly data limit (GB)")
                .setMessage("Warns at 80% and 100%. Counts only what SmukNet shares.")
                .setView(LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) })
                .setPositiveButton("Save") { _, _ ->
                    p.edit().putFloat("limit_gb", e.text.toString().toFloatOrNull()?.coerceAtLeast(0f) ?: 0f)
                        .remove("warned80").remove("warned100").apply()
                    show()
                    refresh(false)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        parent.addView(tv)
    }

    // ------------------------------------------------------------ QR code
    private fun showQr() {
        val ssid = if (TetherService.running && TetherService.ssid.isNotEmpty()) TetherService.ssid else TetherService.networkName(this)
        val pw = if (TetherService.running && TetherService.pass.isNotEmpty()) TetherService.pass else TetherService.passphrase(this)
        val img = ImageView(this).apply {
            setImageBitmap(Qr.bitmap(Qr.wifiText(ssid, pw), dp(260)))
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(img, LinearLayout.LayoutParams(dp(284), dp(284)))
            addView(text(13f, Ui.DIM).apply {
                text = "On the other phone: SmukNet → Get internet from another phone → Scan QR code"
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
            })
        }
        AlertDialog.Builder(this).setTitle(ClientVpnService.shortName(ssid)).setView(box).setPositiveButton("Done", null).show()
    }

    // ------------------------------------------------------------ devices + usage
    private fun deviceLabel(ip: String) = TetherService.prefs(this).getString("label_$ip", null)
        ?: if (ip == "127.0.0.1") "USB (adb)" else "Device .${ip.substringAfterLast('.')}"

    private fun refreshDevices(sharing: Boolean) {
        devicesCard.visibility = if (sharing) View.VISIBLE else View.GONE
        if (!sharing) return
        val reg = TetherService.devices
        val list = reg.map.values.sortedByDescending { it.bytes.get() }
        val names = TetherService.wifiDevices.map { it.first }.filter { it.isNotBlank() }
        devicesHead.text = "On SmukNet Wi-Fi: ${TetherService.clients}" + (if (names.isNotEmpty()) " (${names.joinToString()})" else "")
        val key = list.joinToString("|") { it.ip + (it.ip in reg.blocked) }
        if (key != deviceKey) {
            deviceKey = key
            devicesBox.removeAllViews()
            deviceRows.clear()
            for (ci in list) {
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                    setOnLongClickListener { renameDevice(ci.ip); true }
                }
                val col2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val name = text(16f, Ui.TEXT, true)
                val sub = text(12f, Ui.DIM)
                col2.addView(name)
                col2.addView(sub)
                row.addView(col2, LinearLayout.LayoutParams(0, -2, 1f))
                val blocked = ci.ip in reg.blocked
                val b = button(if (blocked) "Unblock" else "Kick", if (blocked) 0xFF1F2937.toInt() else Ui.RED) {
                    if (ci.ip in reg.blocked) {
                        reg.unblock(ci.ip)
                        deviceKey = ""
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("Kick ${deviceLabel(ci.ip)}?")
                            .setMessage("It loses internet through SmukNet until you unblock it or sharing restarts.")
                            .setPositiveButton("Kick") { _, _ -> reg.kick(ci.ip); deviceKey = ""; refresh(false) }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    refresh(false)
                }.apply { minHeight = dp(36); textSize = 13f; setPadding(dp(14), 0, dp(14), 0) }
                row.addView(b)
                devicesBox.addView(row)
                deviceRows[ci.ip] = Triple(name, sub, b)
            }
            if (list.isEmpty()) devicesBox.addView(text(14f, Ui.DIM).apply { text = "Nobody's used it yet." })
        }
        val now = System.currentTimeMillis()
        for (ci in list) {
            val (name, sub, _) = deviceRows[ci.ip] ?: continue
            name.text = deviceLabel(ci.ip)
            val activity = when {
                ci.ip in reg.blocked -> "blocked"
                ci.conns.get() > 0 -> "active"
                else -> "idle ${((now - ci.lastSeen) / 60_000).coerceAtLeast(0)} min"
            }
            sub.text = "${ci.ip} · ${Usage.fmt(ci.bytes.get())} · $activity"
        }
    }

    private fun renameDevice(ip: String) {
        val e = edit(TetherService.prefs(this).getString("label_$ip", "") ?: "").apply { hint = "e.g. Laptop, Tablet" }
        AlertDialog.Builder(this)
            .setTitle("Name for $ip")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(4), dp(20), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) })
            .setPositiveButton("Save") { _, _ ->
                val v = e.text.toString().trim()
                TetherService.prefs(this).edit().apply { if (v.isEmpty()) remove("label_$ip") else putString("label_$ip", v) }.apply()
                refresh(false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshUsage() {
        val live = if (TetherService.running) TetherService.unflushed() else 0L
        usageToday.text = Usage.fmt(Usage.today(this) + live)
        val month = Usage.cycleTotal(this) + live
        val limit = Usage.limitBytes(this)
        val since = Usage.cycleStart(this)
        val sinceTxt = "${since.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())} ${since.dayOfMonth}"
        usageMonth.text = if (limit > 0) "This month (since $sinceTxt): ${Usage.fmt(month)} of ${Usage.fmt(limit)}"
        else "This month (since $sinceTxt): ${Usage.fmt(month)} · no limit set"
        usageMeter.visibility = if (limit > 0) View.VISIBLE else View.GONE
        if (limit > 0) usageMeter.fraction = month.toFloat() / limit
        val days = Usage.lastDays(this).toMutableList()
        if (days.isNotEmpty() && live > 0) days[days.size - 1] = days.last().first to days.last().second + live
        usageBars.set(days)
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
        TetherService.uiVisible = true
        watchWifi()
        refresh()
        // give the Wi-Fi callback a moment to report, then follow up on what the user went to do
        ui.postDelayed({ afterWifiSettings() }, 1500)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        TetherService.uiVisible = false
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

    private fun shareLog() {
        val entries = TetherService.log.entries(this)
        if (entries.isEmpty()) {
            toast("Log is empty — share for a bit first")
            return
        }
        val header = "SmukNet sharing log\nSmukNet ${packageManager.getPackageInfo(packageName, 0).versionName} · " +
            "${Build.MODEL} · Android ${Build.VERSION.RELEASE}\nnewest first:\n\n"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "SmukNet sharing log")
            putExtra(Intent.EXTRA_TEXT, header + entries.joinToString("\n"))
        }, "Share SmukNet log"))
    }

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
        refreshDevices(sharing)
        refreshUsage()
        adStatus.text = when {
            !AdBlock.enabled(this) -> "Off"
            AdBlock.updating -> "Downloading ad list…"
            AdBlock.count() == 0 -> if (AdBlock.lastError.isNotEmpty()) "Couldn't get the ad list: ${AdBlock.lastError}"
                else "On · list downloads when sharing starts"
            else -> "On · %,d domains".format(AdBlock.count()) +
                (if (sharing) " · %,d blocked this session".format(AdBlock.blocked.get()) else "") +
                AdBlock.listAge(this).takeIf { it >= 0 }?.let { " · list ${it / 86_400_000}d old" }.orEmpty()
        }
        val entries = TetherService.log.entries(this)
        logCard.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        logText.text = entries.take(15).joinToString("\n")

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
