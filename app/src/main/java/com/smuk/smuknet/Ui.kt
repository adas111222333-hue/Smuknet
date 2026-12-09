package com.smuk.smuknet

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/** Colors + small helpers so every screen looks the same. */
object Ui {
    const val BG = 0xFF0B0F14.toInt()
    const val CARD = 0xFF151B23.toInt()
    const val STROKE = 0xFF232C38.toInt()
    const val TEXT = 0xFFE6EDF3.toInt()
    const val DIM = 0xFF8B98A5.toInt()
    const val BLUE = 0xFF3B82F6.toInt()
    const val GREEN = 0xFF22C55E.toInt()
    const val AMBER = 0xFFF59E0B.toInt()
    const val RED = 0xFFEF4444.toInt()

    fun dp(c: Context, v: Float) = (v * c.resources.displayMetrics.density + 0.5f).toInt()

    fun round(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

    fun pingColor(ms: Int) = when {
        ms < 0 -> RED
        ms < 50 -> GREEN
        ms < 90 -> AMBER
        else -> RED
    }
}

/** The big round start/stop button. */
class PowerButton(c: Context) : View(c) {
    var state = 0 // 0 off, 1 starting, 2 on, 3 error
        set(v) { field = v; invalidate() }
    var label = "START"
        set(v) { field = v; invalidate() }
    var sub = "tap to share"
        set(v) { field = v; invalidate() }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = Ui.TEXT
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Ui.DIM
    }
    private var phase = 0f

    private fun col() = when (state) {
        1 -> Ui.AMBER
        2 -> Ui.GREEN
        3 -> Ui.RED
        else -> Ui.BLUE
    }

    override fun onMeasure(w: Int, h: Int) {
        val s = min(MeasureSpec.getSize(w), Ui.dp(context, 200f))
        setMeasuredDimension(MeasureSpec.getSize(w), s)
    }

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - Ui.dp(context, 14f)
        val c = col()
        if (state == 1 || state == 2) { // breathing glow
            phase = (phase + 0.03f) % (2f * Math.PI.toFloat())
            val a = if (state == 2) 0.18f + 0.10f * kotlin.math.sin(phase) else 0.25f + 0.2f * kotlin.math.sin(phase * 3)
            glow.color = Color.argb((a * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))
            cv.drawCircle(cx, cy, r + Ui.dp(context, 10f), glow)
            postInvalidateOnAnimation()
        }
        fill.color = Ui.CARD
        cv.drawCircle(cx, cy, r, fill)
        ring.color = c
        ring.strokeWidth = Ui.dp(context, 5f).toFloat()
        cv.drawCircle(cx, cy, r, ring)
        big.textSize = r * 0.30f
        small.textSize = r * 0.13f
        cv.drawText(label, cx, cy + big.textSize * 0.25f, big)
        cv.drawText(sub, cx, cy + big.textSize * 0.25f + small.textSize * 1.8f, small)
    }
}

/** Live ping graph: last 60 s of phone → internet ping. Red ticks = lost. */
class PingGraph(c: Context) : View(c) {
    private var data: List<Int> = emptyList()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ui.dp(c, 2f).toFloat()
        strokeJoin = Paint.Join.ROUND
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = Ui.STROKE; strokeWidth = 1f }
    private val lost = Paint().apply { color = Ui.RED; strokeWidth = Ui.dp(c, 2f).toFloat() }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.DIM; textSize = Ui.dp(c, 11f).toFloat() }
    private val path = Path()

    fun set(d: List<Int>) {
        data = d
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(context, 110f))

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val ok = data.filter { it >= 0 }
        val top = max(100, ((ok.maxOrNull() ?: 0) / 50 + 1) * 50).toFloat()
        for (g in listOf(0.25f, 0.5f, 0.75f)) cv.drawLine(0f, h * g, w, h * g, grid)
        cv.drawText("${top.toInt()} ms", 4f, txt.textSize + 2f, txt)
        if (data.size < 2) {
            cv.drawText("Starts when the laptop uses the connection", 4f, h / 2f, txt)
            return
        }
        val n = 120
        val step = w / (n - 1)
        val x0 = w - (data.size - 1) * step
        path.reset()
        var started = false
        var lastX = 0f
        data.forEachIndexed { i, v ->
            val x = x0 + i * step
            if (v < 0) {
                cv.drawLine(x, h * 0.15f, x, h, lost)
                return@forEachIndexed
            }
            val y = h - (min(v.toFloat(), top) / top) * h
            if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
            lastX = x
        }
        val avg = if (ok.isEmpty()) -1 else ok.takeLast(20).average().toInt()
        val c = Ui.pingColor(avg)
        line.color = c
        cv.drawPath(path, line)
        if (started) {
            val fillPath = Path(path)
            fillPath.lineTo(lastX, h)
            fillPath.lineTo(x0 + (data.indexOfFirst { it >= 0 }.coerceAtLeast(0)) * step, h)
            fillPath.close()
            area.color = Color.argb(40, Color.red(c), Color.green(c), Color.blue(c))
            cv.drawPath(fillPath, area)
        }
    }
}

