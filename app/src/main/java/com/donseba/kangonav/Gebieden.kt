package com.donseba.kangonav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Areas for the MapLibre side: per area a map (PMTiles), a route package
 * (Valhalla) and the search-index files that go with it, from the server's list
 * (`gebieden/index.json`). Fetched in Settings > Navigatie > Kaart >
 * Gebieden; several can be on the unit. The map draws the area around the camera ([mapAt]); routes
 * come from the area that holds the whole trip ([routesFor]), since a route package is one
 * connected network. Downloads run one at a time in [GebiedDownloadService], carry on where a
 * broken one stopped (when the server allows), and only go in once their SHA-256 matches.
 */
object Gebieden {
    private const val TAG = "Gebieden"
    private const val DIR = "gebieden"
    private const val INFO = "gebied.json"
    const val MAP = "kaart.pmtiles"
    const val ROUTES = "routes.tar"
    private const val MARGIN = 200L * 1024 * 1024

    /** One file of an area in the list. */
    data class Part(val url: String, val bytes: Long, val sha256: String)

    /** One area in the list (or on the unit). */
    class Gebied(
        val id: String,
        val name: String,
        val made: String,
        val west: Double,
        val south: Double,
        val east: Double,
        val north: Double,
        /** The outline: outer rings as (lon, lat) pairs, flattened [lon0, lat0, lon1, lat1, …]. */
        val rings: List<DoubleArray>,
        val kaart: Part?,
        val routes: Part?,
        val zoek: List<String>,
        val json: JSONObject,
    ) {
        val bytes: Long get() = (kaart?.bytes ?: 0) + (routes?.bytes ?: 0)

        fun contains(p: LatLon): Boolean =
            p.lon in west..east && p.lat in south..north && rings.any { inside(it, p.lon, p.lat) }
    }

    /** An area on the unit with its files. */
    class Installed(val gebied: Gebied, val kaart: File?, val routes: File?)

    /** Where the downloads stand. */
    data class Status(
        val running: Boolean = false,
        val current: String? = null,
        val percent: Int = 0,
        val queued: Int = 0,
        val error: String? = null,
    )

    @Volatile
    var status = Status()
        private set

