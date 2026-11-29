package com.donseba.kangonav

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Valhalla on the unit: routes without a connection, from a route
 * package fetched at home (an area's, [Gebieden], or the single [RouteFile]; the same tiles as the
 * server's). Opened on the first route and kept for the trip (rerouting), closed again by [close]
 * after the trip so its memory goes back; another package (another area) reopens it. One request at
 * a time.
 */
object UnitValhalla {

    /** The engine said no ({"code", "message"}): no road near a point, no path, too far, … */
    class Refused(val code: Int, message: String) : Exception(message)

    private var engine: ValhallaBridge? = null
    private var openFor: String? = null

    /** Runs one Valhalla "route" request (JSON) on the unit with the package [tar]; the answer's bytes, or throws. */
    @Synchronized
    fun route(context: Context, tar: File, request: String): ByteArray {
        val key = "${tar.path}:${tar.lastModified()}:${tar.length()}"
        if (engine == null || openFor != key) {
            closeEngine()
            val started = SystemClock.elapsedRealtime()
            engine = ValhallaBridge(writeConfig(context, tar).path)
            openFor = key
            Log.i(TAG, "Opened ${tar.name} in ${SystemClock.elapsedRealtime() - started} ms")
        }
        val answer = engine!!.route(request)
        refusal(answer)?.let { no ->
            // 171: no road within reach of a point, i.e. it lies outside the package.
            if (no.code == NO_ROAD_NEAR) throw Refused(no.code, context.getString(R.string.route_outside_package))
            throw no
        }
        return answer.toByteArray()
    }

    /** Lets go of the engine and its tiles (after a trip); the next route opens it again. */
    @Synchronized
    fun close() {
        if (engine != null) Log.i(TAG, "Closed")
        closeEngine()
    }

    private fun closeEngine() {
        runCatching { engine?.close() }
        engine = null
        openFor = null
    }

    /**
     * The library's defaults with our tiles and a small cache: Valhalla reads the tiles straight
     * from the mmapped tar, its cache only holds what it decoded (default 1 GB, far too much here).
     */
    private fun writeConfig(context: Context, tar: File): File {
        val config = JSONObject(ValhallaBridge.defaultConfig().use { it.readBytes().decodeToString() })
        val mjolnir = config.getJSONObject("mjolnir")
        mjolnir.put("tile_extract", tar.path)
        mjolnir.put("tile_dir", File(context.filesDir, "valhalla/tiles").path)
        mjolnir.put("traffic_extract", "")
        mjolnir.put("max_cache_size", CACHE_BYTES)
        // A point outside the package must be refused (so Automatic asks the server), not snapped
        // to the nearest road in the package: Valhalla looks up to 35 km away by default, which
        // turned Aachen into a 740 m trip along the border road.
        config.getJSONObject("loki").getJSONObject("service_defaults").put("search_cutoff", SEARCH_CUTOFF_M)
        val file = File(context.filesDir, "valhalla/valhalla.json")
        file.parentFile?.mkdirs()
        file.writeText(config.toString())
        return file
    }

    /** The error envelope ({"code": n, "message": "…"} and nothing else), or null for an answer. */
    private fun refusal(answer: String): Refused? {
        if (answer.length > 2_000 || !answer.trimStart().startsWith("{")) return null
        val json = runCatching { JSONObject(answer) }.getOrNull() ?: return null
        if (json.length() != 2 || !json.has("code") || !json.has("message")) return null
        return Refused(json.optInt("code"), json.optString("message"))
    }

    private const val TAG = "UnitValhalla"
    const val NO_PACKAGE = -100
    const val NO_ROAD_NEAR = 171
    private const val CACHE_BYTES = 48L * 1024 * 1024
    private const val SEARCH_CUTOFF_M = 2_000
}