/** "Slide to unlock" for the black screen — same idea as RuneDroid's AFK screen. */
@SuppressLint("ViewConstructor")
class UnlockSlider(c: Context, text: String, private val touched: () -> Unit, private val unlocked: () -> Unit) :
    FrameLayout(c) {
    private val knob = TextView(c)
    private val label = TextView(c)
    private var downX = 0f
    private var startTx = 0f
    private var dragging = false
    private var done = false

    init {
        background = Ui.round(0xE6151B23.toInt(), Ui.dp(c, 28f).toFloat(), Ui.dp(c, 2f), Ui.STROKE)
        label.text = text
        label.setTextColor(Ui.DIM)
        label.textSize = 15f
        label.gravity = Gravity.CENTER
        label.setPadding(Ui.dp(c, 56f), 0, Ui.dp(c, 12f), 0)
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        knob.text = "»"
        knob.setTextColor(Color.WHITE)
        knob.textSize = 24f
        knob.gravity = Gravity.CENTER
        knob.includeFontPadding = false
        knob.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.BLUE) }
        addView(knob, LayoutParams(Ui.dp(c, 48f), Ui.dp(c, 48f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = Ui.dp(c, 4f)
        })
        isClickable = true
    }

    private fun travel() = max(0, width - knob.width - 2 * Ui.dp(context, 4f)).toFloat()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (done) return true
        val m = travel()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touched()
                // only a drag that starts on the knob counts (a palm or pocket brushing it doesn't)
                val pad = Ui.dp(context, 12f)
                dragging = e.x >= knob.x - pad && e.x <= knob.x + knob.width + pad
                downX = e.x
                startTx = knob.translationX
                if (dragging) {
                    knob.animate().cancel()
                    label.animate().cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> if (dragging && m > 0) {
                touched()
                val t = max(0f, min(m, startTx + e.x - downX))
                knob.translationX = t
                label.alpha = 1f - t / m
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                if (e.actionMasked == MotionEvent.ACTION_UP && m > 0 && knob.translationX >= m * 0.85f) {
                    done = true
                    knob.animate().translationX(m).setDuration(80).withEndAction { unlocked() }.start()
                } else {
                    knob.animate().translationX(0f).setDuration(200).start()
                    label.animate().alpha(1f).setDuration(200).start()
                }
            }
        }
        return true
    }

    fun reset() {
        done = false
        knob.translationX = 0f
        label.alpha = 1f
    }
}

/** Tiny bar chart: data shared per day for the last 7 days. */
class BarsView(c: Context) : View(c) {
    private var data: List<Pair<String, Long>> = emptyList()
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.BLUE }
    private val today = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.GREEN }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.DIM
        textSize = Ui.dp(c, 11f).toFloat()
        textAlign = Paint.Align.CENTER
    }
    private val r = RectF()

    fun set(d: List<Pair<String, Long>>) {
        data = d
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(context, 84f))

    override fun onDraw(cv: Canvas) {
        if (data.isEmpty()) return
        val label = txt.textSize + Ui.dp(context, 4f)
        val h = height - label
        val slot = width.toFloat() / data.size
        val bw = slot * 0.55f
        val top = max(1L, data.maxOf { it.second })
        val rad = Ui.dp(context, 4f).toFloat()
        data.forEachIndexed { i, (day, bytes) ->
            val cx = slot * i + slot / 2
            val bh = max(Ui.dp(context, 2f).toFloat(), h * bytes / top.toFloat())
            r.set(cx - bw / 2, h - bh, cx + bw / 2, h)
            cv.drawRoundRect(r, rad, rad, if (i == data.size - 1) today else bar)
            cv.drawText(day, cx, height.toFloat() - 2f, txt)
        }
    }
}

/** Thin progress bar (data used vs. monthly limit). */
class MeterView(c: Context) : View(c) {
    var fraction = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.STROKE }
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), Ui.dp(context, 8f))

    override fun onDraw(cv: Canvas) {
        val rad = height / 2f
        r.set(0f, 0f, width.toFloat(), height.toFloat())
        cv.drawRoundRect(r, rad, rad, bg)
        fg.color = when {
            fraction >= 1f -> Ui.RED
            fraction >= 0.8f -> Ui.AMBER
            else -> Ui.GREEN
        }
        r.set(0f, 0f, width * fraction, height.toFloat())
        if (fraction > 0f) cv.drawRoundRect(r, rad, rad, fg)
    }
}