    /** Hears every change of [status] and of what is on the unit, on the main thread. */
    var onUpdate: ((Status) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Pair<String, Gebied>>()

    @Volatile
    private var cache: List<Installed>? = null

    // --- The list -------------------------------------------------------------------------------

    /** Reads the list of areas from [source] (index.json). Blocking: off the UI thread. */
    fun list(source: String): List<Gebied> {
        val root = JSONObject(fetchText(URL(source)))
        val items = root.getJSONArray("gebieden")
        return (0 until items.length()).map { parse(items.getJSONObject(it)) }
    }

    private fun parse(o: JSONObject): Gebied {
        val box = o.getJSONArray("bbox")
        val polygons = o.getJSONArray("omtrek")
        val rings = (0 until polygons.length()).map { i ->
            val ring = polygons.getJSONArray(i).getJSONArray(0) // the outer ring
            DoubleArray(ring.length() * 2) { k -> ring.getJSONArray(k / 2).getDouble(k % 2) }
        }
        fun part(name: String) = o.optJSONObject(name)?.let { Part(it.getString("url"), it.getLong("bytes"), it.getString("sha256").lowercase()) }
        val zoek = o.optJSONArray("zoek") ?: JSONArray()
        return Gebied(
            id = o.getString("id").also { require(ID.matches(it)) { "bad id $it" } },
            name = o.optString("name", o.getString("id")),
            made = o.optString("made"),
            west = box.getDouble(0),
            south = box.getDouble(1),
            east = box.getDouble(2),
            north = box.getDouble(3),
            rings = rings,
            kaart = part("kaart"),
            routes = part("routes"),
            zoek = (0 until zoek.length()).map { zoek.getString(it) },
            json = o,
        )
    }

    // --- On the unit ----------------------------------------------------------------------------

    /** The areas on the unit (read once, then kept until one is added or removed). */
    fun installed(context: Context): List<Installed> = cache ?: dir(context).listFiles { f -> f.isDirectory }.orEmpty()
        .mapNotNull { folder ->
            runCatching {
                val gebied = parse(JSONObject(File(folder, INFO).readText()))
                Installed(gebied, File(folder, MAP).takeIf { it.isFile }, File(folder, ROUTES).takeIf { it.isFile })
            }.getOrNull()
        }
        .sortedBy { it.gebied.name }
        .also { cache = it }

    fun isInstalled(context: Context, gebied: Gebied) = installed(context).any { it.gebied.id == gebied.id }

    /** Whether the list has a newer version than the one on the unit. */
    fun isOutdated(context: Context, gebied: Gebied) = installed(context).firstOrNull { it.gebied.id == gebied.id }?.let { on ->
        on.gebied.kaart?.sha256 != gebied.kaart?.sha256 || on.gebied.routes?.sha256 != gebied.routes?.sha256
    } ?: false

    /** Takes an area off the unit (its map, routes and folder; the search files stay). */
    fun remove(context: Context, id: String) {
        UnitValhalla.close()
        File(dir(context), id).deleteRecursively()
        changed()
    }

    /**
     * The map to draw around [p]: the [current] file if its area still holds [p] (so overlapping
     * areas don't flip back and forth), else the smallest area that does.
     */
    fun mapAt(context: Context, p: LatLon, current: File?): File? {
        val withMap = installed(context).filter { it.kaart != null && it.gebied.contains(p) }
        if (current != null && withMap.any { it.kaart == current }) return current
        return withMap.minByOrNull { it.gebied.kaart!!.bytes }?.kaart
    }

    /** Any map on the unit (the first one), for when the camera is in none of the areas. */
    fun anyMap(context: Context): File? = installed(context).firstNotNullOfOrNull { it.kaart }

    /** The route package of the smallest area that holds all [points] (a trip: start, stops, end). */
    fun routesFor(context: Context, points: List<LatLon>): Installed? =
        installed(context).filter { a -> a.routes != null && points.all { a.gebied.contains(it) } }
            .minByOrNull { it.gebied.routes!!.bytes }

    // --- Downloads ------------------------------------------------------------------------------

    /** Puts [gebied] from [source] in the queue and makes sure [GebiedDownloadService] runs. */
    fun start(context: Context, source: String, gebied: Gebied) {
        synchronized(queue) {
            if (queue.any { it.second.id == gebied.id } || status.current == gebied.name) return
            queue.addLast(source to gebied)
        }
        set(status.copy(running = true, queued = queue.size, error = null))
        GebiedDownloadService.start(context)
    }

    fun hasQueued() = synchronized(queue) { queue.isNotEmpty() }

    fun isQueued(gebied: Gebied) = synchronized(queue) { queue.any { it.second.id == gebied.id } } || status.current == gebied.name

    /** The service's work, on its own thread: every area in the queue in turn. */
    internal fun runPending(context: Context) {
        var error: String? = null
        val zoek = mutableSetOf<String>()
        while (true) {
            val (source, gebied) = synchronized(queue) { queue.removeFirstOrNull() } ?: break
            set(Status(running = true, current = gebied.name, queued = queue.size, error = error))
            runCatching { install(context, source, gebied) { pct -> set(status.copy(percent = pct)) } }
                .onSuccess { zoek += gebied.zoek }
                .onFailure {
                    Log.w(TAG, "Download of ${gebied.id} failed", it)
                    error = "${gebied.name}: ${it.message ?: it.javaClass.simpleName}"
                }
        }
        set(Status(error = error))
        if (zoek.isNotEmpty()) fetchSearch(context, zoek)
    }

    private fun install(context: Context, source: String, gebied: Gebied, onPercent: (Int) -> Unit) {
        val folder = File(dir(context), gebied.id).apply { mkdirs() }
        val parts = listOfNotNull(gebied.kaart?.let { it to MAP }, gebied.routes?.let { it to ROUTES })
            .filter { (part, name) -> !File(folder, name).isFile || installedSha(folder, name) != part.sha256 }
        val needed = parts.sumOf { (part, name) -> part.bytes - File(folder, "$name.part").length().coerceAtMost(part.bytes) }
        if (folder.usableSpace < needed + MARGIN) {
            throw IOException(context.getString(R.string.zoek_no_space, size(context, needed), size(context, folder.usableSpace)))
        }
        val total = parts.sumOf { it.first.bytes }.coerceAtLeast(1)
        var before = 0L
        parts.forEach { (part, name) ->
            download(context, URL(URL(source), part.url), part, File(folder, name)) { have ->
                onPercent(((before + have) * 100 / total).toInt().coerceIn(0, 100))
            }
            before += part.bytes
        }
        // The description goes in last: only then is the area on the unit.
        File(folder, "$INFO.tmp").writeText(gebied.json.toString())
        File(folder, "$INFO.tmp").renameTo(File(folder, INFO))
        changed()
        Log.i(TAG, "Installed ${gebied.id} (${gebied.bytes} bytes)")
    }

    private fun download(context: Context, url: URL, part: Part, target: File, onBytes: (Long) -> Unit) {
        val partial = File(target.path + ".part")
        var have = if (partial.length() <= part.bytes) partial.length() else 0L
        if (have < part.bytes) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
                Licentie.sign(context, this) // maps and route packages need a licence
            }
            try {
                val append = conn.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (conn.responseCode == HttpURLConnection.HTTP_FORBIDDEN) throw IOException(context.getString(R.string.licentie_server_weigert))
                if (!append && conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
                if (!append) have = 0 // the server can't carry on: from the start
                var shown = -1L
                conn.inputStream.use { input ->
                    FileOutputStream(partial, append).use { out ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            have += n
                            if (have - shown > 4L * 1024 * 1024) { shown = have; onBytes(have) }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        if (sha256(partial) != part.sha256) {
            partial.delete()
            throw IOException(context.getString(R.string.zoek_bad_file))
        }
        if (!partial.renameTo(target)) throw IOException("Cannot install ${target.name}")
        File(target.path + ".sha256").writeText(part.sha256)
    }

    private fun installedSha(folder: File, name: String) = runCatching { File(folder, "$name.sha256").readText().trim() }.getOrNull()

    /** The search-index files that go with the new areas, through the search downloads. */
    private fun fetchSearch(context: Context, ids: Set<String>) {
        val source = Apps(context).zoekSource
        runCatching {
            val manifest = ZoekDownloads.manifest(source)
            val missing = ZoekDownloads.missing(context, manifest.files.filter { it.id in ids })
            if (missing.isNotEmpty()) main.post { ZoekDownloads.start(context, source, manifest, missing) }
        }.onFailure { Log.w(TAG, "No search files for $ids", it) }
    }

    private fun changed() {
        cache = null
        main.post { onUpdate?.invoke(status) }
    }

    private fun set(s: Status) {
        status = s
        main.post { onUpdate?.invoke(s) }
        GebiedDownloadService.progress(s)
    }

    private fun dir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, DIR)

    fun size(context: Context, bytes: Long): String = android.text.format.Formatter.formatShortFileSize(context, bytes)

    /** Ray casting on a ring [lon0, lat0, lon1, lat1, …]. */
    private fun inside(ring: DoubleArray, x: Double, y: Double): Boolean {
        var hit = false
        val n = ring.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = ring[2 * i]; val yi = ring[2 * i + 1]
            val xj = ring[2 * j]; val yj = ring[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) hit = !hit
            j = i
        }
        return hit
    }

    private fun fetchText(url: URL): String {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 15_000
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private val ID = Regex("[a-z0-9-]+")
}
