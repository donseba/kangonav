package com.donseba.kangonav

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences

data class LaunchableApp(val label: String, val packageName: String)

/** A starred radio station: its frequency in kHz (100700 = 100.7 MHz) and display name. */
data class RadioFavorite(val khz: Int, val name: String)

/** The launcher's settings, and finds and starts other apps. */
class Apps(private val context: Context) {
    private val prefs = context.getSharedPreferences("slots", Context.MODE_PRIVATE)
    private val pm = context.packageManager

    fun packageFor(slot: AppSlot): String? =
        prefs.getString(slot.name, null)?.takeIf(::isLaunchable)
            ?: slot.candidates.firstOrNull(::isLaunchable)

    /** Starts [packageName] full screen. */
    fun launch(packageName: String): Boolean {
        val intent = pm.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /**
     * The app on the Home map panel instead of the own navigation (Settings > Navigatie > Kaartvlak,
     * see MapAppPanel); null = the own navigation, also when the chosen app was uninstalled.
     */
    var mapApp: String?
        get() = prefs.getString(KEY_MAP_APP, null)?.takeIf(::isLaunchable)
        set(value) = prefs.edit().putString(KEY_MAP_APP, value).apply()

    /** The launcher answers the steering wheel's source button itself (Settings > Geluid, see SourceKey). */
    var sourceKey: Boolean
        get() = prefs.getBoolean(KEY_SOURCE_KEY, false)
        set(value) = prefs.edit().putBoolean(KEY_SOURCE_KEY, value).apply()

    /** The map engine behind the MapConnector: MapLibre (true) or Mapbox (Settings > Navigatie > Kaart). */
    var useMapLibre: Boolean
        get() = !Variant.MAPBOX || prefs.getBoolean(KEY_MAP_LIBRE, false) // kanGOnav: MapLibre only
        set(value) = prefs.edit().putBoolean(KEY_MAP_LIBRE, value).apply()

    /** Where the MapLibre map's PMTiles file is fetched from (see KaartFile). */
    var kaartSource: String
        get() = prefs.getString(KEY_KAART_SOURCE, null) ?: context.getString(R.string.kaart_source_default)
        set(value) = prefs.edit().putString(KEY_KAART_SOURCE, value.trim().ifEmpty { null }).apply()

    /** Where the MapLibre side works out routes: on the unit, the server, or automatic (ValhallaRouter). */
    var routeMode: ValhallaRouter.RouteMode
        get() = ValhallaRouter.RouteMode.of(prefs.getString(KEY_ROUTE_MODE, null))
        set(value) = prefs.edit().putString(KEY_ROUTE_MODE, value.key).apply()

    /** The server's list of areas (map + routes + search per area, see Gebieden). */
    var gebiedenSource: String
        get() = prefs.getString(KEY_GEBIEDEN_SOURCE, null) ?: context.getString(R.string.gebieden_source_default)
        set(value) = prefs.edit().putString(KEY_GEBIEDEN_SOURCE, value.trim().ifEmpty { null }).apply()

    /** Where the route package for Valhalla on the unit is fetched from (see RouteFile). */
    var routeFileSource: String
        get() = prefs.getString(KEY_ROUTE_FILE_SOURCE, null) ?: context.getString(R.string.route_file_source_default)
        set(value) = prefs.edit().putString(KEY_ROUTE_FILE_SOURCE, value.trim().ifEmpty { null }).apply()

    /** The Valhalla server the MapLibre side asks for routes (see ValhallaRouter). */
    var routeSource: String
        get() = prefs.getString(KEY_ROUTE_SOURCE, null) ?: context.getString(R.string.route_source_default)
        set(value) = prefs.edit().putString(KEY_ROUTE_SOURCE, value.trim().ifEmpty { null }).apply()

    /** This app's memory live in the top bar, for testing (Settings > Systeem, see AppMemory). */
    var showMemory: Boolean
        get() = prefs.getBoolean(KEY_SHOW_MEMORY, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_MEMORY, value).apply()

    /** The name under [packageName]'s icon, or the package name when it has none. */
    fun label(packageName: String): String =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }.getOrDefault(packageName)

