package com.donseba.kangonav

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Looks up a destination by name/address through the Mapbox Geocoding API — a plain HTTPS call with
 * the public token, deliberately instead of the Search SDK so navigation stays light on the 2GB
 * unit. Results are biased towards [near] (the current map position) and returned in Dutch.
 * It speaks the launcher's own types ([LatLon]); only the web service is Mapbox's, no SDK type.
 *
 * The callback runs on a background thread; the caller marshals back to the UI thread.
 */
object Geocoder {
    private const val TAG = "Geocoder"
    private val io = Executors.newSingleThreadExecutor()

    // Only Europe (west, south, east, north): a few letters typed would otherwise match streets in
    // Chile or the US before the town nearby.
    private const val EUROPE = "-25,34,45,72"

    data class Place(val name: String, val detail: String, val point: LatLon)

    fun search(token: String, query: String, near: LatLon?, onResult: (List<Place>) -> Unit) {
        val q = query.trim()
        if (q.length < 2) { onResult(emptyList()); return }
        io.execute {
            val places = runCatching { request(token, q, near) }.getOrElse {
                Log.w(TAG, "Geocoding failed: $it"); emptyList()
            }
            onResult(places)
        }
    }

    private fun request(token: String, query: String, near: LatLon?): List<Place> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val proximity = near?.let { "&proximity=${it.lon},${it.lat}" }.orEmpty()
        val url = "https://api.mapbox.com/geocoding/v5/mapbox.places/$encoded.json" +
            "?access_token=$token&autocomplete=true&limit=6&language=nl$proximity&bbox=$EUROPE"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
        }
        val body = try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<Place>(features.length())
        for (i in 0 until features.length()) {
            val f = features.getJSONObject(i)
            val center = f.optJSONArray("center") ?: continue
            if (center.length() < 2) continue
            val full = f.optString("place_name")
            val name = f.optString("text").ifEmpty { full.substringBefore(',') }
            val detail = full.removePrefix(name).removePrefix(", ").trim()
            out += Place(
                name = name.ifEmpty { full },
                detail = detail,
                point = LatLon(center.getDouble(1), center.getDouble(0)), // GeoJSON order: lon, lat
            )
        }
        return out
    }
}
