package com.donseba.kangonav

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Destination search while the driver types: online through the Mapbox Geocoding API, offline (or
 * when that finds nothing) in the launcher's own OpenStreetMap index ([OsmIndex]). It waits for a
 * pause in the typing and ignores answers to older text, so the list under the field always belongs
 * to what is in it now. Also finds kinds of place ([category]) near the car or along the route.
 * [onResults] runs on the main thread; null means "no list" (too little typed, or cleared).
 */
class PlaceSearch(private val context: Context, private val onResults: (List<Geocoder.Place>?) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val offline by lazy { OfflineSearch() }
    // Mapbox's online search: the Savage launcher only (kanGOnav has no token: the own index instead).
    private val token by lazy { Variant.mapboxToken(context) }
    private var latest = 0
    private var pending: Runnable? = null

    /** The field changed: search after a short pause; fewer than [MIN_CHARS] letters clears the list. */
    fun typed(text: String, near: () -> LatLon?) {
        if (text.trim().length < MIN_CHARS) {
            cancel()
            onResults(null)
            return
        }
        pending?.let(handler::removeCallbacks)
        pending = Runnable { now(text, near()) }.also { handler.postDelayed(it, PAUSE_MS) }
    }

    /** Search right away (the keyboard's search key). */
    fun now(text: String, near: LatLon?) {
        val query = text.trim()
        cancel()
        if (query.length < 2) {
            onResults(null)
            return
        }
        val ask = latest
        fun answer(places: List<Geocoder.Place>) {
            handler.post { if (ask == latest) onResults(places) }
        }
        val indexed = OsmIndex.available(context)
        when {
            token.isNotBlank() && context.isOnline() -> Geocoder.search(token, query, near) { online ->
                if (online.isNotEmpty() || !indexed) answer(online) else searchIndex(query, near, ::answer)
            }
            indexed -> searchIndex(query, near, ::answer)
            else -> offline.search(query, near, ::answer)
        }
    }

    private fun searchIndex(query: String, near: LatLon?, answer: (List<Geocoder.Place>) -> Unit) {
        OsmIndex.search(context, query, near, RESULTS) { hits ->
            answer(hits.map { hit -> place(hit, hit.area.orEmpty()) })
        }
    }

    /**
     * Places of [category] along [along] (the route ahead, nearest first) or, without a route, around
     * [near] (closest first). Only from the own index: without one the list says so.
     */
    fun category(category: PoiCategory, near: LatLon?, along: List<LatLon>) {
        cancel()
        val ask = latest
        fun answer(places: List<Geocoder.Place>) {
            if (ask == latest) onResults(places)
        }
        if (!OsmIndex.available(context)) return answer(emptyList())
        if (along.size >= 2) alongRoute(category, along, ::answer) else near?.let { around(category, it, 0, ::answer) }
    }

    private fun alongRoute(category: PoiCategory, line: List<LatLon>, answer: (List<Geocoder.Place>) -> Unit) {
        // Points every SAMPLE_M along the route, with how far along they are.
        val samples = ArrayList<Pair<LatLon, Double>>()
        var along = 0.0
        var last: LatLon? = null
        for (p in line) {
            last?.let { along += distanceM(it, p) }
            if (samples.isEmpty() || along - samples.last().second >= SAMPLE_M) samples += p to along
            last = p
        }
        val cells = HashSet<Long>()
        samples.forEach { (p, _) -> OsmIndex.cellsAround(p, CORRIDOR_M, cells) }
        OsmIndex.inCells(context, category.code, cells) { hits ->
            val placed = hits.distinctSpots().mapNotNull { hit ->
                val at = LatLon(hit.lat, hit.lon)
                val (_, ahead) = samples.minByOrNull { distanceM(it.first, at) } ?: return@mapNotNull null
                if (samples.minOf { distanceM(it.first, at) } > CORRIDOR_M * 1.5) null else hit to ahead
            }.filter { it.second >= PASSED_M } // where the car is now (or just passed) is no stop to plan
            answer(
                placed.sortedBy { it.second }.take(RESULTS_CATEGORY).map { (hit, ahead) ->
                    place(hit, context.getString(R.string.poi_ahead, formatKm(ahead)))
                },
            )
        }
    }

    private fun around(category: PoiCategory, at: LatLon, ring: Int, answer: (List<Geocoder.Place>) -> Unit) {
        val radius = RINGS_M[ring]
        OsmIndex.inCells(context, category.code, OsmIndex.cellsAround(at, radius)) { hits ->
            val near = hits.distinctSpots().map { it to distanceM(at, LatLon(it.lat, it.lon)) }.filter { it.second <= radius }
            if (near.size < ENOUGH && ring + 1 < RINGS_M.size) return@inCells around(category, at, ring + 1, answer)
            answer(near.sortedBy { it.second }.take(RESULTS_CATEGORY).map { (hit, d) -> place(hit, formatKm(d)) })
        }
    }

    // A place near a border is in two countries' files (the extracts overlap a little): once is enough.
    private fun List<OsmIndex.Hit>.distinctSpots() =
        distinctBy { "${it.name}|${(it.lat * 2000).roundToInt()}|${(it.lon * 2000).roundToInt()}" }

    /** An index hit as a result row: a nameless POI is called by its kind; [where] goes under it. */
    private fun place(hit: OsmIndex.Hit, where: String): Geocoder.Place {
        val kind = PoiCategory.of(hit.cat)?.let { context.getString(it.labelRes) }
        val name = hit.name.ifEmpty { kind.orEmpty() }
        val detail = listOfNotNull(kind?.takeIf { hit.name.isNotEmpty() }, where.ifEmpty { null }, hit.area?.takeIf { it != where })
            .joinToString(" · ")
        return Geocoder.Place(name, detail, LatLon(hit.lat, hit.lon))
    }

    private fun formatKm(m: Double): String =
        if (m < 1000) "${(m / 50).roundToInt() * 50} m" else String.format(java.util.Locale.getDefault(), "%.1f km", m / 1000)

    /** Forget searches still on their way (the field was cleared or a place was picked). */
    fun cancel() {
        pending?.let(handler::removeCallbacks)
        pending = null
        latest++
    }

    private companion object {
        const val MIN_CHARS = 3
        const val PAUSE_MS = 400L
        const val RESULTS = 8
        const val RESULTS_CATEGORY = 15

        // Along the route: look this far either side of it, from points this far apart.
        const val CORRIDOR_M = 1500.0
        const val SAMPLE_M = 700.0
        const val PASSED_M = 300.0

        // Around the car: widen until there are enough.
        val RINGS_M = doubleArrayOf(3_000.0, 10_000.0, 25_000.0)
        const val ENOUGH = 5
    }
}

