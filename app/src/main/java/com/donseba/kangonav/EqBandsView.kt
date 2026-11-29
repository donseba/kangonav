package com.donseba.kangonav

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Settings > Geluid: the equalizer as a row of vertical sliders, one per band, each
 * -[SoundSettings.BAND_RANGE]..+BAND_RANGE dB with 0 in the middle. A finger anywhere in a band's
 * column moves that band (no need to hit the thumb in a moving car).
 */
class EqBandsView(context: Context) : View(context) {
    private var gains = IntArray(SoundSettings.BANDS)

    /** Each change while dragging (band, dB); [done] once the finger lifts. */
    var onChange: ((band: Int, gain: Int, done: Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val accent = android.util.TypedValue().let { tv ->
        context.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }

    @Suppress("DEPRECATION")
    private fun color(res: Int) = resources.getColor(res)

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.track)
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 8 * density
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 8 * density
    }
    private val zero = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.text_secondary)
        alpha = 90
        strokeWidth = density
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        color = color(R.color.tile)
    }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.text)
        textSize = 17 * density
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = color(R.color.text_secondary)
        textSize = 14 * density
        textAlign = Paint.Align.CENTER
    }

    private val area = RectF()
    private var active = -1

    fun set(values: List<Int>) {
        values.forEachIndexed { i, g -> if (i < gains.size) gains[i] = g.coerceIn(-SoundSettings.BAND_RANGE, SoundSettings.BAND_RANGE) }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Value on top, frequency below, the sliders in between (thumb room at both ends).
        area.set(0f, 40 * density, w.toFloat(), h - 34 * density)
    }

    private fun columnX(i: Int) = area.left + area.width() * (i + 0.5f) / gains.size

    private fun yFor(gain: Int) = area.centerY() - gain * (area.height() / 2) / SoundSettings.BAND_RANGE

    override fun onDraw(canvas: Canvas) {
        canvas.drawLine(area.left, area.centerY(), area.right, area.centerY(), zero)
        for (i in gains.indices) {
            val x = columnX(i)
            val y = yFor(gains[i])
            canvas.drawLine(x, area.top, x, area.bottom, track)
            if (gains[i] != 0) canvas.drawLine(x, area.centerY(), x, y, fill)
            canvas.drawCircle(x, y, 13 * density, thumb)
            canvas.drawCircle(x, y, 13 * density, thumbRing)
            val g = gains[i]
            canvas.drawText(if (g > 0) "+$g" else "$g", x, 24 * density, value)
            canvas.drawText(hz(SoundSettings.BAND_HZ[i]), x, height - 8 * density, label)
        }
    }

    private fun hz(f: Int) = when {
        f >= 1000 && f % 1000 == 0 -> "${f / 1000} kHz"
        f >= 1000 -> "${f / 1000.0} kHz".replace('.', ',')
        else -> "$f Hz"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                active = gains.indices.minByOrNull { abs(columnX(it) - event.x) } ?: return false
            }
            MotionEvent.ACTION_MOVE -> {}
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active >= 0) onChange?.invoke(active, gains[active], true)
                active = -1
                return true
            }
            else -> return true
        }
        if (active < 0) return true
        val r = SoundSettings.BAND_RANGE
        val g = ((area.centerY() - event.y) / (area.height() / 2) * r).roundToInt().coerceIn(-r, r)
        if (g != gains[active]) {
            gains[active] = g
            invalidate()
            onChange?.invoke(active, g, false)
        }
        return true
    }
}
