package com.donseba.kangonav

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.sin

/**
 * A roundabout maneuver icon that colours only the part of the roundabout actually driven: the
 * entry at the bottom, the arc swept to the exit, and the exit arrow. The rest of the ring stays
 * faint. [exitDegrees] is Mapbox's roundabout angle (180 = straight through, smaller = nearer exit,
 * larger = further round). Right-hand traffic (counter-clockwise circulation) is assumed, matching
 * the Netherlands; the arc is swept from the 6 o'clock entry towards the 3 o'clock side first.
 */
class RoundaboutDrawable(exitDegrees: Float, color: Int) : Drawable() {

    val degrees = exitDegrees.coerceIn(25f, 335f)

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private val faint = Paint(stroke).apply { alpha = 55 }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
    private val oval = RectF()
    private val arrow = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val size = minOf(b.width(), b.height()).toFloat()
        val r = size * 0.18f
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val sw = (size * 0.072f).coerceAtLeast(3f)
        stroke.strokeWidth = sw
        faint.strokeWidth = sw

        // Faint full ring behind.
        canvas.drawCircle(cx, cy, r, faint)
        // Entry stub, down from the 6 o'clock point.
        canvas.drawLine(cx, cy + r, cx, cy + r + sw * 1.6f, stroke)
        // Driven arc: start at the bottom (90°) and sweep counter-clockwise by the exit angle.
        oval.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, 90f, -degrees, false, stroke)
        // Exit point on the ring, and a short stub + arrow pointing radially outward.
        val a = Math.toRadians((90f - degrees).toDouble())
        val ux = cos(a).toFloat()
        val uy = sin(a).toFloat()
        val ex = cx + r * ux
        val ey = cy + r * uy
        val sx = ex + ux * sw * 1.4f
        val sy = ey + uy * sw * 1.4f
        canvas.drawLine(ex, ey, sx, sy, stroke)
        // Arrowhead.
        val ah = sw * 1.8f
        val half = sw * 1.5f
        arrow.rewind()
        arrow.moveTo(sx + ux * ah, sy + uy * ah)
        arrow.lineTo(sx - uy * half, sy + ux * half)
        arrow.lineTo(sx + uy * half, sy - ux * half)
        arrow.close()
        canvas.drawPath(arrow, fill)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
