package com.donseba.kangonav

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The USB music library: keeps [MusicDb] in step with what is on the sticks, in the background.
 *
 * A scan walks the mounted volumes folder by folder, comparing name, size and date with the rows
 * it already has: new files are added at once (titled from the file name), changed ones re-read,
 * and whatever is not found any more is flagged removed (kept, so it returns with the stick). The
 * tags (MediaStore first, else the file itself) are filled in afterwards, a few files at a time,
 * so the lists show up immediately. Unplugging a stick flags its tracks straight away from the
 * mount broadcast, without touching the stick, and tells [MusicPlayer] to let go of it.
 *
 * Everything that writes runs on one low-priority thread. Listeners are called on the main thread.
 */
object MusicLibrary {
    private const val TAG = "MusicLibrary"
    private val AUDIO_EXT = setOf("mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "opus", "wma", "mkv")
    private val SKIP_DIRS = setOf("android", "lost.dir", "kangookaart", "system volume information", "\$recycle.bin")
    private const val MAX_DEPTH = 8
    private const val TAG_CHUNK = 12
    private const val NOTIFY_EVERY_MS = 1200L

    enum class Event {
        /** Rows were added or tags filled in: lists should reload what they show. */
        CHANGED,

        /** The counts or the scanning flag changed ([status]). */
        STATUS,

        /** A scan has finished: the database now matches what is plugged in. */
        SCANNED,

        /** A volume went away (the root is passed along); its tracks are flagged next. */
        VOLUME_GONE,
    }

    fun interface Listener {
        fun onLibrary(event: Event, root: String?)
    }

    /** What the library looks like now, for the status line under "USB-mappen". */
    data class Status(
        val scanning: Boolean = false,
        val present: Int = 0,
        val removed: Int = 0,
        val added: Int = 0,
        val returned: Int = 0,
        val missing: Int = 0,
        val noAccess: Boolean = false,
        val scannedOnce: Boolean = false,
    )

    @Volatile
    var status = Status()
        private set

    private lateinit var app: Context
    private val settings by lazy { Apps(app) }
    internal lateinit var db: MusicDb
        private set
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "music-library")
    }
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val scanPending = AtomicBoolean(false)
    private var tagging = false        // only touched on the io thread
    private var lastNotify = 0L        // io thread
    private var started = false
    private val goneRoots = HashSet<String>() // main thread

    val ready: Boolean get() = ::db.isInitialized

    /** Opens the database and starts listening for sticks (idempotent; any thread). */
    @Synchronized
    fun init(context: Context) {
        if (::db.isInitialized) return
        app = context.applicationContext
        db = MusicDb(app)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(mountReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            app.registerReceiver(mountReceiver, filter)
        }
        io.execute { refreshCounts() }
        CoverFetcher.init(app)
    }

    fun addListener(l: Listener) { listeners += l }

    fun removeListener(l: Listener) { listeners -= l }

    /** Scans once per launcher start; later scans come from a stick being plugged in or [rescan]. */
    fun ensureScanned() {
        if (started) return
        started = true
        requestScan(0)
    }

    /** "Opnieuw scannen": see what is still there and what is new. */
    fun rescan() = requestScan(0)

    fun hasAccess(): Boolean = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M -> true
        Build.VERSION.SDK_INT >= 33 ->
            app.checkSelfPermission("android.permission.READ_MEDIA_AUDIO") == PackageManager.PERMISSION_GRANTED
        else -> app.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    /** Runs [block] on the library thread (writes stay in order with the scan). */
    internal fun onLibraryThread(block: () -> Unit) = io.execute { runCatching(block).onFailure { Log.w(TAG, "Library task failed", it) } }

    /** Lists should reload what they show (tags or covers changed). */
    fun notifyChanged() = post(Event.CHANGED, null)

    fun setFavourite(id: Long, favourite: Boolean) = onLibraryThread {
        db.setFavourite(id, favourite)
        post(Event.CHANGED, null)
    }

    /**
     * The player could not find [path] (the stick went before Android said so). Flag the whole
     * volume when its folder has gone too, so the player stops instead of trying track after track.
     * Called on any thread; returns true when the volume itself is gone.
     */
    fun reportMissing(path: String): Boolean {
        val root = musicRoots(app).firstOrNull { path.startsWith(it.path + "/") }
        val gone = root == null
        if (gone) {
            val guess = guessRoot(path)
            main.post { volumeGone(guess) }
        } else {
            requestScan(500)
        }
        return gone
    }

    /** /storage/ABCD-1234/Muziek/x.mp3 -> /storage/ABCD-1234 (the volume it was on). */
    private fun guessRoot(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return when {
            parts.size >= 3 && parts[0] == "storage" && parts[1] == "emulated" -> "/storage/emulated/${parts[2]}"
            parts.size >= 2 && parts[0] == "mnt" && parts[1] == "media_rw" && parts.size >= 3 -> "/mnt/media_rw/${parts[2]}"
            parts.size >= 2 -> "/${parts[0]}/${parts[1]}"
            else -> path.substringBeforeLast('/')
        }
    }

    // ===== Mount events =====

    private val mountReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val path = intent.data?.path ?: return
            Log.i(TAG, "${intent.action} $path")
            if (intent.action == Intent.ACTION_MEDIA_MOUNTED) {
                goneRoots -= path
                // Give the volume a moment to settle before walking it.
                requestScan(1500)
            } else {
                volumeGone(path)
            }
        }
    }

    /** Main thread. EJECT, UNMOUNTED and REMOVED arrive in a row: act on the first. */
    private fun volumeGone(root: String) {
        if (!goneRoots.add(root)) return
        for (l in listeners) runCatching { l.onLibrary(Event.VOLUME_GONE, root) }
        onLibraryThread {
            val n = db.markRemovedUnder(root)
            Log.i(TAG, "Volume $root gone: $n tracks flagged")
            refreshCounts()
            post(Event.CHANGED, root)
            post(Event.STATUS, null)
        }
    }

    // ===== Scanning =====

    private fun requestScan(delayMs: Long) {
        if (!ready) return
        if (!scanPending.compareAndSet(false, true)) return
        main.postDelayed({
            io.execute {
                scanPending.set(false)
                runCatching { scan() }.onFailure {
                    Log.w(TAG, "Scan failed", it)
                    status = status.copy(scanning = false)
                    post(Event.STATUS, null)
                }
            }
        }, delayMs)
    }

    private class Counts { var added = 0; var returned = 0; var seen = 0 }

    private fun scan() {
        val started = SystemClock.elapsedRealtime()
        val gen = System.currentTimeMillis()
        if (!hasAccess()) {
            Log.w(TAG, "No storage permission; not scanning")
            status = status.copy(scanning = false, noAccess = true)
            post(Event.STATUS, null)
            return
        }
        status = status.copy(scanning = true, noAccess = false)
        post(Event.STATUS, null)

        val counts = Counts()
        val roots = musicRoots(app)
        Log.i(TAG, "Scanning ${roots.joinToString { it.path }}")
        for (root in roots) walk(root, 0, gen, counts)
        val missing = db.markUnseenRemoved(gen)

        refreshCounts()
        status = status.copy(
            scanning = false, added = counts.added, returned = counts.returned, missing = missing, scannedOnce = true,
        )
        Log.i(
            TAG,
            "Scan done in ${SystemClock.elapsedRealtime() - started} ms: ${counts.seen} files, " +
                "${counts.added} new, ${counts.returned} back, $missing missing",
        )
        post(Event.CHANGED, null)
        post(Event.STATUS, null)
        post(Event.SCANNED, null)
        if (!tagging) {
            tagging = true
            io.execute { tagStep() }
        }
    }

    private fun walk(dir: File, depth: Int, gen: Long, counts: Counts) {
        if (depth > MAX_DEPTH) return
        val children = dir.listFiles() ?: return
        var existing: HashMap<String, MusicDb.Existing>? = null
        val seen = ArrayList<Long>()
        val folder = dir.path
        val subdirs = ArrayList<File>()
        var inTx = false
        try {
            for (child in children) {
                val name = child.name
                if (name.startsWith(".")) continue // hidden, and macOS "._x.mp3" shadow files
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in AUDIO_EXT || !child.isFile) {
                    if (child.isDirectory && name.lowercase() !in SKIP_DIRS) subdirs += child
                    continue
                }
                if (existing == null) existing = db.existingIn(folder)
                if (!inTx) { db.writableDatabase.beginTransactionNonExclusive(); inTx = true }
                counts.seen++
                val size = child.length()
                val mtime = child.lastModified()
                val e = existing[name]
                when {
                    e == null -> {
                        db.insert(child.path, folder, name, NameGuess.from(name), size, mtime, gen)
                        counts.added++
                    }
                    e.size != size || e.mtime != mtime -> {
                        db.changed(e.id, size, mtime, gen)
                        if (e.removed) counts.returned++
                    }
                    else -> {
                        seen += e.id
                        if (e.removed) counts.returned++
                    }
                }
            }
            if (seen.isNotEmpty()) db.markSeen(seen, gen)
            if (inTx) db.writableDatabase.setTransactionSuccessful()
        } finally {
            if (inTx) db.writableDatabase.endTransaction()
        }
        if (inTx) maybeNotify()
        for (sub in subdirs) walk(sub, depth + 1, gen, counts)
    }

    // ===== Tags, a few files per step so other work (an unplugged stick) never waits long =====

    private fun tagStep() {
        val rows = runCatching { db.untagged(TAG_CHUNK) }.getOrDefault(emptyList())
        if (rows.isEmpty()) {
            tagging = false
            post(Event.CHANGED, null)
            CoverFetcher.kick()
            return
        }
        val fromStore = mediaStoreTags(rows.map { it.folder }.distinct())
        db.writableDatabase.beginTransactionNonExclusive()
        try {
            for (r in rows) {
                val guess = NameGuess.from(r.name)
                val tags = fromStore[r.path] ?: readTags(r.path)
                db.applyTags(
                    r.id,
                    tags?.let {
                        MusicDb.Tags(
                            title = it.title.ifBlank { guess.title },
                            artist = it.artist ?: guess.artist,
                            album = it.album,
                            durationMs = it.durationMs,
                            trackNo = if (it.trackNo > 0) it.trackNo else guess.trackNo,
                        )
                    },
                )
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally {
            db.writableDatabase.endTransaction()
        }
        maybeNotify()
        io.execute { tagStep() }
    }

    /** Tags MediaStore already has for files in [folders] (fast: no file is opened). */
    private fun mediaStoreTags(folders: List<String>): Map<String, MusicDb.Tags> {
        val out = HashMap<String, MusicDb.Tags>()
        val cols = arrayOf(
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
        )
        for (folder in folders) {
            runCatching {
                app.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cols,
                    "${MediaStore.Audio.Media.DATA} >= ? AND ${MediaStore.Audio.Media.DATA} < ?",
                    arrayOf("$folder/", "${folder}0"),
                    null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val path = c.getString(0) ?: continue
                        if (path.substringBeforeLast('/') != folder) continue
                        val duration = c.getLong(4)
                        if (duration <= 0) continue // not really indexed yet: read the file instead
                        // Without a title tag MediaStore puts the file name there: then parse that instead.
                        val bare = path.substringAfterLast('/').substringBeforeLast('.')
                        out[path] = MusicDb.Tags(
                            title = c.getString(1)?.takeUnless { it.isBlank() || it == bare } ?: "",
                            artist = c.getString(2)?.takeUnless { it.isBlank() || it == "<unknown>" },
                            album = c.getString(3)?.takeUnless { it.isBlank() || it == "<unknown>" },
                            durationMs = duration,
                            trackNo = c.getInt(5) % 1000,
                        )
                    }
                }
            }.onFailure { Log.w(TAG, "MediaStore lookup failed: $it") }
        }
        return out
    }

    private fun readTags(path: String): MusicDb.Tags? {
        val file = File(path)
        if (!file.canRead()) return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            fun key(k: Int) = mmr.extractMetadata(k)?.trim()?.takeUnless { it.isEmpty() }
            MusicDb.Tags(
                title = key(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: "",
                artist = key(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: key(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = key(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = key(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                trackNo = key(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0,
            )
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun refreshCounts() {
        runCatching {
            status = status.copy(present = db.countPresent(), removed = db.countRemoved())
        }
    }

    private fun maybeNotify() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotify < NOTIFY_EVERY_MS) return
        lastNotify = now
        post(Event.CHANGED, null)
    }

    private fun post(event: Event, root: String?) {
        main.post { for (l in listeners) runCatching { l.onLibrary(event, root) } }
    }

    // ===== Cover art =====

    /**
     * Cover art for a track: the picture embedded in the file first, then a cover image lying
     * next to it (cover.jpg / folder.jpg / albumart.jpg), then one fetched online and cached on the
     * unit ([CoverFetcher]). Decoded no larger than [maxPx] so a cover never costs much memory.
     */
    fun artFor(track: Track, maxPx: Int = 512): Bitmap? {
        embeddedArt(track.path, maxPx)?.let { return it }
        folderArtFile(track.path)?.let { f -> decodeFile(f, maxPx)?.let { return it } }
        // Covers fetched online are only shown while that is switched on in Settings.
        if (!settings.musicOnlineCovers) return null
        return track.cover?.let { decodeFile(File(it), maxPx) }
    }

    /** Does the file or its folder bring its own cover? (No decoding: just looks.) */
    internal fun hasOwnArt(path: String): Boolean {
        if (folderArtFile(path) != null) return true
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            mmr.embeddedPicture != null
        } catch (t: Throwable) {
            false
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun embeddedArt(path: String, maxPx: Int): Bitmap? {
        if (!File(path).canRead()) return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val bytes = mmr.embeddedPicture ?: return null
            val opts = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            opts.inJustDecodeBounds = false
            opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight, maxPx)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private val FOLDER_ART = listOf("cover.jpg", "cover.png", "folder.jpg", "folder.png", "albumart.jpg", "album.jpg", "front.jpg")

    private fun folderArtFile(path: String): File? = runCatching {
        val dir = File(path).parentFile ?: return null
        FOLDER_ART.map { File(dir, it) }.firstOrNull { it.isFile && it.canRead() }
    }.getOrNull()

    private fun decodeFile(file: File, maxPx: Int): Bitmap? = runCatching {
        if (!file.isFile) return null
        val opts = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        opts.inJustDecodeBounds = false
        opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight, maxPx)
        BitmapFactory.decodeFile(file.absolutePath, opts)
    }.getOrNull()

    private fun sampleSize(w: Int, h: Int, maxPx: Int): Int {
        var s = 1
        var mw = w
        var mh = h
        while (mw / 2 >= maxPx && mh / 2 >= maxPx) {
            mw /= 2; mh /= 2; s *= 2
        }
        return s
    }
}
