package com.donseba.kangonav

/**
 * The seam between the launcher's screens and a map provider: the map on
 * the Home screen, the routes to choose from, turn-by-turn guidance and the car on the map. The
 * screens only talk to this, in the launcher's own types ([LatLon], [SavedPlace], [RouteChoice],
 * [RoutePrefs]), never in a provider's.
 *
 * The Savage Software launcher uses Mapbox: [MapNavigator] on a map set up by
 * [MapboxConnector.create]. kanGOnav will put a MapLibre one behind the same seam.
 */
interface MapConnector {

    /** The banner data while navigating; null means not navigating. */
    data class Guidance(
        val maneuverIcon: Int,
        /** Exit angle when the current maneuver is a roundabout (draws the driven arc); else null. */
        val roundaboutDeg: Float?,
        val distance: String,
        val primary: String,
        val nextIcon: Int?,
        val eta: String,
        val remainingDistance: String,
        val remainingTime: String,
        val delayMin: Int?,
        val lanes: List<Lane>,
    )

    /** One lane in the lane-guidance strip: its arrow + whether it's a valid lane to be in. */
    data class Lane(val icon: Int, val valid: Boolean)

    /**
     * The road under the car while the navigation engine follows it (on a trip, or in free drive):
     * its name, our speed and the posted limit, each null when not known. null = nothing to show.
     */
    data class RoadInfo(val street: String?, val speedKmh: Int, val limitKmh: Int?)

    // --- What the screen hears (set by the screen) ----------------------------------------------

    /** Turn-by-turn while navigating; null when the trip or preview ended. */
    var onGuidance: ((Guidance?) -> Unit)?

    /** The road under the car (street, speed, limit); null = nothing to show. */
    var onRoad: ((RoadInfo?) -> Unit)?

    /** Speaks an announcement (the device's TextToSpeech, wired by the screen); null = silent. */
    var speak: ((String) -> Unit)?

    /** A faster alternative is available (minutes saved), or null when none. */
    var onFasterRoute: ((Int?) -> Unit)?

    /** Route-preview mode: true = show the routes and the Start button. */
    var onPreview: ((Boolean) -> Unit)?

    /** A trip began towards this point (kept, to offer it again after a restart). */
    var onTripStarted: ((LatLon) -> Unit)?

    /** What routes avoid; asked at every route request. */
    var routePrefs: () -> RoutePrefs

    /** The routes on offer in the preview and which one is selected; empty when there is no choice. */
    var onChoices: ((List<RouteChoice>, Int) -> Unit)?

    /** No route avoids all that was asked (true): the routes shown ignore it. false = all met again. */
    var onAvoidIgnored: ((Boolean) -> Unit)?

    /** The stops still ahead changed. */
    var onStops: ((List<SavedPlace>) -> Unit)?

    /** The final destination was reached (the trip itself goes on until [stop]). */
    var onArrived: (() -> Unit)?

    /** A tap on the map itself (not on its own buttons). */
    var onMapTap: ((LatLon) -> Unit)?

    // --- Where things stand ---------------------------------------------------------------------

    /** Whether this map plans routes and guides; false: it only shows places (MapLibre, for now). */
    val canRoute: Boolean

    val previewing: Boolean
    val navigating: Boolean
    val stopsAhead: List<SavedPlace>

    /** Where the trip or preview goes, or null. */
    val target: LatLon?

    /** The middle of the map now. */
    val center: LatLon

    // --- Routes and the trip --------------------------------------------------------------------

    /** Show the route choices to [target] via [via], before the driver presses Start. */
    fun previewTo(target: LatLon, via: List<SavedPlace> = emptyList())

    /** Straight on to [target] (via [via]): the trip begins with the first route, without the choice. */
    fun navigateTo(target: LatLon, via: List<SavedPlace> = emptyList())

    /** Begin turn-by-turn on the chosen route after the preview. */
    fun startNavigation()

    /** Stop the preview or the trip, back to the plain map. */
    fun stop()

    /** Pick the route on the preview card at [index] (in the order of [onChoices]). */
    fun selectChoice(index: Int)

    /** A tap on the map in the preview or on a trip: switch to the route line it hit, if any. */
    fun selectRouteAt(point: LatLon)

    /** Switch to the offered faster route. */
    fun acceptFasterRoute()

    /** Add a stop where it costs the least detour, and ask for the routes again. */
    fun addStop(place: SavedPlace)

    /** Leave out the stop at [index] (0 = the next one). */
    fun removeStop(index: Int)

    /** Ask for the routes again (the avoid wishes changed). */
    fun refreshRoutes()

    /** The road ahead, up to [maxM] metres, for "along the route" searches; empty without a route. */
    fun routeAhead(maxM: Double): List<LatLon>

    // --- The car --------------------------------------------------------------------------------

    /** Show the car's position on the map (location permission granted). */
    fun showPuck()

    /** Follow the car on the plain map while the screen is visible. */
    fun startIdleLocation()

    fun stopIdleLocation()

    /** Street and speed limit without a route too. */
    fun startFreeDrive()

    /** Stop that: from onStop ([release] false) or when the setting goes off ([release] true). */
    fun stopFreeDrive(release: Boolean)

    // --- How the map looks ----------------------------------------------------------------------

    /** Shows [point] on the map (a place picked in a search), where there is no route to plan. */
    fun show(point: LatLon)

    /** Puts the camera there (in debug builds also to compare the map engines on the same view). */
    fun moveCamera(target: LatLon, zoom: Double, pitch: Double = 0.0, bearing: Double = 0.0)

    /**
     * The map was narrowed into the compact panel beside Radio/Muziek/Bellen (true) or is the full
     * Home map again; [bottomLift] pixels keep the map's credits above the panel's strip.
     */
    fun setCompact(compact: Boolean, bottomLift: Float)

    /** The light outside: "day", "dusk", "dawn" or "night" (see DayNight.mapPreset). */
    fun setLight(preset: String)

    /** Buildings flat (true) or in 3D (Settings > Navigatie). */
    fun setFlat(flat: Boolean)

    /** With the screen. [rebuilding]: the screen is only rebuilt, and a trip goes on into the new one. */
    fun destroy(rebuilding: Boolean = false)
}
