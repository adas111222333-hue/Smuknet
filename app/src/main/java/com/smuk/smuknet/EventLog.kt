package com.smuk.smuknet

import android.content.Context
import android.os.PowerManager
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** A small timestamped log kept in prefs (survives restarts), newest last in storage. */
class EventLog(private val key: String, private val max: Int = 60) {
    private val lines = ArrayDeque<String>()
    private var loaded = false

    private fun load(c: Context) {
        if (loaded) return
        loaded = true
        (TetherService.prefs(c).getString(key, "") ?: "").split('\n').filter { it.isNotBlank() }
            .forEach { lines.addLast(it) }
    }

    fun add(c: Context, line: String) = synchronized(lines) {
        load(c)
        lines.addLast("${LocalDateTime.now().format(STAMP)} · $line")
        while (lines.size > max) lines.removeFirst()
        TetherService.prefs(c).edit().putString(key, lines.joinToString("\n")).apply()
    }

    /** Newest first. */
    fun entries(c: Context): List<String> = synchronized(lines) {
        load(c)
        lines.toList().asReversed()
    }

    fun clear(c: Context) = synchronized(lines) {
        lines.clear()
        loaded = true
        TetherService.prefs(c).edit().remove(key).apply()
    }

    companion object {
        private val STAMP = DateTimeFormatter.ofPattern("MMM d HH:mm:ss")

        /** 5180 → "ch 36 · 5 GHz" */
        fun channel(freq: Int): String = when {
            freq <= 0 -> "ch ?"
            freq in 2412..2484 -> "ch ${if (freq == 2484) 14 else (freq - 2407) / 5} · 2.4 GHz"
            freq in 5000..5900 -> "ch ${(freq - 5000) / 5} · 5 GHz"
            freq > 5925 -> "ch ${(freq - 5950) / 5} · 6 GHz"
            else -> "$freq MHz"
        }

        fun screen(c: Context): String =
            if (c.getSystemService(PowerManager::class.java)?.isInteractive == true) "screen on" else "screen off"

        fun ago(ms: Long): String {
            val s = ms / 1000
            return if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s"
        }
    }
}
