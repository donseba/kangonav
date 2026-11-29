package com.donseba.kangonav

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.Normalizer
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10

/**
 * The launcher's own offline search index: one SQLite file per country in
 * files/zoek, made from OpenStreetMap and downloaded with an area or brought in
 * with the maps from the USB stick. It needs no connection and no map provider, so the Mapbox launcher and kanGOnav can
 * both use it, and it reads from disk: the databases stay closed until a search and close again
 * after [IDLE_CLOSE_MS], so it costs next to no memory.
 *
 * Everything runs on one background thread; results come back on the main thread.
 */
object OsmIndex {
    private const val TAG = "OsmIndex"
    private const val DIR = "zoek"
    private const val IDLE_CLOSE_MS = 120_000L
    private const val CANDIDATES = 30
    private const val CHUNK = 400

    /** A row from the index; [cat] is a [PoiCategory] code (0 = none). */
    data class Hit(
        val name: String,
        val area: String?,
        val lat: Double,
        val lon: Double,
        val kind: Int,
        val cat: Int,
        val rank: Int,
    )

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var dbs: List<SQLiteDatabase> = emptyList() // only touched on io
    private val closeIdle = Runnable { io.execute(::closeAll) }

    /** Whether an index is installed (cheap: lists one folder). */
    fun available(context: Context): Boolean = files(context).isNotEmpty()

    private fun files(context: Context): List<File> =
        File(context.filesDir, DIR).listFiles { f -> f.isFile && f.name.endsWith(".db") }.orEmpty().sortedBy { it.name }

    /** Places, streets (with house number) and POIs matching [query], best first; [onResult] on the main thread. */
    fun search(context: Context, query: String, near: LatLon?, limit: Int, onResult: (List<Hit>) -> Unit) =
        run(context, onResult) { searchNow(query, near, limit) }

    /** The POIs of category [cat] in the raster cells [cells] (see [cellOf]); [onResult] on the main thread. */
    fun inCells(context: Context, cat: Int, cells: Collection<Long>, onResult: (List<Hit>) -> Unit) =
        run(context, onResult) { inCellsNow(cat, cells) }

    private fun <T> run(context: Context, onResult: (List<T>) -> Unit, work: () -> List<T>) {
        val app = context.applicationContext
        main.removeCallbacks(closeIdle)
        io.execute {
            val started = android.os.SystemClock.elapsedRealtime()
            val result = runCatching {
                if (dbs.isEmpty()) openAll(app)
                work()
            }.getOrElse {
                Log.w(TAG, "Search failed", it)
                emptyList()
            }
            Log.i(TAG, "${result.size} found in ${android.os.SystemClock.elapsedRealtime() - started} ms")
            main.post { onResult(result) }
            main.postDelayed(closeIdle, IDLE_CLOSE_MS)
        }
    }

    /** New files arrived (a download): close what is open, so the next search sees them. */
    fun refresh() {
        io.execute(::closeAll)
    }

    private fun openAll(context: Context) {
        dbs = files(context).mapNotNull { f ->
            runCatching {
                SQLiteDatabase.openDatabase(
                    f.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                ).also { db ->
                    // A small page cache per country: a search touches few pages.
                    db.rawQuery("PRAGMA cache_size = -256", null).use { it.moveToFirst() }
                }
            }.onFailure { Log.w(TAG, "Cannot open ${f.name}", it) }.getOrNull()
        }
    }

    private fun closeAll() {
        dbs.forEach { runCatching { it.close() } }
        dbs = emptyList()
    }

    // --- Text search ---------------------------------------------------------------------------

