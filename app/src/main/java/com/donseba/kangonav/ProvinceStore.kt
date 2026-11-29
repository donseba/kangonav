package com.donseba.kangonav

import android.content.Context
import org.json.JSONObject

/**
 * Real provinces / regions per country, read from the bundled offline_provinces.json (generated
 * from Natural Earth admin-1). Feeds the Settings → Offline kaart tree so a big country can be
 * downloaded region by region. Small countries have no list (download the whole country instead).
 */
class ProvinceStore(context: Context) {

    private val byCountry: Map<String, List<OfflineArea>> = load(context)

    fun provinces(countryId: String): List<OfflineArea> = byCountry[countryId].orEmpty()

    private fun load(context: Context): Map<String, List<OfflineArea>> = runCatching {
        val json = context.assets.open("offline_provinces.json").bufferedReader().use { it.readText() }
        val root = JSONObject(json)
        val out = HashMap<String, List<OfflineArea>>()
        for (iso in root.keys()) {
            val arr = root.getJSONArray(iso)
            out[iso] = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                OfflineArea(
                    id = "p_${iso}_$i",
                    name = o.getString("n"),
                    west = o.getDouble("w"),
                    south = o.getDouble("s"),
                    east = o.getDouble("e"),
                    north = o.getDouble("n2"),
                )
            }
        }
        out
    }.getOrDefault(emptyMap())
}
