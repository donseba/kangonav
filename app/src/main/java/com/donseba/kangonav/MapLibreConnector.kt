package com.donseba.kangonav

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.stadiamaps.ferrostar.core.location.toAndroidLocation
import com.stadiamaps.ferrostar.core.location.toUserLocation
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.OnCameraTrackingChangedListener
import org.maplibre.android.location.OnLocationCameraTransitionListener
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import uniffi.ferrostar.CourseFiltering
import uniffi.ferrostar.GeographicCoordinate
import uniffi.ferrostar.LocationBias
import uniffi.ferrostar.LocationSimulationState
import uniffi.ferrostar.ManeuverModifier
import uniffi.ferrostar.ManeuverType
import uniffi.ferrostar.NavState
import uniffi.ferrostar.NavigationControllerConfig
import uniffi.ferrostar.Navigator
import uniffi.ferrostar.Route
import uniffi.ferrostar.RouteDeviation
import uniffi.ferrostar.RouteDeviationTracking
import uniffi.ferrostar.SpokenInstruction
import uniffi.ferrostar.TripState
import uniffi.ferrostar.UserLocation
import uniffi.ferrostar.VisualInstruction
import uniffi.ferrostar.Waypoint
import uniffi.ferrostar.WaypointAdvanceMode
import uniffi.ferrostar.advanceLocationSimulation
import uniffi.ferrostar.createNavigator
import uniffi.ferrostar.locationSimulationFromCoordinates
import uniffi.ferrostar.stepAdvanceDistanceEntryAndExit
import uniffi.ferrostar.stepAdvanceDistanceToEndOfStep
import java.text.SimpleDateFormat
import java.time.Instant
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * The MapLibre side of the [MapConnector]: a
 * Protomaps map from a PMTiles file on the unit (per area, [Gebieden]; or one [KaartFile]) with routes from Valhalla, on the
 * unit or a server ([ValhallaRouter]) and turn-by-turn from Ferrostar's navigator. All free: MapLibre BSD-2,
 * Valhalla MIT, Ferrostar BSD-3, the map data OpenStreetMap. Chosen in Settings > Navigatie > Kaart
 * > Kaartmotor, next to Mapbox.
 *
 * Like the Mapbox side: [previewTo] shows the routes on offer and their cards, [startNavigation]
 * follows the chosen one with the camera behind the car, guidance in the banner, spoken
 * instructions, the street and the speed limit; off the route it asks for a new one. A trip goes on
 * when the screen is only rebuilt (see [destroy]). The car's position comes straight from the
 * system GPS; on the emulator the trip is driven along the route instead.
 */
