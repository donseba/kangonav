package com.donseba.kangonav

import android.content.Context

/**
 * Which product this is. Here: kanGOnav, free and open: MapLibre with
 * Protomaps maps, Valhalla routes and the own search index, not a single Mapbox library. The
 * built-in map comes with a licence the customer enters (Licentie); without one the map panel holds
 * an app of your choice.
 */
object Variant {
    /** No Mapbox in this build: MapLibre is the only map engine, no Settings > Offline kaart. */
    const val MAPBOX = false

    /** No Mapbox token: no online search through Mapbox (the own search index instead). */
    fun mapboxToken(context: Context): String = ""
}
