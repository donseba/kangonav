package com.donseba.kangonav

/*
 * The trip in terms of no particular map provider: what to avoid, how the routes on offer compare,
 * how fast is too fast. Mapbox (this launcher) and a free provider later (kanGOnav) each turn these
 * into their own requests and fill them from their own answers; the screens only see these.
 */

/** What the route should avoid (Settings > Navigatie, and the switches in the route preview). */
data class RoutePrefs(
    val avoidTolls: Boolean = false,
    val avoidMotorways: Boolean = false,
    val avoidFerries: Boolean = false,
) {
    val any: Boolean get() = avoidTolls || avoidMotorways || avoidFerries
}

/** One route on offer in the preview, as the driver compares them. */
data class RouteChoice(
    val durationSec: Double,
    val distanceM: Double,
    val toll: Boolean,
    val ferry: Boolean,
    /** Countries (ISO codes, e.g. "CH") whose motorways on this route need a vignette. */
    val vignettes: List<String>,
)

/** How far above the posted limit we drive. */
enum class Speeding { NONE, SLIGHT, OVER }

/** Up to [SPEEDING_SLIGHT_KMH] over the limit is [Speeding.SLIGHT] (orange), more is [Speeding.OVER] (red). */
fun speeding(speedKmh: Int, limitKmh: Int?): Speeding {
    val over = speedKmh - (limitKmh ?: return Speeding.NONE)
    return when {
        over <= 0 -> Speeding.NONE
        over <= SPEEDING_SLIGHT_KMH -> Speeding.SLIGHT
        else -> Speeding.OVER
    }
}

const val SPEEDING_SLIGHT_KMH = 5

/** Countries where driving the motorway needs a vignette (sticker or digital). */
val VIGNETTE_COUNTRIES = setOf("CH", "AT", "SI", "CZ", "SK", "HU", "RO", "BG")

/** "1 u 12 min", or "45 min" under the hour. */
fun formatTripDuration(seconds: Double): String {
    val m = kotlin.math.round(seconds / 60).toInt()
    return if (m >= 60) "${m / 60} u ${m % 60} min" else "$m min"
}

/** "84.2 km", or "650 m" under a kilometre. */
fun formatTripDistance(meters: Double): String =
    if (meters >= 1000) String.format("%.1f km", meters / 1000) else "${kotlin.math.round(meters).toInt()} m"
