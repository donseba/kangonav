package com.donseba.kangonav

import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * One maneuver display: the card on the full map, or the banner of the compact nav panel. It
 * remembers what it shows, so the once-a-second updates only touch what changed (Android 9
 * re-inflates a drawable on every setImageResource, even for the same icon).
 */
class ManeuverView(
    private val icon: ImageView,
    private val distance: TextView,
    private val street: TextView,
    private val nextRow: View,
    private val nextIcon: ImageView,
    private val lanes: LinearLayout,
    private val laneSep: View?,
    private val arcColor: Int,
    private val laneValid: Int,
    private val laneDim: Int,
    private val laneSize: Int,
) {
    private var shownRes = 0
    private var shownDeg = -1f
    private var shownNext = 0
    private var shownLanes: List<MapConnector.Lane>? = null

    /** Forget what's shown (navigation ended), so the next trip draws everything afresh. */
    fun reset() {
        shownRes = 0
        shownDeg = -1f
        shownNext = 0
        shownLanes = null
    }

    fun render(g: MapConnector.Guidance) {
        // A roundabout draws the arc actually driven.
        val deg = g.roundaboutDeg
        if (deg != null) {
            if (deg != shownDeg) {
                icon.setImageDrawable(RoundaboutDrawable(deg, arcColor))
                shownDeg = deg
                shownRes = 0
            }
        } else if (g.maneuverIcon != shownRes) {
            icon.setImageResource(g.maneuverIcon)
            shownRes = g.maneuverIcon
            shownDeg = -1f
        }
        distance.setTextIfChanged(g.distance)
        street.setTextIfChanged(g.primary)
        val next = g.nextIcon
        nextRow.visibility = if (next != null) View.VISIBLE else View.GONE
        if (next != null && next != shownNext) {
            nextIcon.setImageResource(next)
            shownNext = next
        }
        renderLanes(g.lanes)
    }

    /** The lane strip; lanes that lead into the maneuver are highlighted. */
    private fun renderLanes(list: List<MapConnector.Lane>) {
        if (list == shownLanes) return
        shownLanes = list
        lanes.removeAllViews()
        val v = if (list.isEmpty()) View.GONE else View.VISIBLE
        lanes.visibility = v
        laneSep?.visibility = v
        val gap = laneSize / 6
        for (l in list) {
            lanes.addView(
                ImageView(lanes.context).apply {
                    setImageResource(l.icon)
                    setColorFilter(if (l.valid) laneValid else laneDim)
                    alpha = if (l.valid) 1f else 0.4f
                    layoutParams = LinearLayout.LayoutParams(laneSize, laneSize).apply { rightMargin = gap }
                },
            )
        }
    }
}
