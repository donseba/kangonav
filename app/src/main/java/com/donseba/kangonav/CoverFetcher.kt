package com.donseba.kangonav

import android.content.Context
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fills in missing cover art (and a missing album name) from MusicBrainz + the Cover Art Archive,
 * only while the unit is on unmetered Wi-Fi; offline or on a metered hotspot it does nothing and
 * says nothing. Covers are small (250 px) JPEGs kept in the app's own `covers` folder, never
 * written into the music files: writing tags into files on a stick that can be pulled any moment
 * risks breaking them, and Android does not let apps write to a USB stick directly anyway.
 *
 * What it sends out: an album or song title and its artist name — nothing about the unit or user.
 * MusicBrainz asks for at most one request a second; this keeps to that.
 */
object CoverFetcher {
    private const val TAG = "CoverFetcher"
    private const val UA = "KangooLauncher/1.0 (in-car music player)"
    private const val MB = "https://musicbrainz.org/ws/2"
    private const val CAA = "https://coverartarchive.org"
    private const val RETRY_AFTER_MS = 30L * 24 * 3600 * 1000
    private const val MAX_BYTES = 1_000_000

    private lateinit var app: Context
    private val settings by lazy { Apps(app) }

    /** Settings > Weergave > Muziek: "Hoezen opzoeken op internet". */
    private fun enabled() = settings.musicOnlineCovers
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "covers")
    }
    private val running = AtomicBoolean(false)
    private var lastRequest = 0L

    /** A request failed for a network reason (not "nothing found"): stop and try again next time. */
    private var failed = false
    private var retries = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        // Coming onto Wi-Fi later (home, a campsite) picks up what was skipped.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                            if (freeWifi(caps)) kick()
                        }
                    },
                )
            }
        }
    }

    /** Starts a pass if none is running and the unit is on free Wi-Fi. */
    fun kick() {
        if (!::app.isInitialized || !MusicLibrary.ready) return
        if (!enabled() || !onFreeWifi()) return
        if (!running.compareAndSet(false, true)) return
        worker.execute {
            failed = false
            try {
                pass()
            } catch (t: Throwable) {
                Log.w(TAG, "Cover pass stopped: $t")
            } finally {
                running.set(false)
            }
            // Busy server or a weak connection: try again in a while (a few times per launcher run).
            if (failed && retries < 5) {
                retries++
                main.postDelayed({ kick() }, 2 * 60_000L)
            }
        }
    }

    private fun onFreeWifi(): Boolean = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork ?: return false
        freeWifi(cm.getNetworkCapabilities(n) ?: return false)
    }.getOrDefault(false)

    private fun freeWifi(caps: NetworkCapabilities) =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    private fun pass() {
        val db = MusicLibrary.db
        var changed = 0
        // Albums first: one lookup covers all their tracks.
        while (true) {
            val albums = db.albumsWithoutCoverCheck(10)
            if (albums.isEmpty()) break
            for (a in albums) {
                val album = a.album ?: continue
                if (MusicLibrary.hasOwnArt(a.samplePath)) {
                    MusicLibrary.onLibraryThread { db.setAlbumCover(a.artist, album, 1, null) }
                    continue
                }
                val key = "album:${norm(a.artist)}|${norm(album)}"
                val known = db.lookup(key)?.takeIf { it.cover != null || age(it.time) < RETRY_AFTER_MS }
                val cover = if (known != null) {
                    known.cover
                } else {
                    if (!enabled() || !onFreeWifi()) return
                    failed = false
                    val file = findAlbumCover(a.artist, album, key)
                    if (failed) return
                    db.saveLookup(key, file, null)
                    file
                }
                MusicLibrary.onLibraryThread { db.setAlbumCover(a.artist, album, if (cover != null) 2 else 3, cover) }
                if (cover != null) changed++
            }
            waitForLibrary()
        }
        // Then single tracks with no album at all (often only "Artist - Title" in the file name).
        while (true) {
            val tracks = db.tracksWithoutAlbum(10)
            if (tracks.isEmpty()) break
            for (t in tracks) {
                val title = t.title ?: continue
                if (MusicLibrary.hasOwnArt(t.samplePath)) {
                    MusicLibrary.onLibraryThread { db.setTrackCover(t.samplePath, 1, null, null) }
                    continue
                }
                val key = "track:${norm(t.artist)}|${norm(title)}"
                val known = db.lookup(key)?.takeIf { it.cover != null || age(it.time) < RETRY_AFTER_MS }
                val found = if (known != null) {
                    known.cover to known.album
                } else {
                    if (!enabled() || !onFreeWifi()) return
                    failed = false
                    val found = findTrackCover(t.artist, title, key)
                    if (failed) return
                    found.also { (file, album) -> db.saveLookup(key, file, album) }
                }
                MusicLibrary.onLibraryThread {
                    db.setTrackCover(t.samplePath, if (found.first != null) 2 else 3, found.first, found.second)
                }
                if (found.first != null || found.second != null) changed++
            }
            waitForLibrary()
        }
        if (changed > 0) Log.i(TAG, "Fetched $changed covers / albums")
    }

    /** Lets the queued writes land before the next query (so the same rows are not picked again). */
    private fun waitForLibrary() {
        val done = java.util.concurrent.CountDownLatch(1)
        MusicLibrary.onLibraryThread { done.countDown() }
        done.await(30, java.util.concurrent.TimeUnit.SECONDS)
        MusicLibrary.notifyChanged()
    }

    private fun findAlbumCover(artist: String, album: String, key: String): String? {
        val q = "releasegroup:\"${lucene(album)}\" AND artist:\"${lucene(artist)}\""
        val json = getJson("$MB/release-group/?fmt=json&limit=3&query=${enc(q)}") ?: return null
        val groups = json.optJSONArray("release-groups") ?: return null
        for (i in 0 until groups.length()) {
            val g = groups.getJSONObject(i)
            if (g.optInt("score") < 90) continue
            saveCover(g.optString("id"), key)?.let { return it }
        }
        return null
    }

    /**
     * A recording search, for a track without an album tag. Most hits are "Various Artists"
     * compilations, so only releases by the track's own artist count, best first: a studio album or
     * EP (which also gives the album name), then a single, then the artist's own compilations (cover
     * only — their title would be a misleading album name). Earliest release first within each.
     */
    private fun findTrackCover(artist: String, title: String, key: String): Pair<String?, String?> {
        val q = "recording:\"${lucene(title)}\" AND artist:\"${lucene(artist)}\""
        val json = getJson("$MB/recording/?fmt=json&limit=50&query=${enc(q)}") ?: return null to null
        val recs = json.optJSONArray("recordings") ?: return null to null
        val wantTitle = plain(title)
        val wantArtist = plain(artist)
        class Candidate(val rank: Int, val date: String, val groupId: String, val album: String?)
        val candidates = ArrayList<Candidate>()
        for (i in 0 until recs.length()) {
            val r = recs.getJSONObject(i)
            if (r.optInt("score") < 90 || plain(r.optString("title")) != wantTitle) continue
            val releases = r.optJSONArray("releases") ?: continue
            for (j in 0 until releases.length()) {
                val rel = releases.getJSONObject(j)
                val credit = rel.optJSONArray("artist-credit")?.optJSONObject(0)?.optString("name")
                if (credit != null && !plain(credit).contains(wantArtist)) continue
                if (rel.optString("status", "Official") != "Official") continue
                val rg = rel.optJSONObject("release-group") ?: continue
                val type = rg.optString("primary-type")
                val secondary = rg.optJSONArray("secondary-types")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                val rank = when {
                    "Live" in secondary -> continue
                    secondary.isEmpty() && (type == "Album" || type == "EP") -> 0
                    secondary.isEmpty() && type == "Single" -> 1
                    secondary == listOf("Compilation") -> 2
                    else -> continue
                }
                val date = rel.optString("date").ifEmpty { "9999" }
                candidates += Candidate(rank, date, rg.optString("id"), if (rank == 0) rel.optString("title") else null)
            }
        }
        val tried = HashSet<String>()
        for (c in candidates.sortedWith(compareBy({ it.rank }, { it.date }))) {
            if (!tried.add(c.groupId) || tried.size > 3) continue
            saveCover(c.groupId, key)?.let { return it to c.album?.takeIf { a -> a.isNotBlank() } }
        }
        // No cover anywhere, but a real album is still worth knowing.
        return null to candidates.filter { it.rank == 0 }.minByOrNull { it.date }?.album
    }

    /** Lower case, letters and digits only: "Oerend Hard" == "oerend hard", "Rock'n'Roll" == "rocknroll". */
    private fun plain(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** Downloads the 250 px front cover of a release group into the cache; null when it has none. */
    private fun saveCover(releaseGroupId: String, key: String): String? {
        if (releaseGroupId.isBlank()) return null
        val bytes = get("$CAA/release-group/$releaseGroupId/front-250") ?: return null
        val opts = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0) return null
        val dir = File(app.filesDir, "covers").apply { mkdirs() }
        val file = File(dir, sha1(key) + ".jpg")
        val tmp = File(dir, file.name + ".part")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) { tmp.delete(); return null }
        return file.path
    }

    private fun getJson(url: String): JSONObject? = get(url, json = true)?.let {
        runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull()
    }

    private fun get(url: String, json: Boolean = false): ByteArray? {
        if (json) {
            // MusicBrainz: at most one request a second.
            val wait = lastRequest + 1500 - SystemClock.elapsedRealtime()
            if (wait > 0) Thread.sleep(wait)
            lastRequest = SystemClock.elapsedRealtime()
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", if (json) "application/json" else "image/*")
            }
            val code = conn.responseCode
            if (code != 200) {
                Log.i(TAG, "HTTP $code for ${url.substringBefore('?')}")
                if (code == 429 || code >= 500) failed = true
                return null
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
                out.toByteArray()
            }
        } catch (t: Throwable) {
            Log.i(TAG, "Request failed: $t")
            failed = true
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun age(time: Long) = System.currentTimeMillis() - time

    private fun norm(s: String) = s.lowercase().trim().replace(Regex("\\s+"), " ")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Inside a quoted Lucene phrase only the quote and the backslash need escaping. */
    private fun lucene(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
