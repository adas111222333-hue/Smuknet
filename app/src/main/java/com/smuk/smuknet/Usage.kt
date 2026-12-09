package com.smuk.smuknet

import android.content.Context
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * Mobile data shared, per day (kept ~13 months). The month runs from your billing day
 * ("cycle day") so it lines up with your carrier's count.
 */
object Usage {
    private fun p(c: Context) = TetherService.prefs(c)
    private fun key(d: LocalDate) = "u_$d"

    fun add(c: Context, bytes: Long) {
        if (bytes <= 0) return
        val p = p(c)
        val k = key(LocalDate.now())
        p.edit().putLong(k, p.getLong(k, 0) + bytes).apply()
    }

    fun day(c: Context, d: LocalDate) = p(c).getLong(key(d), 0)

    fun today(c: Context) = day(c, LocalDate.now())

    fun cycleDay(c: Context) = p(c).getInt("cycle_day", 1).coerceIn(1, 28)

    fun cycleStart(c: Context): LocalDate {
        val now = LocalDate.now()
        var s = now.withDayOfMonth(cycleDay(c))
        if (s.isAfter(now)) s = s.minusMonths(1)
        return s
    }

    fun cycleTotal(c: Context): Long {
        val now = LocalDate.now()
        var d = cycleStart(c)
        var sum = 0L
        while (!d.isAfter(now)) {
            sum += day(c, d)
            d = d.plusDays(1)
        }
        return sum
    }

    /** Last [n] days, oldest first: (short weekday, bytes). */
    fun lastDays(c: Context, n: Int = 7): List<Pair<String, Long>> {
        val now = LocalDate.now()
        return (n - 1 downTo 0).map { back ->
            val d = now.minusDays(back.toLong())
            d.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()) to day(c, d)
        }
    }

    /** 0 = no limit */
    fun limitBytes(c: Context): Long = (p(c).getFloat("limit_gb", 0f) * 1_073_741_824.0).toLong()

    fun prune(c: Context) {
        val p = p(c)
        val cutoff = LocalDate.now().minusDays(400)
        val old = p.all.keys.filter {
            it.startsWith("u_") && try { LocalDate.parse(it.removePrefix("u_")).isBefore(cutoff) } catch (_: Exception) { true }
        }
        if (old.isNotEmpty()) p.edit().apply { old.forEach { remove(it) } }.apply()
    }

    fun fmt(b: Long) = when {
        b < 1_048_576 -> "%.0f KB".format(b / 1024.0)
        b < 1_073_741_824 -> "%.1f MB".format(b / 1_048_576.0)
        else -> "%.2f GB".format(b / 1_073_741_824.0)
    }
}
