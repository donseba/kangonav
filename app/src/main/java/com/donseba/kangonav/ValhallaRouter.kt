package com.donseba.kangonav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import uniffi.ferrostar.GeographicCoordinate
import uniffi.ferrostar.Route
import uniffi.ferrostar.RouteAdapter
import uniffi.ferrostar.RouteRequest
import uniffi.ferrostar.UserLocation
import uniffi.ferrostar.Waypoint
import uniffi.ferrostar.WaypointKind
import uniffi.ferrostar.createOsrmResponseParser
import uniffi.ferrostar.createValhallaRequestGenerator
import java.net.HttpURLConnection
import java.net.URL

/**
 * Routes for the MapLibre side from Valhalla: on the unit itself
 * ([UnitValhalla], from the route package, no connection needed) or from the server, per
 * [RouteMode]. Both get the
 * same request and answer the same way: the OSRM format, with banner and voice instructions in the
 * app's language and the speed limits along the way; Ferrostar turns that into routes its navigator
 * follows ([MapLibreConnector]). Free: Valhalla is MIT, Ferrostar BSD-3, the map data OpenStreetMap.
 */
object ValhallaRouter {

    /** One route on offer: Ferrostar's, how it compares (the preview cards), and its line. */
    class Planned(val route: Route, val choice: RouteChoice, val line: List<LatLon>)

    /** Where routes are worked out (Settings > Navigatie > Kaart > Routes berekenen). */
    enum class RouteMode(val key: String) {
        /** On the unit when there is a route package, else (or when it can't) the server. */
        AUTO("auto"),
        /** Only on the unit: never needs a connection. */
        UNIT("unit"),
        /** Only the server. */
        SERVER("server");

        companion object {
            fun of(key: String?) = entries.firstOrNull { it.key == key } ?: AUTO
        }
    }

    /** Where to ask: [mode], and the [server] for when that is the server. */
    data class Source(val mode: RouteMode, val server: String)

    private val main = Handler(Looper.getMainLooper())

    /**
     * Asks Valhalla ([source]) for routes from [from] via [via] to [to], avoiding what [prefs] says,
     * with alternatives where Valhalla gives them (only without stops). [done] runs on the main thread.
     */
    fun request(
        context: Context,
        source: Source,
        from: UserLocation,
        via: List<LatLon>,
        to: LatLon,
        prefs: RoutePrefs,
        language: String,
        done: (Result<List<Planned>>) -> Unit,
    ) {
        val app = context.applicationContext
        Thread({
            val result = runCatching { fetch(app, source, from, via, to, prefs, language) }
            result.onFailure { Log.w(TAG, "No route (${source.mode.key})", it) }
            main.post { done(result) }
        }, "route-vragen").start()
    }

    private fun fetch(
        context: Context,
        source: Source,
        from: UserLocation,
        via: List<LatLon>,
        to: LatLon,
        prefs: RoutePrefs,
        language: String,
    ): List<Planned> {
        val options = JSONObject()
            .put("units", "kilometers")
            .put("language", language)
            // Valhalla only gives alternatives between two points.
            .put("alternates", if (via.isEmpty()) ALTERNATIVES else 0)
            .put(
                "costing_options",
                JSONObject().put(
                    "auto",
                    JSONObject()
                        // 0 = avoid as far as possible; Valhalla's defaults otherwise.
                        .put("use_tolls", if (prefs.avoidTolls) 0.0 else 0.5)
                        .put("use_highways", if (prefs.avoidMotorways) 0.0 else 1.0)
                        .put("use_ferry", if (prefs.avoidFerries) 0.0 else 0.5),
                ),
            )
            // The speed limit along the route, for the speed card.
            .put("filters", JSONObject().put("attributes", org.json.JSONArray().put("shape_attributes.speed_limit")).put("action", "include"))
        // The same request for the unit and the server: the server address only matters for the latter.
        val server = source.server.ifBlank { "http://localhost" }
        val generator = createValhallaRequestGenerator(server.trimEnd('/') + "/route", "auto", options.toString())
        val adapter = RouteAdapter(generator, createOsrmResponseParser(6u))
        try {
            val waypoints = (via + to).map { Waypoint(GeographicCoordinate(it.lat, it.lon), WaypointKind.BREAK, null) }
            val points = listOf(LatLon(from.coordinates.lat, from.coordinates.lng)) + via + to
            val body = answer(context, source.mode, points, adapter.generateRequest(from, waypoints))
            val routes = adapter.parseResponse(body)
            val details = runCatching { JSONObject(String(body)).optJSONArray("routes") }.getOrNull()
            return routes.mapIndexed { i, route ->
                Planned(
                    route = route,
                    choice = choiceOf(route, details?.optJSONObject(i)),
                    line = route.geometry.map { LatLon(it.lat, it.lng) },
                )
            }
        } finally {
            adapter.destroy()
        }
    }

