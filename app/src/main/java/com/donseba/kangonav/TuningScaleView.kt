package com.donseba.kangonav

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import java.util.Locale

/**
 * The FM tuning scale on the Radio screen: tick marks across the band with a label every 2.5 MHz and
 * a coloured pointer at the current frequency, like the mockup. Purely decorative/indicative — the
 * actual tuning is done with the seek buttons and presets. Set [freqMhz] to move the pointer.
 */
class TuningScaleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var minMhz = 87.5f
    var maxMhz = 108.0f
    var freqMhz = 100.0f
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val accent = TypedValue().let { tv ->
        context.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }

    @Suppress("DEPRECATION")
    private val secondary = resources.getColor(R.color.text_secondary)

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = secondary
        textSize = 12 * density
        textAlign = Paint.Align.CENTER
    }
    private val pointer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        strokeWidth = 3 * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val pad = 18 * density
        val left = paddingLeft + pad
        val right = width - paddingRight - pad
        val usable = right - left
        if (usable <= 0) return

        val top = paddingTop + 14 * density
        val tickBottom = height - paddingBottom - 24 * density
        val full = tickBottom - top

        fun xFor(mhz: Float) = left + (mhz - minMhz) / (maxMhz - minMhz) * usable

        var m = minMhz
        while (m <= maxMhz + 0.01f) {
            val x = xFor(m)
            val major = (Math.round(m * 10) % 25) == 0 // multiples of 2.5 MHz
            tick.color = secondary
            tick.alpha = if (major) 190 else 80
            tick.strokeWidth = (if (major) 2f else 1.5f) * density
            val h = if (major) full else full * 0.45f
            canvas.drawLine(x, tickBottom - h, x, tickBottom, tick)
            if (major) {
                canvas.drawText(
                    String.format(Locale.US, "%.1f", m),
                    x,
                    height - paddingBottom - 6 * density,
                    label,
                )
            }
            m += 0.5f
        }

        val px = xFor(freqMhz.coerceIn(minMhz, maxMhz))
        val dotY = top - 2 * density
        canvas.drawLine(px, dotY, px, tickBottom, pointer)
        canvas.drawCircle(px, dotY, 5 * density, pointer)
    }
}
