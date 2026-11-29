package com.donseba.kangonav

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The MapLibre map's PMTiles file on the unit. It lives in the app's own
 * folder on the storage and is fetched whole from the server (Settings > Navigatie > Kaart),
 * so drawing the map never needs a connection. Used only while no areas ([Gebieden]) are on the
 * unit.
 */
object KaartFile : DownloadedFile(folder = "kaart", extension = ".pmtiles", thread = "kaart-ophalen")

/**
 * The route package for Valhalla on the unit ([UnitValhalla]): the
 * server's routing tiles as one tar, fetched whole like the map file, so routes need no connection.
 */
object RouteFile : DownloadedFile(folder = "routes", extension = ".tar", thread = "routes-ophalen")

/** One big file in the app's own folder on the storage, fetched whole from the server. */
open class DownloadedFile(private val folder: String, private val extension: String, private val thread: String) {
    data class Status(val running: Boolean = false, val doneMb: Long = 0, val totalMb: Long = 0, val error: String? = null)

    private val mb = 1024L * 1024L

    @Volatile
    var status = Status()
        private set

    /** Hears every change of [status], on the main thread (set by the screen that shows it). */
    var onUpdate: ((Status) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    fun dir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, folder)

    /** The file there (the newest, if more than one), or null. */
    fun current(context: Context): File? =
        dir(context).listFiles { f -> f.isFile && f.name.endsWith(extension) }?.maxByOrNull { it.lastModified() }

    /** Fetches [url] whole, then swaps it in; a broken download leaves the old file alone. */
    fun fetch(context: Context, url: String) {
        if (status.running) return
        val app = context.applicationContext
        update(Status(running = true))
        Thread({
            val name = url.substringAfterLast('/').substringBefore('?').ifEmpty { "$folder$extension" }
                .let { if (it.endsWith(extension)) it else "$it$extension" }
            val folder = dir(app)
            val target = File(folder, name)
            val part = File(folder, "$name.part")
            val result = runCatching {
                folder.mkdirs()
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 30_000
                Licentie.sign(app, connection) // the server asks a licence for maps and route packages
                if (connection.responseCode == HttpURLConnection.HTTP_FORBIDDEN) error(app.getString(R.string.licentie_server_weigert))
                val total = connection.contentLengthLong
                connection.inputStream.use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(256 * 1024)
                        var done = 0L
                        var shown = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            if (done - shown > 4 * mb) {
                                shown = done
                                update(Status(running = true, doneMb = done / mb, totalMb = total / mb))
                            }
                        }
                    }
                }
                if (total > 0 && part.length() != total) error("onvolledig: ${part.length()} van $total bytes")
                target.delete()
                if (!part.renameTo(target)) error("kan ${target.name} niet opslaan")
            }
            part.delete()
            update(result.fold({ Status() }, { Status(error = it.message ?: it.toString()) }))
        }, thread).start()
    }

    private fun update(s: Status) {
        status = s
        main.post { onUpdate?.invoke(s) }
    }
}
