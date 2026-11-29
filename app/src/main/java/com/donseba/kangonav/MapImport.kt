package com.donseba.kangonav

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.text.format.Formatter
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

/**
 * Offline maps from a USB stick: the map, routing and search data downloaded on a computer (in the
 * emulator, then copied) as KangooKaart/{tile_store, map_data}.
 *
 * Mapbox keeps those files open while the launcher runs, so an import first copies them to a staging
 * folder, and [applyPending] swaps them into place at the next start ([KangooApp], before any Mapbox
 * code runs); [restart] makes that start happen. An import replaces the offline maps on the unit.
 *
 * The copy runs in [MapImportService], in a process of its own, so it carries on when the settings
 * page closes, music starts or the launcher itself goes down. That process holds [LOCK] while it
 * copies; the launcher asks [status] how far it is and leaves the staging folder alone meanwhile.
 */
object MapImport {
    const val FOLDER = "KangooKaart"
    private const val TAG = "MapImport"
    // What the KangooKaart folder holds, and where each part goes under the app's files: the Mapbox
    // map and routing data, and the own search index. A part the stick doesn't
    // have stays as it is on the unit.
    private val PARTS = listOf("tile_store" to ".mapbox", "map_data" to ".mapbox", "zoek" to "")
    private const val STAGING = "map-import"
    private const val OLD = "map-old-"
    private const val READY = "READY"
    private const val STATE = "map-import.state"
    private const val LOCK = "map-import.lock"
    private const val MARGIN = 100L * 1024 * 1024

    // How long a just-started import may take to get its process up and take the lock.
    private const val START_GRACE_MS = 15_000L

    // The state file: one line, fields split by tabs.
    private const val COPYING = "copying"
    private const val DONE = "done"
    private const val FULL = "full"
    private const val FAILED = "failed"

    /** A KangooKaart folder found on a stick: where, how big, and when it was made (from info.txt). */
    data class Source(val dir: File, val bytes: Long, val made: String?)

    /** Not enough room on the unit for the copy. */
    class NoSpace(val needed: Long, val free: Long) : IOException("no space")

    /** Where an import stands. */
    sealed class Status {
        object Idle : Status()
        data class Copying(val percent: Int) : Status()

        /** Copied; it goes in at the next start of the launcher. */
        object Done : Status()

        /** The import's process went away before the copy was complete. */
        object Interrupted : Status()
        data class Full(val needed: Long, val free: Long) : Status()
        data class Failed(val message: String) : Status()
    }

    /** The KangooKaart folder on a plugged-in stick, or null. Walks the disk: call it off the UI thread. */
    fun find(): Source? {
        for (root in storageRoots()) {
            val dir = File(root, FOLDER)
            if (PARTS.any { (part, _) -> File(dir, part).isDirectory }) return Source(dir, sizeOf(dir), madeOn(dir))
        }
        return null
    }

    /** Starts copying [source] in [MapImportService]; [status] follows it from there. */
    fun start(context: Context, source: Source) {
        writeState(context.filesDir, "$COPYING\t0")
        MapImportService.start(context, source.dir)
    }

    /**
     * How the import stands, for the launcher's own process (not the import's). Cheap, a tiny file
     * and a lock check, so it can be asked every second on the UI thread.
     */
    fun status(context: Context): Status {
        val files = context.filesDir
        val file = File(files, STATE)
        val state = runCatching { file.readText() }.getOrDefault("").split('\t')
        val percent = state.getOrNull(1)?.toIntOrNull() ?: 0
        if (running(files)) return Status.Copying(percent)
        if (File(files, "$STAGING/$READY").exists()) return Status.Done
        return when (state[0]) {
            // Nobody holds the lock: not started yet, or its process died halfway.
            COPYING -> if (System.currentTimeMillis() - file.lastModified() < START_GRACE_MS) {
                Status.Copying(percent)
            } else {
                Status.Interrupted
            }
            FULL -> Status.Full(state.getOrNull(1)?.toLongOrNull() ?: 0, state.getOrNull(2)?.toLongOrNull() ?: 0)
            FAILED -> Status.Failed(state.getOrNull(1).orEmpty())
            else -> Status.Idle
        }
    }

    /** The line for [status] on the settings page and in the notification; null when idle. */
    fun describe(context: Context, status: Status): String? = when (status) {
        Status.Idle -> null
        is Status.Copying -> context.getString(R.string.offline_usb_copying, status.percent)
        Status.Done -> context.getString(R.string.offline_usb_ready)
        Status.Interrupted -> context.getString(R.string.offline_usb_interrupted)
        is Status.Full -> context.getString(
            R.string.offline_usb_no_space,
            Formatter.formatShortFileSize(context, status.needed),
            Formatter.formatShortFileSize(context, status.free),
        )
        is Status.Failed -> context.getString(R.string.offline_usb_failed, status.message)
    }

    /**
     * The copy itself, run by [MapImportService] in its own process: copies the KangooKaart folder
     * [dir] into the staging folder, holding [LOCK] throughout. [onProgress] gets 0..100, only when
     * it changes. Returns [Status.Done], [Status.Full] or [Status.Failed].
     */
    fun run(context: Context, dir: File, onProgress: (Int) -> Unit): Status {
        val files = context.filesDir
        RandomAccessFile(File(files, LOCK), "rw").use { raf ->
            // Blocks only for the moment the launcher's status check holds it.
            val lock = raf.channel.lock()
            val error = runCatching {
                stage(context, Source(dir, sizeOf(dir), madeOn(dir))) { pct ->
                    writeState(files, "$COPYING\t$pct")
                    onProgress(pct)
                }
            }.exceptionOrNull()
            val result = when (error) {
                null -> Status.Done
                is NoSpace -> Status.Full(error.needed, error.free)
                else -> Status.Failed((error.message ?: error.toString()).replace(Regex("\\s+"), " "))
            }
            if (error != null) {
                Log.w(TAG, "Import failed", error)
                File(files, STAGING).deleteRecursively()
            }
            // The outcome is on disk before the lock goes, so the launcher never sees a gap.
            writeState(
                files,
                when (result) {
                    is Status.Full -> "$FULL\t${result.needed}\t${result.free}"
                    is Status.Failed -> "$FAILED\t${result.message}"
                    else -> DONE
                },
            )
            lock.release()
            return result
        }
    }

