package com.donseba.kangonav

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The own search index downloaded in the app. A source folder holds index.json
 * and one file per region; the launcher takes the files for the countries and regions whose map is on
 * the unit. Downloads run one at a time in [ZoekDownloadService] (a foreground service, so leaving
 * Settings doesn't stop them), carry on where a broken one stopped, and only replace a file once its
 * SHA-256 matches. Nothing here is tied to a map provider: kanGOnav uses it with another source.
 */
object ZoekDownloads {
    private const val TAG = "ZoekDownloads"
    private const val DIR = "zoek"
    private const val INSTALLED = "installed.json"
    private const val MARGIN = 100L * 1024 * 1024

    /** One region file in index.json. */
    data class Entry(
        val id: String,
        val country: String,
        val name: String,
        val west: Double,
        val south: Double,
        val east: Double,
        val north: Double,
        val bytes: Long,
        val sha256: String,
        val url: String,
    ) {
        fun overlaps(a: OfflineArea) = west <= a.east && east >= a.west && south <= a.north && north >= a.south
    }

    data class Manifest(val osm: String, val files: List<Entry>)

    /** Where the downloads stand. */
    data class Status(
        val running: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val current: String? = null,
        val percent: Int = 0,
        val error: String? = null,
    )

    @Volatile
    var status = Status()
        private set

    /** Hears every change of [status], on the main thread (set by the screen that shows it). */
    var onUpdate: ((Status) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    // What the service is to download next (handed over within this process).
    private var pendingSource: String? = null
    private var pending: List<Entry> = emptyList()
    private var pendingManifest: Manifest? = null

    /** Reads index.json from [source]. Blocking: off the UI thread. */
    fun manifest(source: String): Manifest {
        val root = JSONObject(fetchText(URL(source)))
        val files = root.getJSONArray("files")
        return Manifest(
            osm = root.optString("osm"),
            files = (0 until files.length()).map { i ->
                val f = files.getJSONObject(i)
                val box = f.getJSONArray("bbox")
                Entry(
                    id = f.getString("id").also { require(ID.matches(it)) { "bad id $it" } },
                    country = f.getString("country"),
                    name = f.optString("name", f.getString("id")),
                    west = box.getDouble(0),
                    south = box.getDouble(1),
                    east = box.getDouble(2),
                    north = box.getDouble(3),
                    bytes = f.getLong("bytes"),
                    sha256 = f.getString("sha256").lowercase(),
                    url = f.getString("url"),
                )
            },
        )
    }

    /** The files that cover [areas] (the map areas on the unit: country code + box), installed or not. */
    fun wanted(manifest: Manifest, areas: List<Pair<String, OfflineArea>>): List<Entry> =
        manifest.files.filter { e -> areas.any { (country, area) -> country == e.country && e.overlaps(area) } }

    /** Of [entries], those not on the unit yet or with a newer version in the source. */
    fun missing(context: Context, entries: List<Entry>): List<Entry> {
        val installed = installed(context)
        return entries.filter { installed[it.id] != it.sha256 || !file(context, it.id).isFile }
    }

    /** The index files on the unit and their total size. */
    fun onUnit(context: Context): Pair<Int, Long> {
        val files = dir(context).listFiles { f -> f.isFile && f.name.endsWith(".db") }.orEmpty()
        return files.size to files.sumOf { it.length() }
    }

    /** Downloads [entries] of [manifest] from [source] in [ZoekDownloadService]; false when one is already running. */
    fun start(context: Context, source: String, manifest: Manifest, entries: List<Entry>): Boolean {
        if (status.running || entries.isEmpty()) return false
        pendingSource = source
        pendingManifest = manifest
        pending = entries
        set(Status(running = true, total = entries.size))
        ZoekDownloadService.start(context)
        return true
    }

    /** The service's work, on its own thread: every pending file in turn. */
    internal fun runPending(context: Context) {
        val source = pendingSource ?: return
        val entries = pending
        val dir = dir(context).apply { mkdirs() }
        val needed = entries.sumOf { it.bytes - partFile(context, it.id).length().coerceAtMost(it.bytes) }
        if (dir.usableSpace < needed + MARGIN) {
            return set(Status(error = context.getString(R.string.zoek_no_space, size(context, needed), size(context, dir.usableSpace))))
        }
        var error: String? = null
        entries.forEachIndexed { i, entry ->
            set(Status(running = true, done = i, total = entries.size, current = entry.name))
            runCatching { download(context, source, entry) { pct -> set(status.copy(percent = pct)) } }
                .onFailure {
                    Log.w(TAG, "Download of ${entry.id} failed", it)
                    error = "${entry.name}: ${it.message ?: it.javaClass.simpleName}"
                }
        }
        pendingManifest?.let { dropSupersededCountryFiles(context, it) }
        OsmIndex.refresh()
        set(Status(done = entries.size, total = entries.size, error = error))
    }

    private fun download(context: Context, source: String, entry: Entry, onPercent: (Int) -> Unit) {
        val part = partFile(context, entry.id)
        var have = if (part.length() <= entry.bytes) part.length() else 0L
        if (have < entry.bytes) {
            val conn = (URL(URL(source), entry.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            try {
                val append = conn.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (!append && conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
                if (!append) have = 0
                var shown = -1
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            have += n
                            val pct = (have * 100 / entry.bytes.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                            if (pct != shown) { shown = pct; onPercent(pct) }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        // Only a whole, unchanged file goes in; a wrong one is thrown away and fetched anew next time.
        if (sha256(part) != entry.sha256) {
            part.delete()
            throw IOException(context.getString(R.string.zoek_bad_file))
        }
        if (!part.renameTo(file(context, entry.id))) throw IOException("Cannot install ${entry.id}")
        saveInstalled(context, installed(context) + (entry.id to entry.sha256))
        Log.i(TAG, "Installed ${entry.id} (${entry.bytes} bytes)")
    }

    /**
     * A whole-country file from the USB stick (de.db) holds what the region files (de-bayern.db…)
     * bring: once all of a country's region files are in, the stick file goes. Until then both stay
     * (the search drops the doubles).
     */
    private fun dropSupersededCountryFiles(context: Context, manifest: Manifest) {
        manifest.files.filter { it.id != it.country }.groupBy { it.country }.forEach { (country, regions) ->
            if (regions.all { file(context, it.id).isFile } && file(context, country).delete()) {
                Log.i(TAG, "Replaced $country.db by its ${regions.size} regions")
            }
        }
    }

    private fun set(s: Status) {
        status = s
        main.post { onUpdate?.invoke(s) }
        ZoekDownloadService.progress(s)
    }

    private fun dir(context: Context) = File(context.filesDir, DIR)
    private fun file(context: Context, id: String) = File(dir(context), "$id.db")
    private fun partFile(context: Context, id: String) = File(dir(context), "$id.db.part")

    private fun installed(context: Context): Map<String, String> = runCatching {
        val o = JSONObject(File(dir(context), INSTALLED).readText())
        o.keys().asSequence().associateWith { o.getString(it) }
    }.getOrDefault(emptyMap())

    private fun saveInstalled(context: Context, map: Map<String, String>) {
        val tmp = File(dir(context), "$INSTALLED.tmp")
        tmp.writeText(JSONObject(map).toString())
        tmp.renameTo(File(dir(context), INSTALLED))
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
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun size(context: Context, bytes: Long): String = android.text.format.Formatter.formatShortFileSize(context, bytes)

    private val ID = Regex("[a-z0-9-]+")
}
