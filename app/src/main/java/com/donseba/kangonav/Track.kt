package com.donseba.kangonav

import android.net.Uri
import java.io.File

/**
 * One audio file in the music library ([MusicDb]). [path] is the file on the stick (or internal
 * storage); [removed] means the last scan or an unplugged stick did not find it — it stays in the
 * library (greyed) and comes back when the stick returns. [cover] is a cover fetched online and
 * cached on the unit (see [CoverFetcher]), for files that carry no art of their own.
 */
data class Track(
    val id: Long,
    val path: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long,
    val favourite: Boolean = false,
    val removed: Boolean = false,
    val cover: String? = null,
) {
    /** What the player opens. */
    val uri: Uri get() = Uri.fromFile(File(path))

    /** The file path (kept under its old name for the cover lookup). */
    val data: String get() = path

    /** The folder this track lives in. */
    val folder: String get() = path.substringBeforeLast('/', "")
}

/** What a play queue is built from: the whole library, one folder, or the favourites. */
sealed class QueueSource {
    object All : QueueSource()
    object Favourites : QueueSource()
    data class Folder(val path: String) : QueueSource()

    fun key(): String = when (this) {
        All -> "all"
        Favourites -> "fav"
        is Folder -> "folder:$path"
    }

    companion object {
        fun fromKey(key: String?): QueueSource = when {
            key == "fav" -> Favourites
            key != null && key.startsWith("folder:") -> Folder(key.removePrefix("folder:"))
            else -> All
        }
    }
}

/** A folder in the "USB-mappen" list: how many tracks it holds and how many are there right now. */
data class FolderRow(val path: String, val total: Int, val present: Int) {
    val name: String get() = path.substringAfterLast('/').ifEmpty { path }
}
