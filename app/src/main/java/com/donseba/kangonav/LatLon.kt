package com.donseba.kangonav

import kotlin.math.PI
import kotlin.math.cos

/**
 * A position in degrees, the launcher's own: screens, search and saved places use this, never a map
 * provider's type, so the map behind the [MapConnector] can change.
 */
data class LatLon(val lat: Double, val lon: Double)

/** Straight-line distance in metres (equirectangular: plenty for a few hundred km). */
fun distanceM(a: LatLon, b: LatLon): Double {
    val x = (b.lon - a.lon) * cos((a.lat + b.lat) / 2 * PI / 180)
    val y = b.lat - a.lat
    return kotlin.math.sqrt(x * x + y * y) * 111_320.0
}
