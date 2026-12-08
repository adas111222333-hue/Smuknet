package com.smuk.smuknet

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var statsView: TextView
    private lateinit var toggle: Button
    private lateinit var battery: Button
    private var normalColor = Color.GRAY
    private var showPass = false
    private val ui = Handler(Looper.getMainLooper())

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = TetherService.prefs(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        fun text(size: Float, bold: Boolean = false) = TextView(this).apply {
            textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }

        col.addView(text(30f, true).apply { text = "SmukNet" })
        col.addView(text(14f).apply {
            text = "Share mobile data with your laptop over Wi-Fi Direct — games and UDP included."
            alpha = 0.7f
        })

        status = text(20f, true)
        normalColor = status.currentTextColor
        col.addView(status)

        info = text(17f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setOnClickListener { showPass = !showPass; refresh(false) }
        }
        col.addView(info)

        statsView = text(15f)
        col.addView(statsView)

        toggle = Button(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            minHeight = dp(64)
            setOnClickListener { onToggle() }
        }
        col.addView(toggle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(16) })

        col.addView(CheckBox(this).apply {
            text = "Low-latency mode (games) — keeps the radio awake while in use, ~1 MB/hour"
            isChecked = prefs.getBoolean("lowlat", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("lowlat", c).apply() }
        })

        // ---- settings
        col.addView(text(20f, true).apply { text = "\nSettings"; })
        col.addView(text(14f).apply { text = "Wi-Fi name (Android always puts ${TetherService.NAME_PREFIX} in front)"; alpha = 0.7f })
        val nameEdit = EditText(this).apply {
            setSingleLine()
            setText(prefs.getString("name", TetherService.DEFAULT_NAME))
        }
        col.addView(nameEdit)
        col.addView(text(14f).apply { text = "Password (8–63 characters)"; alpha = 0.7f })
        val passEdit = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            typeface = Typeface.MONOSPACE
            setText(TetherService.passphrase(this@MainActivity))
        }
        col.addView(passEdit)
        col.addView(text(14f).apply { text = "Wi-Fi band"; alpha = 0.7f })
        val bands = listOf("5" to "5 GHz (fastest, lowest ping)", "2" to "2.4 GHz (longer range)", "auto" to "Auto")
        val bandGroup = RadioGroup(this)
        bands.forEachIndexed { i, (key, label) ->
            bandGroup.addView(RadioButton(this).apply {
                id = 100 + i
                text = label
                isChecked = TetherService.band(this@MainActivity) == key
            })
        }
        col.addView(bandGroup)
        col.addView(Button(this).apply {
            text = "Save settings"
            setOnClickListener {
                val name = nameEdit.text.toString().trim()
                val pass = passEdit.text.toString()
                when {
                    name.isEmpty() || name.length > 22 ->
                        toast("Name must be 1–22 characters")
                    !name.all { it.isLetterOrDigit() || it in " -_." } ->
                        toast("Name: letters, numbers, spaces, - _ . only")
                    pass.length !in 8..63 || !pass.all { it.code in 32..126 } ->
                        toast("Password must be 8–63 normal characters")
                    else -> {
                        val band = bands.getOrNull(bandGroup.checkedRadioButtonId - 100)?.first ?: "5"
                        prefs.edit().putString("name", name).putString("pass", pass).putString("band", band).apply()
                        if (TetherService.running) {
                            toast("Saved — restarting sharing…")
                            restartService()
                        } else toast("Saved")
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        battery = Button(this).apply {
            text = "Stop Android from killing SmukNet (battery)"
            setOnClickListener { askBattery() }
        }
        col.addView(battery, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        col.addView(text(14f).apply {
            alpha = 0.7f
            text = "\nOn the laptop: open Wi-Fi AP Picker and press “Connect phone”. " +
                "It finds the phone (any name), asks for the password above once, and sets everything up. " +
                "If you change the password, the laptop will ask for the new one.\n\n" +
                "Other devices: join the Wi-Fi above and set a SOCKS5 proxy to " +
                "192.168.49.1:${TetherService.SOCKS_PORT}."
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacksAndMessages(null)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun restartService() {
        startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
        ui.postDelayed({ start() }, 2500)
    }

    private fun refresh(loop: Boolean = true) {
        val on = TetherService.running
        val st = TetherService.state
        status.text = when {
            on && st == "On" -> "● Sharing"
            on -> "● $st"
            st.startsWith("Error") -> st
            else -> "Off"
        }
        status.setTextColor(
            when {
                on && st == "On" -> Color.rgb(46, 158, 79)
                st.startsWith("Error") -> Color.rgb(208, 64, 64)
                on -> Color.rgb(208, 138, 0)
                else -> normalColor
            }
        )
        val ssid = if (on && st == "On") TetherService.ssid else TetherService.networkName(this)
        val pw = if (on && st == "On") TetherService.pass else TetherService.passphrase(this)
        info.text = "Wi-Fi:     $ssid\nPassword:  ${if (showPass) pw else "•".repeat(pw.length) + "  (tap to show)"}"

        val s = TetherService.stats
        val mb = { b: Long -> "%.1f MB".format(b / 1_048_576.0) }
        statsView.text = if (on && st == "On") buildString {
            append("Devices connected: ${TetherService.clients}\n")
            append("Downloaded: ${mb(s.down.get())}   Uploaded: ${mb(s.up.get())}\n")
            append("Open connections: ${s.conns.get()}\n")
            append(if (TetherService.pingMs >= 0) "Ping: ${TetherService.pingMs} ms" else "Ping: idle")
            if (!TetherService.onCellular) append("\n⚠ No mobile data network — using whatever the phone has")
        } else ""

        // Android only keeps Wi-Fi in low-latency mode while the app is on screen,
        // so keep the screen awake while sharing (leave SmukNet open when gaming)
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        toggle.text = if (on) "Stop" else "Start sharing"
        toggle.background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(if (on) Color.rgb(208, 64, 64) else Color.rgb(46, 120, 220))
        }
        val pm = getSystemService(PowerManager::class.java)
        battery.visibility = if (pm.isIgnoringBatteryOptimizations(packageName)) View.GONE else View.VISIBLE
        if (loop) ui.postDelayed({ refresh() }, 1000)
    }

    private fun onToggle() {
        if (TetherService.running) {
            startService(Intent(this, TetherService::class.java).setAction(TetherService.ACTION_STOP))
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

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        val wifiPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(wifiPerm) == PackageManager.PERMISSION_GRANTED) start()
        else Toast.makeText(this, "SmukNet needs the Nearby devices permission for Wi-Fi Direct", Toast.LENGTH_LONG).show()
    }

    private fun start() {
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        if (!wm.isWifiEnabled) {
            Toast.makeText(this, "Turn Wi-Fi on first (it doesn't need to be connected to anything)", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.Panel.ACTION_WIFI))
            return
        }
        startForegroundService(Intent(this, TetherService::class.java))
    }

    private fun askBattery() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