    /** Every app with an icon, alphabetical, without this launcher itself. */
    fun launchable(): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { LaunchableApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * Light, dark, switching with the sun or the car's lights, or dark screens with the map following
     * the light ("Dag en nacht", the default since v0.20); kept across restarts.
     */
    var appearance: Appearance
        get() = prefs.getString(KEY_APPEARANCE, null)?.let { name -> Appearance.entries.firstOrNull { it.name == name } }
            ?: Appearance.MIXED
        set(value) = prefs.edit().putString(KEY_APPEARANCE, value.name).apply()

    /** Whether the nav rail is collapsed to icons only (new shell); kept across restarts. */
    var navCollapsed: Boolean
        get() = prefs.getBoolean(KEY_NAV_COLLAPSED, false)
        set(value) = prefs.edit().putBoolean(KEY_NAV_COLLAPSED, value).apply()

    /**
     * The theme in force, each with its light and dark side; kept across restarts. The others than
     * the standard one need a licence ([Licentie.allowsThemes]): without one this is the standard
     * theme, and the choice made comes back with a licence.
     */
    var theme: AppTheme
        get() = (prefs.getString(KEY_THEME, null)?.let { name -> AppTheme.entries.firstOrNull { it.name == name } } ?: AppTheme.STANDARD)
            .takeIf { it == AppTheme.STANDARD || Licentie.allowsThemes(context) } ?: AppTheme.STANDARD
        set(value) = prefs.edit().putString(KEY_THEME, value.name).apply()

    /**
     * The primary (accent) colour of the current [theme]; kept across restarts. Each theme keeps its
     * own choice, and has its own default until one is made.
     */
    var accent: Accent
        get() = prefs.getString(accentKey(theme), null)?.let { name -> Accent.entries.firstOrNull { it.name == name } }
            ?: theme.defaultAccent
        set(value) = prefs.edit().putString(accentKey(theme), value.name).apply()

    // The standard theme keeps the key it has always had.
    private fun accentKey(t: AppTheme) = if (t == AppTheme.STANDARD) KEY_ACCENT else KEY_ACCENT + "_" + t.name.lowercase()

    /** Starred radio stations, kept across restarts. Our own list — no hardware preset limit. */
    /** The radio's five preset buttons as the driver stored them (long-press); null = not set. */
    var radioPresets: List<RadioFavorite?>
        get() {
            val lines = prefs.getString(KEY_RADIO_PRESETS, null)?.split('\n') ?: return List(RADIO_PRESETS) { null }
            return (0 until RADIO_PRESETS).map { i ->
                lines.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { line ->
                    val parts = line.split('\t', limit = 2)
                    parts[0].toIntOrNull()?.let { RadioFavorite(it, parts.getOrElse(1) { "" }) }
                }
            }
        }
        set(value) = prefs.edit()
            .putString(KEY_RADIO_PRESETS, (0 until RADIO_PRESETS).joinToString("\n") { i -> value.getOrNull(i)?.let { "${it.khz}\t${it.name}" }.orEmpty() })
            .apply()

    fun setRadioPreset(index: Int, station: RadioFavorite) {
        radioPresets = radioPresets.toMutableList().also { it[index] = station }
    }

    var radioFavorites: List<RadioFavorite>
        get() = prefs.getString(KEY_RADIO_FAVORITES, "").orEmpty()
            .split('\n').filter { it.isNotBlank() }
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                parts.getOrNull(0)?.toIntOrNull()?.let { RadioFavorite(fromOldUnits(it), parts.getOrElse(1) { "" }) }
            }
        set(value) = prefs.edit()
            .putString(KEY_RADIO_FAVORITES, value.joinToString("\n") { "${it.khz}\t${it.name}" })
            .apply()

    /** Flat (no 3D buildings) map instead of the full 3D view; lighter on the 2GB unit. */
    var mapFlat: Boolean
        get() = prefs.getBoolean(KEY_MAP_FLAT, false)
        set(value) = prefs.edit().putBoolean(KEY_MAP_FLAT, value).apply()

    /** The street and posted limit on the map without a route too (the navigation engine runs along). */
    var roadInfo: Boolean
        get() = prefs.getBoolean(KEY_ROAD_INFO, true)
        set(value) = prefs.edit().putBoolean(KEY_ROAD_INFO, value).apply()

    /** Spoken turn-by-turn guidance on/off; kept across restarts. */
    var voiceGuidance: Boolean
        get() = prefs.getBoolean(KEY_VOICE, true)
        set(value) = prefs.edit().putBoolean(KEY_VOICE, value).apply()

    /** Chosen TextToSpeech voice name (null = engine default); kept across restarts. */
    /** The launcher's language (texts, navigation, voice); English unless chosen otherwise. */
    var language: AppLanguage
        get() = prefs.getString(KEY_LANGUAGE, null)?.let { name -> AppLanguage.entries.firstOrNull { it.name == name } }
            ?: AppLanguage.EN
        set(value) {
            // commit: the app restarts its screens right after a change.
            prefs.edit().putString(KEY_LANGUAGE, value.name).commit()
        }