class MapLibreConnector private constructor(
    private val activity: ComponentActivity,
    private val host: FrameLayout,
    private val mapView: MapView,
    private val accent: Int,
    private val routeSource: () -> ValhallaRouter.Source,
) : MapConnector {

    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var dark = true

    // Each theme has its own map and route colours; a theme change rebuilds the screen.
    private val theme = Apps(activity).theme
    private var centeredOnFix = false
    private var shown: LatLon? = null
    private var hint: TextView? = null
    private var locationReady = false

    // The file the current style draws, as path + time, so a newly fetched one is picked up.
    private var loadedFile: String? = null

    // Showing the "no licence" hint instead of the map (kanGOnav), so a licence entered meanwhile is picked up.
    private var licenceHint = false

    // MapLibre's MapView needs the activity's lifecycle handed on (Mapbox's finds it itself).
    private val lifecycle = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            mapView.onStart()
            // A map file fetched in Settings meanwhile, or a licence entered there: draw the map.
            if (map != null && (fileKey() != loadedFile || licenceHint != !Licentie.allowsMap(activity))) loadStyle()
        }

        override fun onResume(owner: LifecycleOwner) = mapView.onResume()

        override fun onPause(owner: LifecycleOwner) = mapView.onPause()

        override fun onStop(owner: LifecycleOwner) = mapView.onStop()
    }

    // What the screen hears; each is described on MapConnector.
    override var onGuidance: ((MapConnector.Guidance?) -> Unit)? = null
    override var onRoad: ((MapConnector.RoadInfo?) -> Unit)? = null
    override var speak: ((String) -> Unit)? = null
    override var onFasterRoute: ((Int?) -> Unit)? = null // no live traffic: never a faster route
    override var onPreview: ((Boolean) -> Unit)? = null
    override var onTripStarted: ((LatLon) -> Unit)? = null
    override var routePrefs: () -> RoutePrefs = { RoutePrefs() }
    override var onChoices: ((List<RouteChoice>, Int) -> Unit)? = null
    override var onAvoidIgnored: ((Boolean) -> Unit)? = null
    override var onStops: ((List<SavedPlace>) -> Unit)? = null
    override var onArrived: (() -> Unit)? = null
    override var onMapTap: ((LatLon) -> Unit)? = null

    // --- Where things stand ---------------------------------------------------------------------

    private enum class Mode { IDLE, PREVIEW, DRIVING }

    // A trip handed on by the previous screen (see destroy) is still being driven.
    private val handedOver: Handover? = handover.also { handover = null }
    private var mode = if (handedOver != null) Mode.DRIVING else Mode.IDLE

    override val canRoute = true
    override val previewing: Boolean get() = mode == Mode.PREVIEW
    override val navigating: Boolean get() = mode == Mode.DRIVING

    private var destination: LatLon? = handedOver?.destination
    override val target: LatLon? get() = destination

    // Stops on the way, in driving order; reached ones drop off the front.
    private val stops = handedOver?.stops.orEmpty().toMutableList()
    override val stopsAhead: List<SavedPlace> get() = stops.toList()

    override val center: LatLon
        get() = map?.cameraPosition?.target?.let { LatLon(it.latitude, it.longitude) } ?: START

    // The routes as Valhalla answered (the preview's cards keep this order) and the chosen one.
    private var routes: List<ValhallaRouter.Planned> = listOfNotNull(handedOver?.plan)
    private var selected = 0
    private var previewOrigin: LatLon? = null
    private var autoStart = false
    private var request = 0 // the newest route request; answers to older ones are dropped
    private var avoidIgnored = false

    // The trip: Ferrostar's navigator on the chosen route and where it stands.
    private var navigator: Navigator? = handedOver?.navigator
    private var navState: NavState? = handedOver?.state
    private var lastSpoken: UUID? = handedOver?.lastSpoken
    private var arrived = false
    private var lastReroute = 0L
    private var rerouteFrom: LatLon? = null
    private var routeIndex = handedOver?.routeIndex ?: 0 // how far along the route line the car is
    private var lastLocation: Location? = handedOver?.lastLocation
    private var lastRoad: MapConnector.RoadInfo? = null
    private var compact = false

    private val etaFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    // --- Routes and the trip --------------------------------------------------------------------

    /** Show the route choices to [target] via [via] (overview + cards), before the driver presses Start. */
    override fun previewTo(target: LatLon, via: List<SavedPlace>) {
        if (mode == Mode.DRIVING) endFollowing()
        destination = target
        stops.clear()
        stops += via
        onStops?.invoke(stopsAhead)
        shown = null
        drawShown()
        mode = Mode.PREVIEW
        onPreview?.invoke(true)
        val origin = lastLocation?.let { LatLon(it.latitude, it.longitude) } ?: activity.lastFix() ?: center
        previewOrigin = origin
        requestRoutes(origin.toUserLocation())
    }

    /** Straight on to [target] (via [via]): the trip begins with the first route, without the choice. */
    override fun navigateTo(target: LatLon, via: List<SavedPlace>) {
        previewTo(target, via)
        autoStart = true
    }

    /** Begin turn-by-turn on the chosen route after the preview. */
    override fun startNavigation() {
        if (mode != Mode.PREVIEW) return
        val plan = routes.getOrNull(selected) ?: return
        mode = Mode.DRIVING
        onChoices?.invoke(emptyList(), -1)
        onPreview?.invoke(false)
        routes = listOf(plan)
        selected = 0
        drawRoutes()
        follow(plan.route)
        destination?.let { onTripStarted?.invoke(it) }
        cameraFollow()
        if (Device.isEmulator) simulate(plan.line)
    }

    /** Stop the preview or the trip, back to the plain map with the car. */
    override fun stop() {
        if (mode == Mode.IDLE) return
        mode = Mode.IDLE
        autoStart = false
        request++
        destination = null
        routes = emptyList()
        selected = 0
        stops.clear()
        onStops?.invoke(emptyList())
        onChoices?.invoke(emptyList(), -1)
        if (avoidIgnored) {
            avoidIgnored = false
            onAvoidIgnored?.invoke(false)
        }
        onPreview?.invoke(false)
        endFollowing()
        // Valhalla on the unit lets go of its tiles until the next route (off the main thread: it
        // waits for a route still being worked out).
        Thread({ UnitValhalla.close() }, "routes-sluiten").start()
        drawRoutes()
        road(null)
        if (!screenUp) stopGps()
        // Back to a plain north-up map around the car.
        mapView.setMaximumFps(PLAIN_FPS)
        locationComponent()?.cameraMode = CameraMode.NONE
        val m = map
        if (m != null) {
            val at = lastLocation?.let { LatLng(it.latitude, it.longitude) } ?: m.cameraPosition.target
            m.cameraPosition = CameraPosition.Builder().target(at).zoom(13.0).tilt(0.0).bearing(0.0)
                .padding(0.0, 0.0, 0.0, 0.0).build()
        }
        onGuidance?.invoke(null)
    }

    /** Pick the route on the preview card at [index]. */
    override fun selectChoice(index: Int) {
        if (mode != Mode.PREVIEW || index !in routes.indices || index == selected) return
        selected = index
        drawRoutes()
        onChoices?.invoke(routes.map { it.choice }, selected)
        checkAvoid()
    }

    /** A tap in the preview: the route line or label under it becomes the chosen one. */
    override fun selectRouteAt(point: LatLon) {
        val m = map ?: return
        if (mode != Mode.PREVIEW || routes.size < 2) return
        val at = m.projection.toScreenLocation(LatLng(point.lat, point.lon))
        val r = activity.dp(TAP_DP).toFloat()
        val hit = m.queryRenderedFeatures(RectF(at.x - r, at.y - r, at.x + r, at.y + r), LABEL_LAYER, SEL_LAYER, ALT_LAYER)
        hit.firstNotNullOfOrNull { it.getNumberProperty("i")?.toInt() }?.let(::selectChoice)
    }

    override fun acceptFasterRoute() = Unit

    /** Adds a stop where it costs the least detour, and asks for the routes again. */
    override fun addStop(place: SavedPlace) {
        val target = destination ?: return
        if (mode == Mode.IDLE) return
        val from = origin()?.let { SavedPlace("", "", it.lat, it.lon) }
        val legs = listOfNotNull(from) + stops + SavedPlace("", "", target.lat, target.lon)
        fun d(a: SavedPlace, b: SavedPlace) = distanceM(LatLon(a.lat, a.lng), LatLon(b.lat, b.lng))
        val offset = if (from != null) 1 else 0
        val at = (0..stops.size).minByOrNull { i ->
            val a = legs.getOrNull(i + offset - 1)
            val b = legs[i + offset]
            if (a == null) d(place, b) else d(a, place) + d(place, b) - d(a, b)
        } ?: stops.size
        stops.add(at, place)
        stopsChanged()
    }

    override fun removeStop(index: Int) {
        if (index !in stops.indices) return
        stops.removeAt(index)
        stopsChanged()
    }

    private fun stopsChanged() {
        onStops?.invoke(stopsAhead)
        if (mode != Mode.IDLE) origin()?.let { requestRoutes(it.toUserLocation(), driving = mode == Mode.DRIVING) }
    }

    /** Ask for the routes again (the avoid wishes changed): in the preview, or on the way. */
    override fun refreshRoutes() {
        if (mode == Mode.IDLE) return
        origin()?.let { requestRoutes(it.toUserLocation(), driving = mode == Mode.DRIVING) }
    }

    // Where a new request starts: the preview keeps its first start, a trip starts where the car is.
    private fun origin(): LatLon? = when (mode) {
        Mode.DRIVING -> lastLocation?.let { LatLon(it.latitude, it.longitude) }
        else -> previewOrigin
    } ?: activity.lastFix()

    /** The rest of the chosen route (from the car on a trip), up to [maxM] metres. */
    override fun routeAhead(maxM: Double): List<LatLon> {
        val line = routes.getOrNull(selected)?.line ?: return emptyList()
        val from = if (mode == Mode.DRIVING) routeIndex.coerceIn(0, (line.size - 1).coerceAtLeast(0)) else 0
        val out = ArrayList<LatLon>()
        var length = 0.0
        for (i in from until line.size) {
            if (out.isNotEmpty()) length += distanceM(out.last(), line[i])
            out += line[i]
            if (length >= maxM) break
        }
        return out
    }

    /**
     * Asks Valhalla for routes from [from]: for the preview (cards and overview), or on a trip
     * ([driving]: a stop changed, or off the route) where the first one is followed at once.
     */
    private fun requestRoutes(from: UserLocation, driving: Boolean = false) {
        val to = destination ?: return
        val id = ++request
        val prefs = routePrefs()
        ValhallaRouter.request(
            activity, routeSource(), from, stops.map { it.point }, to, prefs, AppLanguage.current(activity).tag,
        ) { result ->
            if (id != request || destination != to || mode == Mode.IDLE) return@request
            val list = result.getOrNull()
            if (list.isNullOrEmpty()) return@request routeFailed(result.exceptionOrNull()?.message)
            if (driving || mode == Mode.DRIVING) {
                routes = listOf(list.first())
                selected = 0
                drawRoutes()
                follow(list.first().route)
                if (Device.isEmulator) simulate(list.first().line)
                return@request
            }
            routes = list
            selected = 0
            checkAvoid()
            drawRoutes()
            if (autoStart) {
                autoStart = false
                startNavigation()
                return@request
            }
            onChoices?.invoke(routes.map { it.choice }, selected)
            overview()
        }
    }

    private fun routeFailed(why: String?) {
        Toast.makeText(activity, activity.getString(R.string.route_failed, why ?: "?"), Toast.LENGTH_LONG).show()
        // In the preview, back to the plain map; on a trip the route being driven stays.
        if (mode == Mode.PREVIEW) stop()
    }

    /** Valhalla only weighs the avoid wishes: say so when the chosen route still has a toll or ferry. */
    private fun checkAvoid() {
        val prefs = routePrefs()
        val choice = routes.getOrNull(selected)?.choice ?: return
        val ignored = (prefs.avoidTolls && choice.toll) || (prefs.avoidFerries && choice.ferry)
        if (ignored == avoidIgnored) return
        avoidIgnored = ignored
        onAvoidIgnored?.invoke(ignored)
    }

    // --- Following the route (Ferrostar) --------------------------------------------------------

    /** Ferrostar's navigator on [route], started where the car is. */
    private fun follow(route: Route) {
        navigator?.destroy()
        val nav = createNavigator(route, navigationConfig(), false)
        navigator = nav
        arrived = false
        routeIndex = 0
        val here = lastLocation?.toUserLocation()
            ?: route.geometry.first().let { LatLon(it.lat, it.lng).toUserLocation() }
        val state = nav.getInitialState(here)
        navState = state
        onTripState(state.tripState, here.toAndroidLocation())
    }

    private fun endFollowing() {
        stopSimulation()
        navigator?.destroy()
        navigator = null
        navState = null
        lastSpoken = null
        arrived = false
        rerouteFrom = null
        mapView.removeCallbacks(refollow)
    }

    /** A new position on a trip: Ferrostar says where on the route that is and what comes next. */
    private fun drive(fix: Location) {
        val nav = navigator ?: return
        val state = navState ?: return
        val next = runCatching { nav.updateUserLocation(fix.toUserLocation(), state) }
            .onFailure { Log.w(TAG, "Navigator update failed", it) }
            .getOrNull() ?: return
        navState = next
        onTripState(next.tripState, fix)
    }

    private fun onTripState(trip: TripState, fix: Location) {
        when (trip) {
            is TripState.Navigating -> {
                // The car on the route line, pointing along it.
                val snapped = trip.snappedUserLocation.toAndroidLocation().apply { if (fix.hasSpeed()) speed = fix.speed }
                pushPuck(snapped)
                advanceRouteIndex(snapped)
                guidance(trip)
                speakOnce(trip.spokenInstruction)
                road(trip, fix)
                stopsReached(trip.remainingWaypoints)
                if (trip.deviation is RouteDeviation.Deviation) reroute(fix)
            }
            is TripState.Complete -> {
                pushPuck(fix)
                val speed = if (fix.hasSpeed()) (fix.speed * 3.6f).roundToInt().coerceAtLeast(0) else 0
                road(MapConnector.RoadInfo(lastRoad?.street, speed, null))
                if (!arrived) {
                    arrived = true
                    Log.i(TAG, "Arrived")
                    onArrived?.invoke()
                }
            }
            else -> pushPuck(fix)
        }
    }

    /** Off the route: a new one from here, at most every [REROUTE_MIN_MS] and after real movement. */
    private fun reroute(fix: Location) {
        val here = LatLon(fix.latitude, fix.longitude)
        val now = SystemClock.elapsedRealtime()
        if (now - lastReroute < REROUTE_MIN_MS) return
        if (rerouteFrom?.let { distanceM(it, here) < REROUTE_MIN_M } == true) return
        lastReroute = now
        rerouteFrom = here
        Log.i(TAG, "Off the route: asking for a new one")
        requestRoutes(fix.toUserLocation(), driving = true)
    }

    /** The stops passed drop off the front (Ferrostar keeps the waypoints still ahead). */
    private fun stopsReached(remaining: List<Waypoint>) {
        if (stops.isEmpty()) return
        val start = routes.getOrNull(selected)?.route?.waypoints?.firstOrNull()?.coordinate
        val left = (remaining.count { it.coordinate != start } - 1).coerceAtLeast(0)
        if (stops.size <= left) return
        while (stops.size > left) stops.removeAt(0)
        onStops?.invoke(stopsAhead)
    }

    private fun speakOnce(instruction: SpokenInstruction?) {
        if (instruction == null || instruction.utteranceId == lastSpoken) return
        lastSpoken = instruction.utteranceId
        Log.i(TAG, "Says: ${instruction.text}")
        speak?.invoke(instruction.text)
    }

    private fun advanceRouteIndex(at: Location) {
        val line = routes.getOrNull(selected)?.line ?: return
        val here = LatLon(at.latitude, at.longitude)
        val end = minOf(line.size - 1, routeIndex + INDEX_WINDOW)
        var best = routeIndex
        var bestD = Double.MAX_VALUE
        for (i in routeIndex..end) {
            val d = distanceM(line[i], here)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        routeIndex = best
    }

    private fun navigationConfig() = NavigationControllerConfig(
        WaypointAdvanceMode.WaypointWithinRange(WAYPOINT_RANGE_M),
        stepAdvanceDistanceEntryAndExit(30u, 5u, 32u),
        stepAdvanceDistanceToEndOfStep(10u, 32u),
        // A car's GPS is often 10–20 m off; worse fixes don't count as leaving the route.
        RouteDeviationTracking.StaticThreshold(25u, OFF_ROUTE_M),
        CourseFiltering.SNAP_TO_ROUTE,
    )

    // --- The banner -----------------------------------------------------------------------------

    private fun guidance(trip: TripState.Navigating) {
        val steps = trip.remainingSteps
        // The banner during a step announces the maneuver at its end. A "keep left/right" just
        // before the real maneuver is only lane positioning: look through it (as on the Mapbox side).
        var primary = trip.visualInstruction?.primaryContent
        var shownStep = 0
        var toManeuver = trip.progress.distanceToNextManeuver
        if (primary?.maneuverType in LOOK_THROUGH_TYPES) {
            val next = steps.getOrNull(1)
            val np = next?.visualInstructions?.firstOrNull()?.primaryContent
            if (next != null && np != null && next.distance <= LOOK_THROUGH_MAX_M) {
                primary = np
                shownStep = 1
                toManeuver += next.distance
            }
        }
        val then = steps.getOrNull(shownStep + 1)?.visualInstructions?.firstOrNull()?.primaryContent
        val degrees = primary?.roundaboutExitDegrees?.toInt()?.toDouble()
        // On the last step (the arrival itself) there is no banner left: show the flag.
        val arriving = primary == null && steps.size <= 1
        onGuidance?.invoke(
            MapConnector.Guidance(
                maneuverIcon = if (arriving) R.drawable.ic_nav_arrive else iconFor(primary?.maneuverType, primary?.maneuverModifier, degrees),
                roundaboutDeg = degrees?.toFloat()?.takeIf { primary?.maneuverType in ROUNDABOUT_TYPES && it > 0f },
                distance = formatTripDistance(toManeuver),
                primary = primary?.text.orEmpty().ifEmpty {
                    steps.firstOrNull()?.let { if (arriving) it.instruction else it.roadName }?.takeIf { it.isNotBlank() }
                        ?: activity.getString(R.string.nav_go)
                },
                nextIcon = then?.let { iconFor(it.maneuverType, it.maneuverModifier, it.roundaboutExitDegrees?.toInt()?.toDouble()) },
                eta = etaFormat.format(Date(System.currentTimeMillis() + (trip.progress.durationRemaining * 1000).toLong())),
                remainingDistance = formatTripDistance(trip.progress.distanceRemaining),
                remainingTime = formatTripDuration(trip.progress.durationRemaining),
                delayMin = null,
                lanes = lanesFrom(trip.visualInstruction),
            ),
        )
    }

    /** A maneuver as one of the arrow icons (the same set as the Mapbox side). */
    private fun iconFor(type: ManeuverType?, modifier: ManeuverModifier?, degrees: Double?): Int = when {
        type == ManeuverType.ARRIVE -> R.drawable.ic_nav_arrive
        type in ROUNDABOUT_TYPES -> when {
            degrees != null && degrees > 0.0 && degrees < 135.0 -> R.drawable.ic_nav_roundabout_right
            degrees != null && degrees > 225.0 -> R.drawable.ic_nav_roundabout_left
            degrees != null && degrees > 0.0 -> R.drawable.ic_nav_roundabout
            modifier in LEFTS -> R.drawable.ic_nav_roundabout_left
            modifier in RIGHTS -> R.drawable.ic_nav_roundabout_right
            else -> R.drawable.ic_nav_roundabout
        }
        type in LEAN_TYPES -> when (modifier) {
            in LEFTS, ManeuverModifier.SLIGHT_LEFT -> R.drawable.ic_nav_slight_left
            in RIGHTS, ManeuverModifier.SLIGHT_RIGHT -> R.drawable.ic_nav_slight_right
            else -> R.drawable.ic_nav_straight
        }
        else -> when (modifier) {
            ManeuverModifier.U_TURN -> R.drawable.ic_nav_uturn
            in LEFTS -> R.drawable.ic_nav_left
            in RIGHTS -> R.drawable.ic_nav_right
            ManeuverModifier.SLIGHT_LEFT -> R.drawable.ic_nav_slight_left
            ManeuverModifier.SLIGHT_RIGHT -> R.drawable.ic_nav_slight_right
            else -> R.drawable.ic_nav_straight
        }
    }

    /** The lane strip: an arrow per lane, highlighted where it leads into the maneuver. */
    private fun lanesFrom(instruction: VisualInstruction?): List<MapConnector.Lane> {
        val lanes = instruction?.subContent?.laneInfo ?: instruction?.primaryContent?.laneInfo ?: return emptyList()
        return lanes.map { lane ->
            val dir = lane.activeDirection?.takeIf { lane.active } ?: lane.directions.firstOrNull()
            val icon = when (dir) {
                "left", "sharp left" -> R.drawable.ic_nav_left
                "right", "sharp right" -> R.drawable.ic_nav_right
                "slight left" -> R.drawable.ic_nav_slight_left
                "slight right" -> R.drawable.ic_nav_slight_right
                "uturn" -> R.drawable.ic_nav_uturn
                else -> R.drawable.ic_nav_straight
            }
            MapConnector.Lane(icon, lane.active)
        }
    }

    /** The street under the car, our speed, and the limit (from Valhalla's annotations). */
    private fun road(trip: TripState.Navigating, fix: Location) {
        val limit = trip.annotationJson
            ?.let { runCatching { JSONObject(it).optJSONObject("maxspeed") }.getOrNull() }
            ?.takeIf { it.has("speed") }
            ?.let { m -> m.optDouble("speed").let { if (m.optString("unit") == "mph") it * 1.60934 else it }.roundToInt() }
        val street = trip.remainingSteps.firstOrNull()?.roadName?.takeIf { it.isNotBlank() }
        val speed = if (fix.hasSpeed()) (fix.speed * 3.6f).roundToInt().coerceAtLeast(0) else 0
        road(MapConnector.RoadInfo(street, speed, limit))
    }

    private fun road(info: MapConnector.RoadInfo?) {
        // No fix for a while (a garage, GPS lost): don't leave an old street and speed up.
        mapView.removeCallbacks(roadGone)
        if (info != null) mapView.postDelayed(roadGone, ROAD_STALE_MS)
        if (info == lastRoad) return
        lastRoad = info
        onRoad?.invoke(info)
    }

    private val roadGone = Runnable { road(null) }

    // --- The car's position ---------------------------------------------------------------------

    private val gps = LocationListenerCompat { fix -> onFix(fix, simulated = false) }
    private var listening = false
    private var screenUp = false

    /** Start following the device GPS (the activity's onStart). */
    override fun startIdleLocation() {
        screenUp = true
        startGps()
        if (!centeredOnFix && mode == Mode.IDLE) {
            val fix = activity.lastFix() ?: return
            val m = map ?: return
            centeredOnFix = true
            m.cameraPosition = CameraPosition.Builder().target(LatLng(fix.lat, fix.lon)).build()
        }
    }

    /** The activity's onStop: a trip keeps its GPS (guidance and voice go on behind other apps). */
    override fun stopIdleLocation() {
        screenUp = false
        if (mode != Mode.DRIVING) stopGps()
    }

    override fun showPuck() = startGps()

    @SuppressLint("MissingPermission") // checked just above
    private fun startGps() {
        if (listening) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val lm = activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        if (LocationManager.GPS_PROVIDER !in lm.allProviders) return
        runCatching {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { onFix(it, simulated = false) }
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, FIX_MS, 0f, gps, Looper.getMainLooper())
            listening = true
        }.onFailure { Log.w(TAG, "No GPS updates for the map", it) }
    }

    private fun stopGps() {
        if (!listening) return
        listening = false
        runCatching { (activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(gps) }
    }

    private fun onFix(fix: Location, simulated: Boolean) {
        if (simulation != null && !simulated) return // the emulator's trip is driven along the route
        lastLocation = fix
        if (mode == Mode.DRIVING) return drive(fix)
        pushPuck(fix)
        if (!centeredOnFix && mode == Mode.IDLE) {
            val m = map ?: return
            centeredOnFix = true
            m.cameraPosition = CameraPosition.Builder().target(LatLng(fix.latitude, fix.longitude)).build()
        }
    }

    private fun pushPuck(location: Location) {
        if (!locationReady) return
        runCatching { locationComponent()?.forceLocationUpdate(location) }
    }

    private fun locationComponent(): LocationComponent? = map?.locationComponent?.takeIf { locationReady }

    /** MapLibre's car on the map, fed by us (GPS, or the route-snapped position on a trip). */
    private fun activateLocation(s: Style) {
        val m = map ?: return
        if (locationReady) return
        runCatching {
            val lc = m.locationComponent
            val look = LocationComponentOptions.builder(activity)
                .gpsDrawable(R.drawable.ic_nav_puck)
                .accuracyAlpha(0f)
                .elevation(0f)
                .pulseEnabled(false)
                .minZoomIconScale(1.0f)
                .maxZoomIconScale(1.6f)
                .build()
            lc.activateLocationComponent(
                LocationComponentActivationOptions.builder(activity, s)
                    .useDefaultLocationEngine(false)
                    .locationComponentOptions(look)
                    .build(),
            )
            lc.isLocationComponentEnabled = true
            lc.renderMode = RenderMode.GPS
            lc.cameraMode = CameraMode.NONE
            // Panning the map on a trip lets go of the car; it comes back after a while.
            lc.addOnCameraTrackingChangedListener(object : OnCameraTrackingChangedListener {
                override fun onCameraTrackingDismissed() {
                    if (mode != Mode.DRIVING) return
                    mapView.removeCallbacks(refollow)
                    mapView.postDelayed(refollow, REFOLLOW_MS)
                }

                override fun onCameraTrackingChanged(currentMode: Int) = Unit
            })
            locationReady = true
            lastLocation?.let(::pushPuck)
        }.onFailure { Log.w(TAG, "No car on the map", it) }
    }

    private val refollow = Runnable { if (mode == Mode.DRIVING) cameraFollow() }

    /** The driving view: behind and above the car, which sits low on the map. */
    private fun cameraFollow() {
        val lc = locationComponent() ?: return
        mapView.setMaximumFps(DRIVING_FPS)
        // The padding only takes while tracking: set it once the camera has started following.
        lc.setCameraMode(
            CameraMode.TRACKING_GPS, FOLLOW_ANIM_MS, FOLLOW_ZOOM, null, FOLLOW_PITCH,
            object : OnLocationCameraTransitionListener {
                override fun onLocationCameraTransitionFinished(cameraMode: Int) {
                    if (mode == Mode.DRIVING) lc.paddingWhileTracking(followPadding(), FOLLOW_ANIM_MS)
                }

                override fun onLocationCameraTransitionCanceled(cameraMode: Int) = Unit
            },
        )
    }

    // The car is in the middle of the padded area: a tall top padding puts it low on the map.
    private fun followPadding(): DoubleArray {
        val h = mapView.height.toDouble().takeIf { it > 0 } ?: 600.0
        return if (compact) {
            doubleArrayOf(0.0, h * 0.35, 0.0, activity.dp(150).toDouble())
        } else {
            doubleArrayOf(0.0, h * 0.5, 0.0, 0.0)
        }
    }

    // --- The emulator's drive -------------------------------------------------------------------

    // The emulator's GPS doesn't reach the apps: there the trip is driven along the route line.
    private var simulation: LocationSimulationState? = null
    private val simulationTick = object : Runnable {
        override fun run() {
            val s = simulation ?: return
            val atEnd = s.remainingLocations.isEmpty()
            val next = if (atEnd) s else runCatching { advanceLocationSimulation(s) }.getOrNull() ?: return
            simulation = next
            // At the end the car stands still a while: like a real GPS it keeps reporting, so
            // Ferrostar sees the arrival.
            val loc = next.currentLocation.toAndroidLocation().apply {
                speed = if (atEnd) 0f else SIM_STEP_M / (SIM_TICK_MS / 1000f)
                time = System.currentTimeMillis()
            }
            onFix(loc, simulated = true)
            if (!atEnd || ++simulationEndTicks < SIM_END_TICKS) mapView.postDelayed(this, SIM_TICK_MS)
        }
    }
    private var simulationEndTicks = 0

    private fun simulate(line: List<LatLon>) {
        stopSimulation()
        if (line.size < 2) return
        simulation = runCatching {
            locationSimulationFromCoordinates(line.map { GeographicCoordinate(it.lat, it.lon) }, SIM_STEP_M.toDouble(), LocationBias.None)
        }.onFailure { Log.w(TAG, "No simulated drive", it) }.getOrNull() ?: return
        simulationEndTicks = 0
        mapView.postDelayed(simulationTick, SIM_TICK_MS)
    }

    private fun stopSimulation() {
        simulation = null
        mapView.removeCallbacks(simulationTick)
    }

    // Debug builds on the emulator: leave the route to test rerouting (straight east for 500 m):
    //   adb shell am broadcast -p com.donseba.kangonav -a com.donseba.kangonav.OFF_ROUTE
    private val offRoute = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            val here = lastLocation ?: return
            if (mode != Mode.DRIVING) return
            simulate((0..50).map { LatLon(here.latitude, here.longitude + it * 0.00014) })
        }
    }
    private var offRouteHook = false

    // --- How the map looks ----------------------------------------------------------------------

    override fun startFreeDrive() = Unit // the street and limit come with a route only, for now

    override fun stopFreeDrive(release: Boolean) = Unit

    /** The compact panel beside Radio/Muziek/Bellen: the car higher, the credits above the strip. */
    override fun setCompact(compact: Boolean, bottomLift: Float) {
        this.compact = compact
        this.bottomLift = bottomLift
        val m = map ?: return
        val ui = m.uiSettings
        ui.isCompassEnabled = !compact
        val lift = bottomLift.toInt()
        ui.setLogoMargins(ui.logoMarginLeft, ui.logoMarginTop, ui.logoMarginRight, baseLogoBottom + lift)
        ui.setAttributionMargins(ui.attributionMarginLeft, ui.attributionMarginTop, ui.attributionMarginRight, baseAttributionBottom + lift)
        if (mode == Mode.DRIVING) locationComponent()?.paddingWhileTracking(followPadding())
    }

    private var baseLogoBottom = 0
    private var baseAttributionBottom = 0
    private var bottomLift = 0f

    override fun setFlat(flat: Boolean) = Unit // Protomaps has no 3D buildings to switch

    /** Light by day, dark otherwise (the screens are dark then too). A change reloads the style. */
    override fun setLight(preset: String) {
        val wantDark = preset != "day"
        if (wantDark == dark) return
        dark = wantDark
        loadStyle()
    }

    override fun show(point: LatLon) {
        shown = point
        map?.animateCamera(
            CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder().target(LatLng(point.lat, point.lon)).zoom(SHOW_ZOOM).tilt(0.0).bearing(0.0).build(),
            ),
        )
        drawShown()
    }

    override fun moveCamera(target: LatLon, zoom: Double, pitch: Double, bearing: Double) {
        map?.cameraPosition =
            CameraPosition.Builder().target(LatLng(target.lat, target.lon)).zoom(zoom).tilt(pitch).bearing(bearing).build()
    }

    /** All routes of the preview in view, clear of the cards on the left and the bar below. */
    private fun overview() {
        val m = map ?: return
        val points = routes.flatMap { it.line }.map { LatLng(it.lat, it.lon) }
        if (points.size < 2) return
        locationComponent()?.cameraMode = CameraMode.NONE
        val bounds = LatLngBounds.Builder().includes(points).build()
        val padding = intArrayOf(activity.dp(PREVIEW_PANEL_DP + 50), activity.dp(70), activity.dp(60), activity.dp(60))
        val fit = m.getCameraForLatLngBounds(bounds, padding, 0.0, 0.0) ?: return
        // A very short route would zoom in endlessly (and draw the map heavily overzoomed).
        val camera = CameraPosition.Builder(fit).zoom(minOf(fit.zoom, OVERVIEW_MAX_ZOOM)).build()
        m.animateCamera(CameraUpdateFactory.newCameraPosition(camera), OVERVIEW_MS)
    }

    /** The route lines (chosen on top, in the accent colour) and, in the preview, their labels. */
    private fun drawRoutes() {
        val s = style ?: return
        ensureRouteLayers(s)
        val lines = routes.mapIndexed { i, plan ->
            Feature.fromGeometry(LineString.fromLngLats(plan.line.map { Point.fromLngLat(it.lon, it.lat) })).apply {
                addNumberProperty("i", i)
                addBooleanProperty("sel", i == selected)
            }
        }
        s.getSourceAs<GeoJsonSource>(ROUTES)?.setGeoJson(FeatureCollection.fromFeatures(lines))
        s.getSourceAs<GeoJsonSource>(LABELS)?.setGeoJson(FeatureCollection.fromFeatures(if (mode == Mode.PREVIEW) labels(s) else emptyList()))
    }

    /** A pill per route: "Snelste" on the quickest, "+X min" on the rest (as on the Mapbox side). */
    private fun labels(s: Style): List<Feature> {
        val durations = routes.map { it.choice.durationSec }
        val fastest = durations.indices.minByOrNull { durations[it] } ?: return emptyList()
        return routes.mapIndexedNotNull { i, plan ->
            if (plan.line.size < 2) return@mapIndexedNotNull null
            val text = if (i == fastest) {
                activity.getString(R.string.route_fastest)
            } else {
                "+" + formatTripDuration(maxOf(durations[i] - durations[fastest], 60.0))
            }
            val bg = when (i) {
                selected -> accent
                fastest -> ContextCompat.getColor(activity, R.color.route_faster)
                else -> ContextCompat.getColor(activity, R.color.route_label_other)
            }
            val image = "kangoo-route-label-$i"
            s.addImage(image, pill(text, bg))
            val at = plan.line[((plan.line.size - 1) * (0.4 + i * 0.17).coerceIn(0.1, 0.85)).toInt()]
            Feature.fromGeometry(Point.fromLngLat(at.lon, at.lat)).apply {
                addNumberProperty("i", i)
                addStringProperty("img", image)
            }
        }
    }

    private fun pill(text: String, bg: Int): Bitmap {
        val view = TextView(activity).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(activity, R.color.on_accent))
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(activity.dp(13), activity.dp(7), activity.dp(13), activity.dp(7))
            background = GradientDrawable().apply {
                cornerRadius = activity.dp(16).toFloat()
                setColor(bg)
                setStroke(activity.dp(2), 0x55FFFFFF)
            }
        }
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(spec, spec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bitmap = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun ensureRouteLayers(s: Style) {
        if (s.getSource(ROUTES) != null) return
        s.addSource(GeoJsonSource(ROUTES))
        s.addSource(GeoJsonSource(LABELS))
        // Under the map's names, above its roads.
        val below = s.layers.firstOrNull { it is SymbolLayer }?.id
        val width = { scale: Float ->
            Expression.interpolate(
                Expression.exponential(1.5f), Expression.zoom(),
                Expression.stop(10, 4f * scale), Expression.stop(14, 7f * scale), Expression.stop(18, 18f * scale),
            )
        }
        val casing = LineLayer(CASING_LAYER, ROUTES).withProperties(
            PropertyFactory.lineColor(Color.parseColor(if (dark) theme.routeCasing.second else theme.routeCasing.first)),
            PropertyFactory.lineWidth(width(1.45f)),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )
        val alt = LineLayer(ALT_LAYER, ROUTES).withProperties(
            PropertyFactory.lineColor(Color.parseColor(if (dark) theme.routeAlt.second else theme.routeAlt.first)),
            PropertyFactory.lineWidth(width(1f)),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        ).withFilter(Expression.eq(Expression.get("sel"), Expression.literal(false)))
        val sel = LineLayer(SEL_LAYER, ROUTES).withProperties(
            PropertyFactory.lineColor(accent),
            PropertyFactory.lineWidth(width(1f)),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        ).withFilter(Expression.eq(Expression.get("sel"), Expression.literal(true)))
        listOf(casing, alt, sel).forEach { if (below != null) s.addLayerBelow(it, below) else s.addLayer(it) }
        s.addLayer(
            SymbolLayer(LABEL_LAYER, LABELS).withProperties(
                PropertyFactory.iconImage(Expression.get("img")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
        )
    }

    /**
     * The map to draw: the area around the camera ([Gebieden]); outside every area the one drawn now
     * stays, and without areas the single map file ([KaartFile]).
     */
    private fun chosenMap(): File? {
        val current = loadedFile?.substringBeforeLast('@')?.let(::File)?.takeIf { it.isFile }
        val center = map?.cameraPosition?.target?.let { LatLon(it.latitude, it.longitude) }
        return center?.let { Gebieden.mapAt(activity, it, current) }
            ?: current
            ?: Gebieden.anyMap(activity)
            ?: KaartFile.current(activity)
    }

    private fun fileKey(): String? = chosenMap()?.let { "${it.absolutePath}@${it.lastModified()}" }

    /** Into another area (driving or panning): draw that area's map. */
    private fun checkArea() {
        if (map != null && style != null && fileKey() != loadedFile) loadStyle()
    }

    /** The light or dark style from the assets, pointed at the map file on the unit. */
    private fun loadStyle() {
        val m = map ?: return
        // kanGOnav without a licence: no built-in map, only how to get one or what to do instead.
        licenceHint = !Licentie.allowsMap(activity)
        if (licenceHint) {
            showHint(true, R.string.licentie_kaart_hint)
            return
        }
        val file = chosenMap()
        showHint(file == null)
        loadedFile = fileKey()
        if (file == null) return
        // The theme's map (style-outrun-dark.json and so on), light or dark.
        val name = "maplibre/style-${theme.mapName}${if (dark) "dark" else "light"}.json"
        val json = activity.assets.open(name).bufferedReader().use { it.readText() }.replace("{KAART}", file.absolutePath)
        Log.i(TAG, "Map: ${file.parentFile?.name}/${file.name}")
        style = null
        m.setStyle(Style.Builder().fromJson(json)) { s ->
            style = s
            activateLocation(s)
            drawShown()
            if (mode != Mode.IDLE) drawRoutes()
            resumeTrip()
        }
    }

    /** Takes up the trip the previous screen handed on (see [destroy]), once the map is in. */
    private fun resumeTrip() {
        if (handedOver == null || resumed) return
        resumed = true
        if (mode != Mode.DRIVING || navigator == null) return
        onStops?.invoke(stopsAhead)
        drawRoutes()
        cameraFollow()
        val state = navState
        val at = lastLocation
        if (state != null && at != null) onTripState(state.tripState, at)
        if (Device.isEmulator) routes.firstOrNull()?.line?.let { simulate(it.drop(routeIndex)) }
    }

    private var resumed = false

    /** The picked place as a dot in the accent colour. */
    private fun drawShown() {
        val s = style ?: return
        val p = shown
        val data = if (p == null) FeatureCollection.fromFeatures(emptyList()) else FeatureCollection.fromFeature(Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat)))
        val source = s.getSourceAs<GeoJsonSource>(PLACE)
        if (source != null) {
            source.setGeoJson(data)
            return
        }
        if (p == null) return
        s.addSource(GeoJsonSource(PLACE, data))
        s.addLayer(
            CircleLayer(PLACE, PLACE).withProperties(
                PropertyFactory.circleRadius(9f),
                PropertyFactory.circleColor(accent),
                PropertyFactory.circleStrokeWidth(3f),
                PropertyFactory.circleStrokeColor(Color.WHITE),
            ),
        )
    }

    /** "No map file yet" (or [textRes]): what to do, over the empty map. */
    private fun showHint(show: Boolean, textRes: Int = R.string.map_file_missing) {
        if (!show) {
            hint?.visibility = View.GONE
            return
        }
        // On a card in the screen's colours: the empty map behind it is light or dark.
        val view = hint ?: TextView(activity).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.text))
            setBackgroundResource(R.drawable.bg_card)
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }.also {
            hint = it
            val margin = (48 * activity.resources.displayMetrics.density).toInt()
            host.addView(
                it,
                1,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                    .apply { setMargins(margin, margin, margin, margin) },
            )
        }
        view.setText(textRes)
        view.visibility = View.VISIBLE
    }

    /**
     * With the screen. When it is only rebuilt ([rebuilding]: a colour, light/dark or language
     * change) a trip goes on: the navigator and where it stands pass to the next screen's connector.
     */
    override fun destroy(rebuilding: Boolean) {
        val nav = navigator
        val state = navState
        val plan = routes.getOrNull(selected)
        val to = destination
        if (rebuilding && mode == Mode.DRIVING && nav != null && state != null && plan != null && to != null) {
            handover = Handover(to, stops.toList(), plan, nav, state, lastSpoken, routeIndex, lastLocation)
            navigator = null
            navState = null
            stopSimulation()
        } else {
            stop()
        }
        stopGps()
        if (offRouteHook) runCatching { activity.unregisterReceiver(offRoute) }
        mapView.removeCallbacks(roadGone)
        mapView.removeCallbacks(refollow)
        activity.lifecycle.removeObserver(lifecycle)
        mapView.onDestroy()
    }

    /** A trip passing from a screen being rebuilt to the next one. */
    private class Handover(
        val destination: LatLon,
        val stops: List<SavedPlace>,
        val plan: ValhallaRouter.Planned,
        val navigator: Navigator,
        val state: NavState,
        val lastSpoken: UUID?,
        val routeIndex: Int,
        val lastLocation: Location?,
    )

    companion object {
        private const val TAG = "MapLibreConnector"
        private const val PLACE = "kangoo-place"
        private const val ROUTES = "kangoo-routes"
        private const val LABELS = "kangoo-route-labels"
        private const val CASING_LAYER = "kangoo-route-casing"
        private const val ALT_LAYER = "kangoo-route-alt"
        private const val SEL_LAYER = "kangoo-route-sel"
        private const val LABEL_LAYER = "kangoo-route-label"
        private val START = LatLon(51.0014, 5.8691)

        private var handover: Handover? = null

        // As on the Mapbox side: how close show() brings a place, the driver's view, the frame cap.
        private const val SHOW_ZOOM = 15.5
        private const val FOLLOW_ZOOM = 18.4
        private const val FOLLOW_PITCH = 62.0
        private const val FOLLOW_ANIM_MS = 750L
        private const val DRIVING_FPS = 30
        private const val PLAIN_FPS = 60
        private const val REFOLLOW_MS = 8_000L
        private const val OVERVIEW_MS = 600
        private const val OVERVIEW_MAX_ZOOM = 17.0
        private const val PREVIEW_PANEL_DP = 320 // activity_shell.xml navPreview
        private const val TAP_DP = 18

        private const val FIX_MS = 1000L
        private const val ROAD_STALE_MS = 10_000L
        private const val WAYPOINT_RANGE_M = 100.0
        private const val OFF_ROUTE_M = 50.0
        private const val REROUTE_MIN_MS = 10_000L
        private const val REROUTE_MIN_M = 30.0
        private const val INDEX_WINDOW = 400

        // The emulator's drive: a point every 10 m, 0.6 s apart (60 km/h).
        private const val SIM_STEP_M = 10f
        private const val SIM_TICK_MS = 600L
        private const val SIM_END_TICKS = 10
        private const val OFF_ROUTE = "com.donseba.kangonav.OFF_ROUTE"

        private val ROUNDABOUT_TYPES = setOf(ManeuverType.ROUNDABOUT, ManeuverType.ROTARY, ManeuverType.ROUNDABOUT_TURN)
        private val LOOK_THROUGH_TYPES = setOf(ManeuverType.FORK, ManeuverType.MERGE)
        private const val LOOK_THROUGH_MAX_M = 300.0
        private val LEAN_TYPES = LOOK_THROUGH_TYPES + setOf(ManeuverType.ON_RAMP, ManeuverType.OFF_RAMP)
        private val LEFTS = setOf(ManeuverModifier.LEFT, ManeuverModifier.SHARP_LEFT)
        private val RIGHTS = setOf(ManeuverModifier.RIGHT, ManeuverModifier.SHARP_RIGHT)

        /** MapLibre and Ferrostar need Android 8 (java.time); the unit runs 9. */
        fun supported(): Boolean = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O

        /** A place as a position Ferrostar takes (no course, no speed). */
        private fun LatLon.toUserLocation() = UserLocation(GeographicCoordinate(lat, lon), 10.0, null, Instant.now(), null)

        /**
         * A TextureView-backed MapLibre map in [host] (clipped to the rounded corners like Mapbox's),
         * light or dark per [light], routes and picked places in [accent], routes from [routeSource] (the unit or a server).
         */
        fun create(
            activity: ComponentActivity,
            host: FrameLayout,
            light: String,
            accent: Int,
            routeSource: () -> ValhallaRouter.Source,
        ): MapConnector {
            MapLibre.getInstance(activity)
            val mapView = MapView(activity, MapLibreMapOptions.createFromAttributes(activity).textureMode(true))
            host.addView(
                mapView,
                0,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
            val radius = activity.resources.getDimension(R.dimen.corner)
            mapView.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
            mapView.clipToOutline = true
            mapView.onCreate(null)
            val connector = MapLibreConnector(activity, host, mapView, accent, routeSource)
            connector.dark = light != "day"
            if (Device.isEmulator && (activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                ContextCompat.registerReceiver(
                    activity, connector.offRoute, android.content.IntentFilter(OFF_ROUTE), ContextCompat.RECEIVER_EXPORTED,
                )
                connector.offRouteHook = true
            }
            activity.lifecycle.addObserver(connector.lifecycle)
            mapView.getMapAsync { m ->
                connector.map = m
                connector.baseLogoBottom = m.uiSettings.logoMarginBottom
                connector.baseAttributionBottom = m.uiSettings.attributionMarginBottom
                if (connector.mode == Mode.IDLE) {
                    m.cameraPosition = CameraPosition.Builder().target(LatLng(START.lat, START.lon)).zoom(12.0).build()
                }
                m.addOnMapClickListener { p ->
                    connector.onMapTap?.invoke(LatLon(p.latitude, p.longitude))
                    true
                }
                m.addOnCameraIdleListener { connector.checkArea() }
                connector.loadStyle()
                if (connector.compact) connector.setCompact(true, connector.bottomLift)
            }
            return connector
        }
    }
}
