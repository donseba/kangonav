package com.donseba.kangonav

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * The on-device music library: one row per audio file ever found, so the Muziek screen never has
 * to read the stick to show a list. [MusicLibrary] fills and updates it in the background; the UI
 * and [MusicPlayer] only read it, a page at a time. Plain SQLite (no extra libraries), WAL so the
 * UI can read while a scan writes.
 */
internal class MusicDb(context: Context) : SQLiteOpenHelper(context, "music.db", null, 1) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                path TEXT NOT NULL UNIQUE,
                folder TEXT NOT NULL,
                name TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT,
                album TEXT,
                track_no INTEGER NOT NULL DEFAULT 0,
                duration INTEGER NOT NULL DEFAULT 0,
                size INTEGER NOT NULL DEFAULT 0,
                mtime INTEGER NOT NULL DEFAULT 0,
                tagged INTEGER NOT NULL DEFAULT 0,
                favourite INTEGER NOT NULL DEFAULT 0,
                removed INTEGER NOT NULL DEFAULT 0,
                added INTEGER NOT NULL,
                seen INTEGER NOT NULL DEFAULT 0,
                cover TEXT,
                cover_state INTEGER NOT NULL DEFAULT 0
            )""",
        )
        db.execSQL("CREATE INDEX tracks_folder ON tracks(folder, track_no, name)")
        db.execSQL("CREATE INDEX tracks_removed ON tracks(removed, tagged)")
        // Online lookups already done (album or single track), so they are not asked again.
        db.execSQL("CREATE TABLE lookups (key TEXT PRIMARY KEY, cover TEXT, album TEXT, time INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // ===== Scanning (called on the library's own thread) =====

    class Existing(val id: Long, val size: Long, val mtime: Long, val removed: Boolean)

    /** The rows already known in [folder], by file name. One folder at a time keeps memory low. */
    fun existingIn(folder: String): HashMap<String, Existing> {
        val out = HashMap<String, Existing>()
        readableDatabase.rawQuery(
            "SELECT id, name, size, mtime, removed FROM tracks WHERE folder = ?",
            arrayOf(folder),
        ).use { c ->
            while (c.moveToNext()) {
                out[c.getString(1)] = Existing(c.getLong(0), c.getLong(2), c.getLong(3), c.getInt(4) != 0)
            }
        }
        return out
    }

    fun insert(path: String, folder: String, name: String, guess: NameGuess, size: Long, mtime: Long, gen: Long) {
        val v = ContentValues(11).apply {
            put("path", path)
            put("folder", folder)
            put("name", name)
            put("title", guess.title)
            put("artist", guess.artist)
            put("track_no", guess.trackNo)
            put("size", size)
            put("mtime", mtime)
            put("added", System.currentTimeMillis())
            put("seen", gen)
            put("removed", 0)
        }
        writableDatabase.insertWithOnConflict("tracks", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** The file changed on the stick (other size or date): read its tags again. */
    fun changed(id: Long, size: Long, mtime: Long, gen: Long) {
        val v = ContentValues(5).apply {
            put("size", size); put("mtime", mtime); put("seen", gen); put("removed", 0); put("tagged", 0)
        }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
    }

    fun markSeen(ids: List<Long>, gen: Long) {
        for (chunk in ids.chunked(400)) {
            writableDatabase.execSQL(
                "UPDATE tracks SET seen = ?, removed = 0 WHERE id IN (${chunk.joinToString(",")})",
                arrayOf<Any>(gen),
            )
        }
    }

    /** Everything this scan did not find is no longer there: flag it (kept, greyed). */
    fun markUnseenRemoved(gen: Long): Int = writableDatabase.compileStatement(
        "UPDATE tracks SET removed = 1 WHERE seen <> ? AND removed = 0",
    ).use { it.bindLong(1, gen); it.executeUpdateDelete() }

    /** A stick went away: flag all its tracks at once, without touching the stick. */
    fun markRemovedUnder(root: String): Int = writableDatabase.compileStatement(
        "UPDATE tracks SET removed = 1 WHERE removed = 0 AND path >= ? AND path < ?",
    ).use {
        it.bindString(1, "$root/")
        it.bindString(2, "${root}0") // '0' sorts right after '/'
        it.executeUpdateDelete()
    }

    fun countPresent(): Int = longQuery("SELECT COUNT(*) FROM tracks WHERE removed = 0").toInt()

    fun countRemoved(): Int = longQuery("SELECT COUNT(*) FROM tracks WHERE removed = 1").toInt()

    class Untagged(val id: Long, val path: String, val folder: String, val name: String, val title: String, val artist: String?)

    fun untagged(limit: Int): List<Untagged> {
        val out = ArrayList<Untagged>(limit)
        readableDatabase.rawQuery(
            "SELECT id, path, folder, name, title, artist FROM tracks WHERE removed = 0 AND tagged = 0 " +
                "ORDER BY folder, name LIMIT $limit",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out += Untagged(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5))
            }
        }
        return out
    }

    fun applyTags(id: Long, tags: Tags?) {
        val v = ContentValues(6).apply {
            put("tagged", 1)
            if (tags != null) {
                put("title", tags.title)
                put("artist", tags.artist)
                put("album", tags.album)
                put("duration", tags.durationMs)
                put("track_no", tags.trackNo)
            }
        }
        writableDatabase.update("tracks", v, "id = ?", arrayOf(id.toString()))
    }

    // ===== Reading (any thread) =====

    private val trackCols = "id, path, title, artist, album, duration, favourite, removed, cover"

    private fun Cursor.toTrack() = Track(
        id = getLong(0),
        path = getString(1),
        title = getString(2),
        artist = getString(3),
        album = getString(4),
        durationMs = getLong(5),
        favourite = getInt(6) != 0,
        removed = getInt(7) != 0,
        cover = getString(8),
    )

    fun track(id: Long): Track? = readableDatabase.rawQuery(
        "SELECT $trackCols FROM tracks WHERE id = ?",
        arrayOf(id.toString()),
    ).use { c -> if (c.moveToFirst()) c.toTrack() else null }

    /** A page of tracks by id (the visible rows of a list). */
    fun tracks(ids: Collection<Long>): Map<Long, Track> {
        val out = HashMap<Long, Track>(ids.size * 2)
        for (chunk in ids.chunked(400)) {
            readableDatabase.rawQuery(
                "SELECT $trackCols FROM tracks WHERE id IN (${chunk.joinToString(",")})",
                null,
            ).use { c -> while (c.moveToNext()) c.toTrack().let { out[it.id] = it } }
        }
        return out
    }

    /** The track ids for a queue or list, in folder / track-number / file-name order. */
    fun ids(source: QueueSource, presentOnly: Boolean): LongArray {
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        if (presentOnly) where += "removed = 0"
        when (source) {
            QueueSource.All -> Unit
            QueueSource.Favourites -> where += "favourite = 1"
            is QueueSource.Folder -> { where += "folder = ?"; args += source.path }
        }
        val sql = "SELECT id FROM tracks" +
            (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
            " ORDER BY folder COLLATE NOCASE, track_no, name COLLATE NOCASE"
        return readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            LongArray(c.count) { i -> c.moveToPosition(i); c.getLong(0) }
        }
    }

    /** The ids among [ids] that are flagged removed right now. */
    fun goneAmong(ids: LongArray): HashSet<Long> {
        val out = HashSet<Long>()
        for (chunk in ids.asList().chunked(400)) {
            readableDatabase.rawQuery(
                "SELECT id FROM tracks WHERE removed = 1 AND id IN (${chunk.joinToString(",")})",
                null,
            ).use { c -> while (c.moveToNext()) out += c.getLong(0) }
        }
        return out
    }

    /** All folders holding audio: the ones that are there first, then those only remembered. */
    fun folders(): List<FolderRow> {
        val out = ArrayList<FolderRow>()
        readableDatabase.rawQuery(
            "SELECT folder, COUNT(*), SUM(removed = 0) AS present FROM tracks GROUP BY folder " +
                "ORDER BY present = 0, folder COLLATE NOCASE",
            null,
        ).use { c -> while (c.moveToNext()) out += FolderRow(c.getString(0), c.getInt(1), c.getInt(2)) }
        return out
    }

    fun favouriteCount(presentOnly: Boolean): Int = longQuery(
        "SELECT COUNT(*) FROM tracks WHERE favourite = 1" + if (presentOnly) " AND removed = 0" else "",
    ).toInt()

    fun setFavourite(id: Long, favourite: Boolean) {
        writableDatabase.execSQL("UPDATE tracks SET favourite = ? WHERE id = ?", arrayOf<Any>(if (favourite) 1 else 0, id))
    }

    // ===== Covers (see CoverFetcher) =====

    class CoverTask(val artist: String, val album: String?, val title: String?, val samplePath: String)

    /** Albums (artist + album) that have not had their cover looked at yet. */
    fun albumsWithoutCoverCheck(limit: Int): List<CoverTask> {
        val out = ArrayList<CoverTask>()
        readableDatabase.rawQuery(
            "SELECT artist, album, MIN(path) FROM tracks WHERE removed = 0 AND tagged = 1 AND cover_state = 0 " +
                "AND artist IS NOT NULL AND album IS NOT NULL GROUP BY artist, album LIMIT $limit",
            null,
        ).use { c -> while (c.moveToNext()) out += CoverTask(c.getString(0), c.getString(1), null, c.getString(2)) }
        return out
    }

    /** Single tracks with an artist and title but no album (often only a file name): look them up one by one. */
    fun tracksWithoutAlbum(limit: Int): List<CoverTask> {
        val out = ArrayList<CoverTask>()
        readableDatabase.rawQuery(
            "SELECT artist, title, path FROM tracks WHERE removed = 0 AND tagged = 1 AND cover_state = 0 " +
                "AND artist IS NOT NULL AND album IS NULL LIMIT $limit",
            null,
        ).use { c -> while (c.moveToNext()) out += CoverTask(c.getString(0), null, c.getString(1), c.getString(2)) }
        return out
    }

    /** cover_state: 1 = the file or its folder has art, 2 = cached online cover, 3 = looked up, nothing. */
    fun setAlbumCover(artist: String, album: String, state: Int, cover: String?) {
        writableDatabase.execSQL(
            "UPDATE tracks SET cover_state = ?, cover = ? WHERE artist = ? AND album = ?",
            arrayOf<Any?>(state, cover, artist, album),
        )
    }

    fun setTrackCover(path: String, state: Int, cover: String?, album: String?) {
        if (album != null) {
            writableDatabase.execSQL(
                "UPDATE tracks SET cover_state = ?, cover = ?, album = ? WHERE path = ?",
                arrayOf<Any?>(state, cover, album, path),
            )
        } else {
            writableDatabase.execSQL(
                "UPDATE tracks SET cover_state = ?, cover = ? WHERE path = ?",
                arrayOf<Any?>(state, cover, path),
            )
        }
    }

    class Lookup(val cover: String?, val album: String?, val time: Long)

    fun lookup(key: String): Lookup? = readableDatabase.rawQuery(
        "SELECT cover, album, time FROM lookups WHERE key = ?",
        arrayOf(key),
    ).use { c -> if (c.moveToFirst()) Lookup(c.getString(0), c.getString(1), c.getLong(2)) else null }

    fun saveLookup(key: String, cover: String?, album: String?) {
        val v = ContentValues(4).apply {
            put("key", key); put("cover", cover); put("album", album); put("time", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("lookups", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun longQuery(sql: String): Long =
        readableDatabase.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    /** Tags read from MediaStore or from the file itself. */
    class Tags(val title: String, val artist: String?, val album: String?, val durationMs: Long, val trackNo: Int)
}

/** What a file name says about a track ("01 - Artist - Title.mp3"), before (or without) tags. */
internal data class NameGuess(val title: String, val artist: String?, val trackNo: Int) {
    companion object {
        private val leadingNumber = Regex("^(\\d{1,3})\\s*[-.)]?\\s+(.+)$")

        fun from(fileName: String): NameGuess {
            var s = fileName.substringBeforeLast('.').replace('_', ' ').trim()
            var no = 0
            leadingNumber.find(s)?.let { m ->
                no = m.groupValues[1].toInt()
                s = m.groupValues[2].trim()
            }
            val dash = s.indexOf(" - ")
            if (dash > 0 && dash < s.length - 3) {
                return NameGuess(s.substring(dash + 3).trim(), s.substring(0, dash).trim(), no)
            }
            return NameGuess(s.ifEmpty { fileName }, null, no)
        }
    }
}