    var voiceName: String?
        get() = prefs.getString(KEY_VOICE_NAME, null)
        set(value) = prefs.edit().putString(KEY_VOICE_NAME, value).apply()

    /** The navigation voice, in % of the media volume: 20..200 (above 100 it is boosted). */
    var navVoiceVolume: Int
        get() = prefs.getInt(KEY_NAV_VOLUME, 100)
        set(value) = prefs.edit().putInt(KEY_NAV_VOLUME, value).apply()

    /** How loud radio and USB music stay while the voice speaks, in % (0 = silent). */
    var navDuckLevel: Int
        get() = prefs.getInt(KEY_NAV_DUCK, 30)
        set(value) = prefs.edit().putInt(KEY_NAV_DUCK, value).apply()

    /** Ids of offline areas (whole country / province) fully downloaded; kept across restarts. */
    var offlineDone: Set<String>
        get() = prefs.getStringSet(KEY_OFFLINE_DONE, emptySet()).orEmpty()
        set(value) = prefs.edit().putStringSet(KEY_OFFLINE_DONE, value).apply()

    /** Look up missing album covers online (MusicBrainz, only on Wi-Fi without a data limit). */
    var musicOnlineCovers: Boolean
        get() = prefs.getBoolean(KEY_MUSIC_COVERS, true)
        set(value) = prefs.edit().putBoolean(KEY_MUSIC_COVERS, value).apply()

    /** Hide tracks that are not on a plugged-in stick, instead of listing them greyed. */
    var musicHideMissing: Boolean
        get() = prefs.getBoolean(KEY_MUSIC_HIDE_MISSING, false)
        set(value) = prefs.edit().putBoolean(KEY_MUSIC_HIDE_MISSING, value).apply()

    /** Home or work as set in Settings > Navigatie, or null when not set. */
    fun place(which: MyPlace): SavedPlace? = SavedPlace.decode(prefs.getString(placeKey(which), null))

    fun setPlace(which: MyPlace, place: SavedPlace?) =
        prefs.edit().putString(placeKey(which), place?.encode()).apply()

    private fun placeKey(which: MyPlace) = KEY_PLACE + which.name.lowercase()

    /**
     * Keeps the trip being driven (destination and the stops still ahead), so it can be offered again
     * when the launcher starts anew.
     */
    fun saveTrip(place: SavedPlace, stops: List<SavedPlace> = emptyList()) =
        prefs.edit()
            .putString(KEY_TRIP, place.encode())
            .putString(KEY_TRIP_STOPS, SavedPlace.encodeList(stops))
            .putLong(KEY_TRIP_AT, System.currentTimeMillis())
            .apply()

    fun clearTrip() = prefs.edit().remove(KEY_TRIP).remove(KEY_TRIP_STOPS).remove(KEY_TRIP_AT).apply()

    /** The stops still ahead on the trip to resume (see [tripToResume]). */
    fun tripStops(): List<SavedPlace> = SavedPlace.decodeList(prefs.getString(KEY_TRIP_STOPS, null))

    /** What routes avoid: Settings > Navigatie, or the switches in the route preview. */
    var routePrefs: RoutePrefs
        get() = RoutePrefs(
            avoidTolls = prefs.getBoolean(KEY_AVOID_TOLLS, false),
            avoidMotorways = prefs.getBoolean(KEY_AVOID_MOTORWAYS, false),
            avoidFerries = prefs.getBoolean(KEY_AVOID_FERRIES, false),
        )
        set(value) = prefs.edit()
            .putBoolean(KEY_AVOID_TOLLS, value.avoidTolls)
            .putBoolean(KEY_AVOID_MOTORWAYS, value.avoidMotorways)
            .putBoolean(KEY_AVOID_FERRIES, value.avoidFerries)
            .apply()

    /** Where the search index is downloaded from (index.json); Settings > Offline kaart. */
    var zoekSource: String
        get() = prefs.getString(KEY_ZOEK_SOURCE, null) ?: context.getString(R.string.zoek_source_default)
        set(value) = prefs.edit().putString(KEY_ZOEK_SOURCE, value.trim().ifEmpty { null }).apply()

    /** Destinations driven to lately, newest first (offered under the search bar). */
    val recentPlaces: List<SavedPlace>
        get() = SavedPlace.decodeList(prefs.getString(KEY_RECENT, null))