    private fun searchNow(query: String, near: LatLon?, limit: Int): List<Hit> {
        val words = searchKey(query).split(' ').filter(String::isNotEmpty)
        for (variant in variants(words)) {
            val found = searchWords(variant, near, limit)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /**
     * The words as typed; then with umlauts spelled the German way read back ("koeln" for Köln,
     * which the index stores as "koln"); then without the last word, for a street filed under
     * another town than the one typed (Brussels' streets sit under Etterbeek, Saint-Josse…).
     */
    private fun variants(words: List<String>): List<List<String>> = buildList {
        add(words)
        add(words.map { it.replace("ae", "a").replace("oe", "o").replace("ue", "u") })
        if (words.size > 1) add(words.dropLast(1))
    }.distinct().filter { it.isNotEmpty() }

    private fun searchWords(words: List<String>, near: LatLon?, limit: Int): List<Hit> {
        if (words.isEmpty()) return emptyList()
        // "mergelweg 12 maastricht": a number among other words is a house number.
        val number = words.takeIf { it.size > 1 }?.firstOrNull { HOUSE_NUMBER.matches(it) }
        val terms = if (number != null) words - number else words
        if (terms.isEmpty()) return emptyList()
        val hits = candidates(terms, near, streetsOnly = number != null)
        if (number != null) {
            val withNumber = hits.mapNotNull { (db, id, hit) -> houseNumber(db, id, number)?.let { (lat, lon) ->
                hit.copy(name = "${hit.name} $number", lat = lat, lon = lon)
            } }
            if (withNumber.isNotEmpty()) return rank(withNumber, terms, near).take(limit)
            // No such number: the street itself, or the number was part of the name after all.
            if (hits.isEmpty()) return rank(candidates(words, near, false).map { it.third }, words, near).take(limit)
        }
        return rank(hits.map { it.third }, terms, near).take(limit)
    }

    /** Matching rows from every country: the nearest few and the most important places. */
    private fun candidates(terms: List<String>, near: LatLon?, streetsOnly: Boolean): List<Triple<SQLiteDatabase, Long, Hit>> {
        val match = terms.joinToString(" ") { "$it*" }
        val kindFilter = if (streetsOnly) "AND p.kind = 3" else ""
        val base = "SELECT p.id, p.kind, p.cat, p.name, p.area, p.lat, p.lon, p.rank " +
            "FROM place_fts f JOIN place p ON p.id = f.docid WHERE f.words MATCH ? $kindFilter"
        val out = LinkedHashMap<String, Triple<SQLiteDatabase, Long, Hit>>()
        for (db in dbs) {
            val queries = ArrayList<Pair<String, Array<String>>>()
            if (near != null) {
                val lat = (near.lat * 1e6).toLong()
                val lon = (near.lon * 1e6).toLong()
                val k = cos(near.lat * PI / 180).let { it * it }
                queries += "$base ORDER BY ((p.lat - $lat) * (p.lat - $lat) + (p.lon - $lon) * (p.lon - $lon) * $k) LIMIT $CANDIDATES" to arrayOf(match)
            }
            queries += "$base ORDER BY p.rank DESC LIMIT ${CANDIDATES / 3}" to arrayOf(match)
            for ((sql, args) in queries) {
                db.rawQuery(sql, args).use { c ->
                    while (c.moveToNext()) {
                        val hit = Hit(
                            name = c.getString(3),
                            area = c.getString(4),
                            lat = c.getLong(5) / 1e6,
                            lon = c.getLong(6) / 1e6,
                            kind = c.getInt(1),
                            cat = c.getInt(2),
                            rank = c.getInt(7),
                        )
                        out.getOrPut("${db.path}:${c.getLong(0)}") { Triple(db, c.getLong(0), hit) }
                    }
                }
            }
        }
        return out.values.toList()
    }

    private fun houseNumber(db: SQLiteDatabase, street: Long, number: String): Pair<Double, Double>? {
        val sql = "SELECT lat, lon FROM housenumber WHERE street = ? AND number "
        for ((op, arg) in listOf("= ?" to number, "LIKE ?" to "$number%")) {
            db.rawQuery("$sql$op ORDER BY number LIMIT 1", arrayOf(street.toString(), arg)).use { c ->
                if (c.moveToFirst()) return c.getLong(0) / 1e6 to c.getLong(1) / 1e6
            }
        }
        return null
    }

    /** Best first: the name as typed, a big place, close by. */
    private fun rank(hits: List<Hit>, terms: List<String>, near: LatLon?): List<Hit> {
        val typed = terms.joinToString(" ")
        return hits.distinctBy { "${it.name}|${it.area}|${it.kind}" }.sortedBy { h ->
            val key = searchKey(h.name)
            val nameBonus = when {
                key == typed -> 3.0
                key.startsWith(terms.first()) -> 1.0
                else -> 0.0
            }
            val placeBonus = (if (h.rank > 0) log10(h.rank.toDouble()) / 2 else 0.0) + (if (h.kind == 1) 0.5 else 0.0)
            val distance = near?.let { ln(1 + distanceM(it, LatLon(h.lat, h.lon)) / 1000) } ?: 0.0
            distance - nameBonus - placeBonus
        }
    }

    // --- Category search -----------------------------------------------------------------------

    private fun inCellsNow(cat: Int, cells: Collection<Long>): List<Hit> {
        if (cells.isEmpty()) return emptyList()
        val out = ArrayList<Hit>()
        for (db in dbs) {
            for (chunk in cells.chunked(CHUNK)) {
                val marks = chunk.joinToString(",") { "?" }
                val args = arrayOf(cat.toString()) + chunk.map(Long::toString)
                db.rawQuery(
                    "SELECT kind, cat, name, area, lat, lon, rank FROM place WHERE cat = ? AND cell IN ($marks)", args,
                ).use { c ->
                    while (c.moveToNext()) {
                        out += Hit(c.getString(2), c.getString(3), c.getLong(4) / 1e6, c.getLong(5) / 1e6, c.getInt(0), c.getInt(1), c.getInt(6))
                    }
                }
            }
        }
        return out
    }

    // --- Shared with the index builder --------------------------------------

    private val HOUSE_NUMBER = Regex("\\d{1,5}[a-z]?")
    private val NOT_WORD = Regex("[^a-z0-9]+")
    private val MARKS = Regex("\\p{Mn}+")
    private val FOLD = mapOf('ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'ł' to "l", 'đ' to "d", 'ı' to "i")

    /** The words as the index stores them: no accents, lower case, only a-z and 0-9. */
    fun searchKey(text: String): String {
        val plain = MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "").lowercase()
        val folded = buildString(plain.length) { plain.forEach { ch -> append(FOLD[ch] ?: ch) } }
        return NOT_WORD.replace(folded, " ").trim()
    }

    /** The raster cell (0.01°) a point lies in. */
    fun cellOf(lat: Double, lon: Double): Long =
        (floor(lat * 100).toLong() + 9000) * 36000 + (floor(lon * 100).toLong() + 18000)

    /** The cells within about [radiusM] of a point. */
    fun cellsAround(p: LatLon, radiusM: Double, into: MutableSet<Long> = HashSet()): MutableSet<Long> {
        val dLat = radiusM / 111_320.0
        val dLon = radiusM / (111_320.0 * cos(p.lat * PI / 180).coerceAtLeast(0.2))
        val latA = floor((p.lat - dLat) * 100).toLong()
        val latB = floor((p.lat + dLat) * 100).toLong()
        val lonA = floor((p.lon - dLon) * 100).toLong()
        val lonB = floor((p.lon + dLon) * 100).toLong()
        for (la in latA..latB) for (lo in lonA..lonB) into += (la + 9000) * 36000 + (lo + 18000)
        return into
    }
}

/** The kinds of place to look for nearby or along the route. */
enum class PoiCategory(val code: Int, val labelRes: Int) {
    FUEL(1, R.string.cat_fuel),
    CHARGING(2, R.string.cat_charging),
    PARKING(3, R.string.cat_parking),
    FOOD(4, R.string.cat_food),
    HOTEL(5, R.string.cat_hotel),
    CAMPING(6, R.string.cat_camping),
    SUPERMARKET(7, R.string.cat_supermarket),
    TOILETS(8, R.string.cat_toilets),
    REST_AREA(9, R.string.cat_rest_area),
    PHARMACY(10, R.string.cat_pharmacy),
    HOSPITAL(11, R.string.cat_hospital),
    FERRY(12, R.string.cat_ferry);

    companion object {
        fun of(code: Int): PoiCategory? = entries.firstOrNull { it.code == code }
    }
}