    /**
     * True while the import's process holds [LOCK]. Only for the launcher's process: closing the
     * file would drop a lock this process held itself.
     */
    private fun running(files: File): Boolean = try {
        RandomAccessFile(File(files, LOCK), "rw").use { raf ->
            val lock = raf.channel.tryLock()
            lock?.release()
            lock == null
        }
    } catch (e: OverlappingFileLockException) {
        true
    } catch (e: IOException) {
        false
    }

    private fun writeState(files: File, text: String) {
        runCatching {
            val tmp = File(files, "$STATE.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(File(files, STATE))) throw IOException("Cannot write $STATE")
        }.onFailure { Log.w(TAG, "Could not save the import state", it) }
    }

    private fun stage(context: Context, source: Source, onProgress: (Int) -> Unit) {
        val staging = File(context.filesDir, STAGING)
        staging.deleteRecursively()
        val free = context.filesDir.usableSpace
        if (free < source.bytes + MARGIN) throw NoSpace(source.bytes + MARGIN, free)
        Log.i(TAG, "Importing ${source.bytes} bytes from ${source.dir}")
        val total = source.bytes.coerceAtLeast(1)
        var copied = 0L
        var shown = -1
        for ((part, _) in PARTS) {
            val from = File(source.dir, part)
            if (!from.isDirectory) continue
            copyTree(from, File(staging, part)) { n ->
                copied += n
                val pct = (copied * 100 / total).toInt().coerceIn(0, 100)
                if (pct != shown) {
                    shown = pct
                    onProgress(pct)
                }
            }
        }
        // Only a complete copy is swapped in; an interrupted one is thrown away at the next start.
        File(staging, READY).writeText(source.made.orEmpty())
        Log.i(TAG, "Import staged, swapping in at the next start")
    }

    private fun copyTree(from: File, to: File, onBytes: (Long) -> Unit) {
        if (!to.isDirectory && !to.mkdirs()) throw IOException("Cannot create $to")
        val buffer = ByteArray(256 * 1024)
        for (child in from.listFiles() ?: throw IOException("Cannot read $from")) {
            if (isLitter(child)) continue
            val target = File(to, child.name)
            if (child.isDirectory) {
                copyTree(child, target, onBytes)
            } else {
                child.inputStream().use { input ->
                    target.outputStream().use { output ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            onBytes(n.toLong())
                        }
                    }
                }
            }
        }
    }

    /**
     * At start, before any Mapbox code: swap a staged import into place (instant renames on the same
     * disk). The replaced maps, and an interrupted import, are deleted in the background. A copy
     * still running in its own process (the launcher restarted meanwhile) is left alone.
     */
    fun applyPending(context: Context) {
        val files = context.filesDir
        val staging = File(files, STAGING)
        val copying = running(files)
        if (!copying) File(files, STATE).delete() // a fresh start shows no old outcome
        if (staging.exists() && !copying) {
            val old = File(files, OLD + System.currentTimeMillis())
            if (File(staging, READY).exists()) {
                old.mkdirs()
                for ((part, under) in PARTS) {
                    val incoming = File(staging, part)
                    if (!incoming.isDirectory) continue
                    val current = File(File(files, under).apply { mkdirs() }, part)
                    if (current.exists() && !current.renameTo(File(old, part))) {
                        Log.w(TAG, "Could not move the old $part aside")
                        continue
                    }
                    if (!incoming.renameTo(current)) Log.w(TAG, "Could not move the imported $part into place")
                }
                Log.i(TAG, "Imported maps swapped in")
                staging.renameTo(File(old, "rest"))
            } else {
                staging.renameTo(old) // an interrupted copy
            }
        }
        // Clear old maps (this import's or an earlier one's) off the main thread.
        val leftovers = files.listFiles { f -> f.name.startsWith(OLD) }.orEmpty()
        if (leftovers.isNotEmpty()) Thread({ leftovers.forEach { it.deleteRecursively() } }, "map-import-cleanup").start()
    }

    /** Restart the launcher so [applyPending] runs: relaunch shortly, then end this process. */
    fun restart(context: Context) {
        val intent = Intent(context, ShellActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pending = PendingIntent.getActivity(context, 0, intent, flags)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .set(AlarmManager.RTC, System.currentTimeMillis() + 800, pending)
        Process.killProcess(Process.myPid())
    }

    private fun sizeOf(dir: File): Long =
        dir.walkTopDown().onEnter { !isLitter(it) }.filter { it.isFile && !isLitter(it) }.sumOf { it.length() }

    private fun madeOn(dir: File): String? = runCatching {
        File(dir, "info.txt").readLines().firstOrNull { it.startsWith("gemaakt=") }?.substringAfter('=')
    }.getOrNull()

    // Files a Mac leaves on a stick (resource forks, Finder data); not part of the maps.
    private fun isLitter(f: File) = f.name.startsWith("._") || f.name == ".DS_Store"
}
