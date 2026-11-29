package com.donseba.kangonav

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Settings > Geluid: the car seen from above with a dot where the sound is strongest. Dragging the
 * dot sets the balance (left/right) and fader (rear/front), each -[SoundSettings.EDGE]..+EDGE; front
 * is up.
 */
class BalancePad(context: Context) : View(context) {
    var balance = 0
        private set
    var fader = 0
        private set

    /** Each change while dragging; [done] once the finger lifts. */
    var onChange: ((balance: Int, fader: Int, done: Boolean) -> Unit)? = null

    var frontLabel = ""
    var rearLabel = ""

    private val density = resources.displayMetrics.density
    private val accent = android.util.TypedValue().let { tv ->
        context.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }

    @Suppress("DEPRECATION")
    private fun color(res: Int) = resources.getColor(res)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = color(R.color.control_fill) }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = color(R.color.control_stroke)
    }
    private val car = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = color(R.color.text_secondary)
        alpha = 110
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = density
        color = color(R.color.text_secondary)
        alpha = 60
    }
    private val speaker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = color(R.color.text_secondary) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.text_secondary)
        textSize = 14 * density
        textAlign = Paint.Align.CENTER
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; alpha = 60 }

    private val box = RectF()
    private val body = RectF()
    private val area = RectF()

    fun set(balance: Int, fader: Int) {
        this.balance = balance.coerceIn(-SoundSettings.EDGE, SoundSettings.EDGE)
        this.fader = fader.coerceIn(-SoundSettings.EDGE, SoundSettings.EDGE)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val r = 14 * density
        box.set(density, density, w - density, h - density)
        // The car body, lengthwise; the dot moves inside the cabin.
        val bodyW = minOf(w * 0.62f, h * 0.62f)
        body.set((w - bodyW) / 2, 26 * density, (w + bodyW) / 2, h - 26 * density)
        val inset = 22 * density
        area.set(body.left + inset, body.top + inset * 1.6f, body.right - inset, body.bottom - inset)
        cornerRadius = r
    }

    private var cornerRadius = 0f

    override fun onDraw(canvas: Canvas) {
        canvas.drawRoundRect(box, cornerRadius, cornerRadius, fill)
        canvas.drawRoundRect(box, cornerRadius, cornerRadius, edge)
        val bodyRadius = body.width() * 0.22f
        canvas.drawRoundRect(body, bodyRadius, bodyRadius, car)
        // Windscreen.
        val ws = body.top + body.height() * 0.2f
        canvas.drawLine(body.left + bodyRadius * 0.5f, ws, body.right - bodyRadius * 0.5f, ws, car)
        // Centre lines and the four speakers.
        canvas.drawLine(area.centerX(), area.top, area.centerX(), area.bottom, grid)
        canvas.drawLine(area.left, area.centerY(), area.right, area.centerY(), grid)
        val s = 5 * density
        canvas.drawCircle(area.left, area.top, s, speaker)
        canvas.drawCircle(area.right, area.top, s, speaker)
        canvas.drawCircle(area.left, area.bottom, s, speaker)
        canvas.drawCircle(area.right, area.bottom, s, speaker)
        canvas.drawText(frontLabel, box.centerX(), body.top - 8 * density, label)
        canvas.drawText(rearLabel, box.centerX(), body.bottom + 18 * density, label)
        val x = area.left + (balance + SoundSettings.EDGE) * area.width() / (2 * SoundSettings.EDGE)
        val y = area.top + (SoundSettings.EDGE - fader) * area.height() / (2 * SoundSettings.EDGE)
        canvas.drawCircle(x, y, 22 * density, halo)
        canvas.drawCircle(x, y, 11 * density, dot)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_MOVE -> {}
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onChange?.invoke(balance, fader, true)
                return true
            }
            else -> return true
        }
        val e = SoundSettings.EDGE
        val nx = ((event.x - area.left) / area.width() * 2 * e - e).roundToInt().coerceIn(-e, e)
        val ny = (e - (event.y - area.top) / area.height() * 2 * e).roundToInt().coerceIn(-e, e)
        if (nx != balance || ny != fader) {
            set(nx, ny)
            onChange?.invoke(nx, ny, false)
        }
        return true
    }
}
