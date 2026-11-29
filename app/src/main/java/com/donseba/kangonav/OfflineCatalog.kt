package com.donseba.kangonav

import java.util.Locale

/**
 * A downloadable area (a whole country or a sub-region): an id + name + bounding box. Plain degrees,
 * no map provider's type: the Mapbox download makes its own shape from these (OfflineMaps).
 */
data class OfflineArea(
    val id: String,
    val name: String,
    val west: Double,
    val south: Double,
    val east: Double,
    val north: Double,
)

/**
 * The country / region tree for Settings → Offline kaart. A country can be downloaded whole, or
 * expanded into sub-regions so a big country (Spain, France, …) can be fetched in parts. The
 * sub-regions are a compass grid generated from the country's box — general, so any country works
 * without a hand-made region list.
 */
object OfflineCatalog {

    data class Country(
        val id: String,
        /** The Dutch name, kept as a fallback for [name]. */
        private val nlName: String,
        val west: Double,
        val south: Double,
        val east: Double,
        val north: Double,
    ) {
        /** The country's name in the launcher's language (Android's own country names). */
        val name: String
            get() = Locale("", id.uppercase(Locale.ROOT)).getDisplayCountry(Locale.getDefault()).ifBlank { nlName }

        fun whole(): OfflineArea = OfflineArea("c_$id", name, west, south, east, north)

        /** Rough size in square degrees — small countries skip the province list (download whole). */
        fun areaDeg(): Double = (east - west) * (north - south)
    }

    /** Roughly a country's box; a bit generous is fine (it just downloads a little extra). */
    private val all: List<Country> = listOf(
        Country("nl", "Nederland", 3.30, 50.70, 7.25, 53.60),
        Country("be", "België", 2.50, 49.45, 6.45, 51.55),
        Country("lu", "Luxemburg", 5.70, 49.40, 6.55, 50.20),
        Country("de", "Duitsland", 5.80, 47.20, 15.10, 55.10),
        Country("fr", "Frankrijk", -5.20, 41.30, 9.60, 51.10),
        Country("ch", "Zwitserland", 5.90, 45.80, 10.55, 47.85),
        Country("at", "Oostenrijk", 9.50, 46.30, 17.20, 49.05),
        Country("it", "Italië", 6.60, 36.60, 18.60, 47.10),
        Country("es", "Spanje", -9.40, 36.00, 3.40, 43.80),
        Country("pt", "Portugal", -9.60, 36.90, -6.15, 42.20),
        Country("gb", "Verenigd Koninkrijk", -8.60, 49.90, 1.80, 59.40),
        Country("ie", "Ierland", -10.60, 51.40, -5.90, 55.40),
        Country("dk", "Denemarken", 8.00, 54.50, 12.70, 57.80),
        Country("cz", "Tsjechië", 12.00, 48.50, 18.90, 51.10),
        Country("pl", "Polen", 14.10, 49.00, 24.20, 54.90),
        Country("si", "Slovenië", 13.30, 45.40, 16.60, 46.90),
        Country("hr", "Kroatië", 13.40, 42.30, 19.50, 46.60),
        Country("hu", "Hongarije", 16.10, 45.70, 22.90, 48.60),
        Country("se", "Zweden", 11.00, 55.30, 24.20, 69.10),
        Country("no", "Noorwegen", 4.50, 57.90, 31.10, 71.20),
        Country("gr", "Griekenland", 19.30, 34.80, 28.30, 41.80),
    )

    /** All countries, alphabetical in the launcher's language. */
    val countries: List<Country> get() = all.sortedBy { it.name.lowercase() }

    private const val CELL_DEGREES = 2.5
}