    /**
     * Valhalla's answer to [request] from the unit or the server, per [mode]. Automatic tries the
     * unit first (no connection, no waiting) and the server when the unit has no package for the
     * trip ([points]: start, stops, end) or can't route there; when both fail, the unit's reason is
     * shown. On the unit the package comes from the area that holds the whole trip ([Gebieden]), else
     * the single route package ([RouteFile]).
     */
    private fun answer(context: Context, mode: RouteMode, points: List<LatLon>, request: RouteRequest): ByteArray {
        if (mode == RouteMode.SERVER) return send(context, request)
        val started = SystemClock.elapsedRealtime()
        val area = Gebieden.routesFor(context, points)
        if (area == null) {
            Log.i(TAG, "No area holds ${points.joinToString { "%.4f,%.4f".format(java.util.Locale.US, it.lat, it.lon) }}")
            Gebieden.installed(context).forEach { a ->
                val g = a.gebied
                Log.i(TAG, "  ${g.id}: routes=${a.routes != null} box=${g.west},${g.south},${g.east},${g.north} rings=${g.rings.size}/${g.rings.firstOrNull()?.size} in=${points.map { g.contains(it) }}")
            }
        }
        val onUnit = runCatching {
            // The single route package only without areas: with areas, a trip outside them goes to
            // the server (Automatic) rather than being snapped to the nearest road in that package.
            val tar = area?.routes ?: RouteFile.current(context)?.takeIf { Gebieden.installed(context).isEmpty() }
                ?: throw UnitValhalla.Refused(
                    UnitValhalla.NO_PACKAGE,
                    context.getString(if (Gebieden.installed(context).isEmpty()) R.string.route_no_package else R.string.route_no_area),
                )
            try {
                UnitValhalla.route(context, tar, bodyOf(request))
            } catch (no: UnitValhalla.Refused) {
                // With areas on the unit, "outside the single package" means: no area covers it.
                if (area == null && no.code == UnitValhalla.NO_ROAD_NEAR && Gebieden.installed(context).isNotEmpty()) {
                    throw UnitValhalla.Refused(no.code, context.getString(R.string.route_no_area))
                }
                throw no
            }
        }
        onUnit.onSuccess {
            Log.i(TAG, "Route on the unit (${area?.gebied?.id ?: "single package"}) in ${SystemClock.elapsedRealtime() - started} ms")
            return it
        }
        val why = onUnit.exceptionOrNull()!!
        if (mode == RouteMode.UNIT) throw why
        Log.i(TAG, "Not on the unit (${why.message}), asking the server")
        return runCatching { send(context, request) }.getOrElse { serverWhy ->
            if (why is UnitValhalla.Refused && why.code == UnitValhalla.NO_PACKAGE) throw serverWhy
            throw why
        }
    }

    private fun bodyOf(request: RouteRequest): String = when (request) {
        is RouteRequest.HttpPost -> String(request.body)
        // Valhalla's GET carries the request as ?json=… (Ferrostar sends a POST).
        is RouteRequest.HttpGet -> android.net.Uri.parse(request.url).getQueryParameter("json") ?: error("geen routeverzoek")
    }

    private fun send(context: Context, request: RouteRequest): ByteArray {
        val (url, headers, body) = when (request) {
            is RouteRequest.HttpPost -> Triple(request.url, request.headers, request.body)
            is RouteRequest.HttpGet -> Triple(request.url, request.headers, null)
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECT_MS
            connection.readTimeout = READ_MS
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            Licentie.sign(context, connection) // the route server needs a licence
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                if (headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                    connection.setRequestProperty("Content-Type", "application/json")
                }
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val answer = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code == HttpURLConnection.HTTP_FORBIDDEN) error(context.getString(R.string.licentie_server_weigert))
            if (code !in 200..299) {
                // Valhalla says why: {"error_code":442,"error":"No path could be found for input"}
                val why = runCatching { JSONObject(String(answer)).optString("error") }.getOrNull()
                error(why?.takeIf { it.isNotEmpty() } ?: "HTTP $code")
            }
            return answer
        } finally {
            connection.disconnect()
        }
    }

    /** Time, length, and whether the route uses tolls, ferries or vignette motorways (OSRM details). */
    private fun choiceOf(route: Route, raw: JSONObject?): RouteChoice {
        var toll = false
        var ferry = false
        val vignettes = sortedSetOf<String>()
        val legs = raw?.optJSONArray("legs")
        for (l in 0 until (legs?.length() ?: 0)) {
            val leg = legs!!.optJSONObject(l) ?: continue
            val admins = leg.optJSONArray("admins")
            val steps = leg.optJSONArray("steps") ?: continue
            for (s in 0 until steps.length()) {
                val step = steps.optJSONObject(s) ?: continue
                if (step.optString("mode") == "ferry") ferry = true
                val crossings = step.optJSONArray("intersections") ?: continue
                for (x in 0 until crossings.length()) {
                    val crossing = crossings.optJSONObject(x) ?: continue
                    val classes = crossing.optJSONArray("classes") ?: continue
                    val names = (0 until classes.length()).map { classes.optString(it) }
                    if ("toll" in names) toll = true
                    if ("ferry" in names) ferry = true
                    if ("motorway" in names) {
                        val admin = admins?.optJSONObject(crossing.optInt("admin_index", -1))
                        val country = admin?.optString("iso_3166_1")?.uppercase()
                        if (country in VIGNETTE_COUNTRIES) vignettes += country!!
                    }
                }
            }
        }
        val duration = raw?.optDouble("duration")?.takeIf { !it.isNaN() } ?: route.steps.sumOf { it.duration }
        return RouteChoice(duration, route.distance, toll, ferry, vignettes.toList())
    }

    private const val TAG = "ValhallaRouter"
    private const val ALTERNATIVES = 2
    private const val CONNECT_MS = 8_000
    private const val READ_MS = 20_000
}
