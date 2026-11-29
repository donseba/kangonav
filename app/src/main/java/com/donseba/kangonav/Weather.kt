package com.donseba.kangonav

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * The current weather for the top bar, from Open-Meteo (free, no account or key). Only fetched
 * while online, at most every [REFRESH_MS]; the location goes out rounded to about a kilometre.
 * Shown only while fresh, so an old reading disappears when the car stays offline.
 */
object Weather {
    data class Now(val tempC: Int, val code: Int, val day: Boolean, val at: Long)

    private const val TAG = "Weather"
    private const val REFRESH_MS = 30 * 60_000L
    private const val RETRY_MS = 2 * 60_000L
    private const val MAX_AGE_MS = 2 * 60 * 60_000L

    @Volatile
    var now: Now? = null
        private set

    private var fetching = false
    private var lastTry = 0L
    private val main = Handler(Looper.getMainLooper())

    val fresh: Now? get() = now?.takeIf { SystemClock.elapsedRealtime() - it.at < MAX_AGE_MS }

    /** Fetches when the reading is older than half an hour; [onDone] runs on the main thread. */
    fun refreshIfStale(lat: Double, lon: Double, onDone: () -> Unit) {
        val t = SystemClock.elapsedRealtime()
        val last = now
        if (fetching || (last != null && t - last.at < REFRESH_MS) || t - lastTry < RETRY_MS) return
        fetching = true
        lastTry = t
        Thread({
            val result = runCatching { fetch(lat, lon) }
                .onFailure { Log.i(TAG, "No weather: $it") }
                .getOrNull()
            main.post {
                fetching = false
                if (result != null) now = result
                onDone()
            }
        }, "weather").start()
    }

    private fun fetch(lat: Double, lon: Double): Now {
        val url = URL(
            String.format(
                Locale.US,
                "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code,is_day",
                lat,
                lon,
            ),
        )
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("User-Agent", "KangooLauncher")
        try {
            val current = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getJSONObject("current")
            return Now(
                tempC = Math.round(current.getDouble("temperature_2m")).toInt(),
                code = current.optInt("weather_code", 3),
                day = current.optInt("is_day", 1) == 1,
                at = SystemClock.elapsedRealtime(),
            )
        } finally {
            conn.disconnect()
        }
    }

    /** An icon for a WMO weather code (Open-Meteo's weather_code). */
    fun icon(code: Int, day: Boolean): Int = when (code) {
        0, 1 -> if (day) R.drawable.ic_weather_sun else R.drawable.ic_weather_moon
        2 -> R.drawable.ic_weather_partly
        45, 48 -> R.drawable.ic_weather_fog
        in 51..67, in 80..82 -> R.drawable.ic_weather_rain
        in 71..77, 85, 86 -> R.drawable.ic_weather_snow
        in 95..99 -> R.drawable.ic_weather_thunder
        else -> R.drawable.ic_weather_cloud
    }
}