    /** Remembers [place] as the newest recent destination (one entry per spot). */
    fun addRecent(place: SavedPlace) {
        val list = listOf(place) + recentPlaces.filterNot { it.near(place) }
        prefs.edit().putString(KEY_RECENT, SavedPlace.encodeList(list.take(RECENT_MAX))).apply()
    }

    /** Destinations the driver starred, in the order they were added. */
    val favoritePlaces: List<SavedPlace>
        get() = SavedPlace.decodeList(prefs.getString(KEY_FAVORITES, null))

    fun isFavorite(place: SavedPlace): Boolean = favoritePlaces.any { it.near(place) }

    /** Stars [place], or takes the star away again. */
    fun toggleFavorite(place: SavedPlace) {
        val list = favoritePlaces
        val next = if (list.any { it.near(place) }) list.filterNot { it.near(place) } else (list + place).takeLast(FAVORITES_MAX)
        prefs.edit().putString(KEY_FAVORITES, SavedPlace.encodeList(next)).apply()
    }

    /** The trip to offer again: one begun in the last [TRIP_KEEP_MS], not stopped nor arrived. */
    fun tripToResume(): SavedPlace? {
        if (System.currentTimeMillis() - prefs.getLong(KEY_TRIP_AT, 0) > TRIP_KEEP_MS) return null
        return SavedPlace.decode(prefs.getString(KEY_TRIP, null))
    }

    /** Hears about setting changes (made in Settings, same process). Keep a reference: held weakly. */
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    fun isRadioFavorite(khz: Int): Boolean = radioFavorites.any { it.khz == khz }

    /** Favorites saved by v0.1 used 10 kHz units for FM (10070 = 100.7 MHz); the tuner uses kHz. */
    private fun fromOldUnits(khz: Int) = if (khz in 8_750..10_800) khz * 10 else khz

    /** Adds or removes a station from the favorites, keeping it across restarts. */
    fun toggleRadioFavorite(khz: Int, name: String) {
        val list = radioFavorites.toMutableList()
        val i = list.indexOfFirst { it.khz == khz }
        if (i >= 0) list.removeAt(i) else list.add(RadioFavorite(khz, name))
        radioFavorites = list
    }

    fun labelOf(packageName: String): String =
        try {
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (e: Exception) {
            packageName
        }

    private fun isLaunchable(packageName: String) = pm.getLaunchIntentForPackage(packageName) != null

    companion object {
        private const val KEY_APPEARANCE = "appearance"
        private const val KEY_NAV_COLLAPSED = "nav_collapsed"
        private const val KEY_ACCENT = "accent"
        private const val KEY_THEME = "theme"
        private const val KEY_RADIO_FAVORITES = "radio_favorites"
        private const val KEY_OFFLINE_DONE = "offline_done"
        private const val KEY_MAP_FLAT = "map_flat"
        private const val KEY_ROAD_INFO = "road_info"
        private const val KEY_VOICE = "voice_guidance"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_NAV_VOLUME = "nav_voice_volume"
        private const val KEY_NAV_DUCK = "nav_duck_level"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_PLACE = "place_"
        private const val KEY_TRIP = "trip"
        private const val KEY_TRIP_AT = "trip_at"
        private const val KEY_TRIP_STOPS = "trip_stops"
        private const val KEY_AVOID_TOLLS = "avoid_tolls"
        private const val KEY_AVOID_MOTORWAYS = "avoid_motorways"
        private const val KEY_AVOID_FERRIES = "avoid_ferries"
        private const val KEY_ZOEK_SOURCE = "zoek_source"
        private const val KEY_MAP_APP = "map_app"
        private const val KEY_SOURCE_KEY = "source_key"
        private const val KEY_SHOW_MEMORY = "show_memory"
        private const val KEY_MAP_LIBRE = "map_libre"
        private const val KEY_KAART_SOURCE = "kaart_source"
        private const val KEY_ROUTE_SOURCE = "route_source"
        private const val KEY_ROUTE_MODE = "route_mode"
        private const val KEY_ROUTE_FILE_SOURCE = "route_file_source"
        private const val KEY_GEBIEDEN_SOURCE = "gebieden_source"
        private const val KEY_RECENT = "recent_places"
        private const val KEY_FAVORITES = "favorite_places"
        private const val RECENT_MAX = 12
        private const val FAVORITES_MAX = 30
        private const val TRIP_KEEP_MS = 12 * 60 * 60 * 1000L
        private const val KEY_RADIO_PRESETS = "radio_presets"
        const val RADIO_PRESETS = 5
        const val KEY_MUSIC_COVERS = "music_online_covers"
        const val KEY_MUSIC_HIDE_MISSING = "music_hide_missing"
    }
}
