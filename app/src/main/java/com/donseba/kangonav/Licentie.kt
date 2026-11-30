package com.donseba.kangonav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.LocalDate

/**
 * The kanGOnav licence: it unlocks the built-in map with offline navigation,
 * the area downloads, the route server and the themes besides the standard one. Without one, the
 * map panel holds an app of your choice.
 *
 * The customer types a short code (KGN-XXXX-XXXX-XXXX-XXXX); [activate] fetches the signed licence
 * for it from the server once, and from then on it is checked offline with the public key in
 * config.xml (ECDSA P-256). The code goes along with every download and
 * route request ([HEADER]); the server checks it too, so leaving out this check in the app gains
 * nothing. A licence past its end date ([State.EXPIRED]) keeps what is on the unit working; only
 * new downloads and the route server stop. A build may carry its own licence (assets/licentie.json:
 * the Savage version), used when none was entered.
 */
object Licentie {
    enum class State { NONE, VALID, EXPIRED }

    /** A licence whose signature checked out. [until] empty: no end date. */
    data class Info(val code: String, val name: String, val issued: String, val until: String)

    const val HEADER = "X-Kangonav-Licentie"
    private const val TAG = "Licentie"
    private const val PREFS = "licentie"
    private const val KEY = "json"
    private const val BUILT_IN = "licentie.json"
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var refreshed = false

    /** The licence in force: the one entered, else the build's own; null if neither checks out. */
    fun info(context: Context): Info? =
        stored(context)?.let { check(context, it) }
            ?: runCatching { context.assets.open(BUILT_IN).bufferedReader().use { it.readText() } }.getOrNull()?.let { check(context, it) }

    fun state(context: Context): State {
        val info = info(context) ?: return State.NONE
        return if (expired(info)) State.EXPIRED else State.VALID
    }

    /** The built-in map and navigation may be used: a licence, also an expired one (what is on the unit keeps working). */
    fun allowsMap(context: Context) = state(context) != State.NONE

    /** The themes besides the standard one (Outrun, Catppuccin, Gruvbox): a licence, also an expired one. */
    fun allowsThemes(context: Context) = state(context) != State.NONE

    /** Adds the licence code to a request to the server (downloads, routes). */
    fun sign(context: Context, connection: HttpURLConnection) {
        info(context)?.let { connection.setRequestProperty(HEADER, it.code) }
    }

    /**
     * Fetches the licence for [typed] from the server (next to the areas list, [Apps.gebiedenSource])
     * and keeps it once its signature checks out. [done] runs on the main thread.
     */
    fun activate(context: Context, typed: String, done: (Result<Info>) -> Unit) {
        val app = context.applicationContext
        Thread({
            val result = runCatching {
                val code = normalize(typed) ?: throw IOException(app.getString(R.string.licentie_onbekend))
                val json = fetch(app, code) ?: throw IOException(app.getString(R.string.licentie_onbekend))
                val info = check(app, json) ?: throw IOException(app.getString(R.string.licentie_ongeldig))
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
                Log.i(TAG, "Activated ${info.code} (${info.name}, until ${info.until.ifEmpty { "always" }})")
                info
            }
            main.post { done(result) }
        }, "licentie").start()
    }

    /**
     * Once per start, when there is a connection: asks the server for the entered licence again, so
     * an extension arrives by itself and a withdrawn one goes. No connection: nothing changes.
     */
    fun refresh(context: Context) {
        if (refreshed) return
        refreshed = true
        val app = context.applicationContext
        val stored = stored(app)?.let { check(app, it) } ?: return
        Thread({
            runCatching {
                val connection = (URL(URL(Apps(app).gebiedenSource), "/licentie/${stored.code}").openConnection() as HttpURLConnection)
                    .apply { connectTimeout = 8_000; readTimeout = 10_000 }
                try {
                    when (connection.responseCode) {
                        HttpURLConnection.HTTP_OK -> {
                            val json = connection.inputStream.bufferedReader().use { it.readText() }
                            if (check(app, json)?.code == stored.code) {
                                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
                            }
                        }
                        // Only the licence service's own "unknown" withdraws it, not any 404.
                        HttpURLConnection.HTTP_NOT_FOUND -> if (unknown(connection)) {
                            Log.i(TAG, "Licence ${stored.code} withdrawn")
                            forget(app)
                        }
                        else -> Unit
                    }
                } finally {
                    connection.disconnect()
                }
            }.onFailure { Log.i(TAG, "No licence refresh: ${it.message}") }
        }, "licentie-verversen").start()
    }

    /** Takes the entered licence off the unit (the build's own, if any, applies again). */
    fun forget(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    fun expired(info: Info): Boolean =
        info.until.isNotEmpty() && runCatching { LocalDate.now().isAfter(LocalDate.parse(info.until)) }.getOrDefault(true)

    /** What someone typed as the code's own form (capitals, O→0, I/L→1, dashes), or null. */
    fun normalize(typed: String): String? {
        var s = typed.trim().uppercase().replace(" ", "").replace("-", "").removePrefix("KGN")
        s = s.replace('O', '0').replace('I', '1').replace('L', '1')
        if (s.length != 16 || s.any { it !in ALPHABET }) return null
        return "KGN-" + s.chunked(4).joinToString("-")
    }

    /** The licence service's answer for a code it doesn't have. */
    private fun unknown(connection: HttpURLConnection) =
        connection.getHeaderField("X-Kangonav-Licentie-Status") == "onbekend"

    private fun stored(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)

    private fun fetch(context: Context, code: String): String? {
        val connection = (URL(URL(Apps(context).gebiedenSource), "/licentie/$code").openConnection() as HttpURLConnection)
            .apply { connectTimeout = 10_000; readTimeout = 15_000 }
        try {
            return when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use { it.readText() }
                HttpURLConnection.HTTP_NOT_FOUND -> if (unknown(connection)) null else throw IOException("HTTP 404")
                else -> throw IOException("HTTP ${connection.responseCode}")
            }
        } finally {
            connection.disconnect()
        }
    }

    // The last licence checked, so the signature is checked once, not on every request.
    @Volatile
    private var last: Pair<String, Info?>? = null

    /** The licence in [json] if its signature checks out against the public key in config.xml. */
    private fun check(context: Context, json: String): Info? {
        last?.let { (seen, info) -> if (seen == json) return info }
        return verify(context, json).also { last = json to it }
    }

    private fun verify(context: Context, json: String): Info? = runCatching {
        val o = JSONObject(json)
        val info = Info(o.getString("code"), o.getString("naam"), o.getString("uitgegeven"), o.optString("tot"))
        val message = "kangonav-licentie-1\n${info.code}\n${info.name}\n${info.issued}\n${info.until}"
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(context.getString(R.string.licentie_publiek), Base64.DEFAULT)),
        )
        val verifier = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(key)
            update(message.toByteArray(Charsets.UTF_8))
        }
        info.takeIf { verifier.verify(Base64.decode(o.getString("sig"), Base64.DEFAULT)) && normalize(it.code) == it.code }
    }.getOrNull()
}
