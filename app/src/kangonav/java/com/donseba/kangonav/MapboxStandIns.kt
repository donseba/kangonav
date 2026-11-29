package com.donseba.kangonav

import android.widget.FrameLayout
import androidx.activity.ComponentActivity

// kanGOnav has no Mapbox. The shared code still names these three from
// the Savage launcher; here they are empty stand-ins with the same shape, so the shared code needs
// no "if Mapbox" everywhere. None of them is reached: the Mapbox engine and Settings > Offline kaart
// are hidden when Variant.MAPBOX is false.

/** No Mapbox map in kanGOnav: the map is always MapLibre (ShellActivity.wantsMapLibre). */
object MapboxConnector {
    fun create(activity: ComponentActivity, host: FrameLayout, light: String, flat: Boolean): MapConnector =
        error("kanGOnav has no Mapbox map")
}

/** No Mapbox offline search: the own search index (OsmIndex) answers instead. */
class OfflineSearch {
    fun search(query: String, near: LatLon?, onResult: (List<Geocoder.Place>) -> Unit) = onResult(emptyList())
}

/** No Mapbox offline areas: kanGOnav has its own areas (Gebieden). */
object OfflineDownloader {
    enum class Status { QUEUED, RUNNING, DONE, FAILED }

    data class Progress(val areaId: String, val label: String, val percent: Int, val status: Status)

    var progress: Progress? = null
    var onUpdate: ((Progress) -> Unit)? = null
    val busy: Boolean get() = false

    fun attachRouting(owner: ComponentActivity) = Unit
    fun isQueued(areaId: String): Boolean = false
    fun start(area: OfflineArea, maxZoom: Int, label: String): Boolean = false
    fun cellIds(area: OfflineArea, maxZoom: Int): List<String> = emptyList()
    fun regionIds(onResult: (Set<String>) -> Unit) = onResult(emptySet())
    fun delete(area: OfflineArea) = Unit
}