/**
 * A place kept by name: home, work, a starred or recent destination, a stop, or the trip being driven
 * (offered again after a restart).
 */
data class SavedPlace(val name: String, val detail: String, val lat: Double, val lng: Double) {
    val point: LatLon get() = LatLon(lat, lng)

    /** The same spot (within about [SAME_SPOT_DEG], ~50 m), whatever it is called. */
    fun near(other: SavedPlace): Boolean =
        kotlin.math.abs(lat - other.lat) < SAME_SPOT_DEG && kotlin.math.abs(lng - other.lng) < SAME_SPOT_DEG

    fun encode(): String = json().toString()

    private fun json(): JSONObject = JSONObject().put("name", name).put("detail", detail).put("lat", lat).put("lng", lng)

    companion object {
        private const val SAME_SPOT_DEG = 0.0005

        fun of(place: Geocoder.Place) = SavedPlace(place.name, place.detail, place.point.lat, place.point.lon)

        fun decode(text: String?): SavedPlace? = text?.let { runCatching { from(JSONObject(it)) }.getOrNull() }

        private fun from(o: JSONObject) =
            SavedPlace(o.getString("name"), o.optString("detail"), o.getDouble("lat"), o.getDouble("lng"))

        fun encodeList(places: List<SavedPlace>): String =
            org.json.JSONArray().apply { places.forEach { put(it.json()) } }.toString()

        fun decodeList(text: String?): List<SavedPlace> {
            val array = runCatching { org.json.JSONArray(text ?: return emptyList()) }.getOrNull() ?: return emptyList()
            return (0 until array.length()).mapNotNull { i -> runCatching { from(array.getJSONObject(i)) }.getOrNull() }
        }
    }
}

/** The places the driver sets in Settings > Navigatie; each gets a button beside the search bar. */
enum class MyPlace(val labelRes: Int, val iconRes: Int) {
    HOME(R.string.place_home, R.drawable.ic_home),
    WORK(R.string.place_work, R.drawable.ic_work),
}

/** One search result: the name, and the address or region under it. */
fun Context.placeRow(place: Geocoder.Place, onClick: () -> Unit): View {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_plain_ripple)
        setPadding(dp(14), dp(11), dp(14), dp(11))
        isClickable = true
        setOnClickListener { onClick() }
    }
    row.addView(
        TextView(this).apply {
            text = place.name
            setTextColor(getColor(R.color.text))
            textSize = 17f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        },
    )
    if (place.detail.isNotEmpty()) {
        row.addView(
            TextView(this).apply {
                text = place.detail
                setTextColor(getColor(R.color.text_secondary))
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
    }
    return row
}

/** A line in the results list that isn't a result ("Geen resultaten"). */
fun Context.placeHint(text: String): View = TextView(this).apply {
    this.text = text
    setTextColor(getColor(R.color.text_secondary))
    textSize = 15f
    setPadding(dp(14), dp(14), dp(14), dp(14))
}

/** Whether there is a connection to the internet now. */
fun Context.isOnline(): Boolean {
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } else {
        @Suppress("DEPRECATION")
        cm.activeNetworkInfo?.isConnected == true
    }
}

/** Where the unit last knew it was (GPS, else network), or null without a fix or permission. */
@SuppressLint("MissingPermission")
fun Context.lastFix(): LatLon? {
    val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val fix = runCatching {
        lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
    }.getOrNull() ?: return null
    return LatLon(fix.latitude, fix.longitude)
}
