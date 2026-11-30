package com.donseba.kangonav

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val EXTRA_OFFLINE = "open_offline"

/** The settings, opened on the offline maps (from the map import's notification). */
fun offlineMapsSettings(context: Context): Intent =
    Intent(context, SettingsActivity::class.java).putExtra(EXTRA_OFFLINE, true)

private const val EXTRA_NAVIGATION = "open_navigation"

/** Settings on the Navigatie tab (the areas, see GebiedDownloadService). */
fun navigationSettings(context: Context): Intent =
    Intent(context, SettingsActivity::class.java).putExtra(EXTRA_NAVIGATION, true)

/**
 * The settings: which app sits behind each button (the map included), light or dark, a check for
 * spyware, and what the unit really is and whether the launcher has what it needs.
 */
class SettingsActivity : androidx.activity.ComponentActivity() {
    private enum class Tab(val viewId: Int) {
        GENERAL(R.id.tabGeneral),
        SOUND(R.id.tabSound),
        NAVIGATION(R.id.tabNavigation),
        MUSIC(R.id.tabMusic),
        OFFLINE(R.id.tabOffline),
        APPS(R.id.tabApps),
        SECURITY(R.id.tabSecurity),
        INSPECT(R.id.tabInspect),
        CLEANUP(R.id.tabCleanup),
        SYSTEM(R.id.tabSystem),
    }

    private lateinit var apps: Apps
    private lateinit var security: SecurityCheck
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private var night = false
    private var tab = Tab.GENERAL
    private var voice: VoiceGuidance? = null

    private var scan: ScanResult? = null
    private var scanning = false
    private var showAll = false
    private var report: String? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        night = DayNight.wantsNight(Apps(newBase).appearance)
        applyOverrideConfiguration(DayNight.configuration(newBase, night))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apps = Apps(this)
        setTheme(apps.accent.themeRes)
        setContentView(R.layout.activity_settings)
        security = SecurityCheck(this)
        content = findViewById(R.id.content)
        scroll = findViewById(R.id.scroll)
        if (intent.getBooleanExtra(EXTRA_OFFLINE, false)) tab = Tab.OFFLINE
        if (intent.getBooleanExtra(EXTRA_NAVIGATION, false)) tab = Tab.NAVIGATION
        savedInstanceState?.let { state ->
            tab = Tab.entries.firstOrNull { it.name == state.getString(KEY_TAB) } ?: tab
            showAll = state.getBoolean(KEY_SHOW_ALL)
        }
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        Tab.entries.forEach { t -> findViewById<View>(t.viewId).setOnClickListener { open(t) } }
        // Offline kaart is Mapbox's offline areas: kanGOnav has its own areas (Navigatie > Kaart).
        if (!Variant.MAPBOX) findViewById<View>(Tab.OFFLINE.viewId).visibility = View.GONE
        findViewById<View>(R.id.brandLink).setOnClickListener { openSite() }
        // An offline download started here includes the routing tiles too (Mapbox layer).
        OfflineDownloader.attachRouting(this)
    }

    override fun onDestroy() {
        voice?.shutdown()
        SourceKey.onSeen = null
        KaartFile.onUpdate = null
        RouteFile.onUpdate = null
        Gebieden.onUpdate = null
        super.onDestroy()
    }

    override fun onStop() {
        started = false
        content.removeCallbacks(usbPoll)
        super.onStop()
    }

    // Again on every return: a permission or an app may have been switched in Android's settings.
    override fun onStart() {
        super.onStart()
        started = true
        if (tab == Tab.SECURITY && scan != null) startScan()
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TAB, tab.name)
        outState.putBoolean(KEY_SHOW_ALL, showAll)
    }

    private fun open(next: Tab) {
        if (next == tab) return
        tab = next
        render()
        scroll.scrollTo(0, 0)
    }

    private fun render() {
        Tab.entries.forEach { findViewById<View>(it.viewId).isSelected = it == tab }
        clear()
        when (tab) {
            Tab.GENERAL -> renderGeneral()
            Tab.SOUND -> renderSound()
            Tab.NAVIGATION -> renderNavigation()
            Tab.MUSIC -> renderMusic()
            Tab.APPS -> renderApps()
            Tab.SECURITY -> renderSecurity()
            Tab.INSPECT -> renderInspect()
            Tab.CLEANUP -> renderCleanup()
            Tab.OFFLINE -> renderOffline()
            Tab.SYSTEM -> renderSystem()
        }
    }

    // --- Offline kaart ---

    private val provinceStore by lazy { ProvinceStore(this) }
    private val expandedCountries = mutableSetOf<String>()
    // The TileStore is the source of truth for what is downloaded; the download itself runs in the
    // process-wide OfflineDownloader, so it survives this screen being closed.
    private val storedRegionIds = mutableSetOf<String>()
    private val rowSummaries = HashMap<String, TextView>()

    private val provinceZoom = 14
    private val countryZoom = 11
    private val minAreaForProvinces = 6.0

    private fun renderOffline() {
        OfflineDownloader.onUpdate = { p -> runOnUiThread { onDownloadUpdate(p) } }
        buildOfflineTree()
        OfflineDownloader.regionIds { ids ->
            runOnUiThread { storedRegionIds.clear(); storedRegionIds.addAll(ids); buildOfflineTree() }
        }
    }

    private fun onDownloadUpdate(p: OfflineDownloader.Progress) {
        when (p.status) {
            OfflineDownloader.Status.QUEUED ->
                rowSummaries[p.areaId]?.text = getString(R.string.offline_queued)
            OfflineDownloader.Status.RUNNING ->
                rowSummaries[p.areaId]?.text = getString(R.string.offline_progress, p.percent)
            OfflineDownloader.Status.FAILED ->
                rowSummaries[p.areaId]?.text = getString(R.string.offline_failed)
            OfflineDownloader.Status.DONE ->
                OfflineDownloader.regionIds { ids ->
                    runOnUiThread {
                        storedRegionIds.clear()
                        storedRegionIds.addAll(ids)
                        // A new map area brings its search index along, like the map itself.
                        zoekMissing()?.let { (manifest, missing) -> ZoekDownloads.start(this, apps.zoekSource, manifest, missing) }
                        buildOfflineTree()
                    }
                }
        }
    }

    /** A tree: tap a country to expand it, then download the whole country or a province. */
    private fun buildOfflineTree() {
        clear()
        rowSummaries.clear()
        section(R.string.offline_usb_title)
        usbRow()
        section(R.string.zoek_title)
        zoekRows()
        section(R.string.offline_title)
        note(getString(R.string.offline_note))
        OfflineCatalog.countries.forEach { country ->
            countryRow(country)
            if (country.id in expandedCountries) {
                // A small country (no province list, e.g. Luxembourg) comes whole at street detail.
                val wholeZoom = if (country.areaDeg() >= minAreaForProvinces) countryZoom else provinceZoom
                areaRow(country.whole(), wholeZoom, getString(R.string.offline_whole, country.name))
                if (country.areaDeg() >= minAreaForProvinces) {
                    provinceStore.provinces(country.id).forEach { p -> areaRow(p, provinceZoom, p.name) }
                }
            }
        }
    }

    // --- Offline kaart: the search index, downloaded per region (see ZoekDownloads) ---

    private var zoekManifest: ZoekDownloads.Manifest? = null
    private var zoekError: String? = null
    private var zoekChecked = false
    private var zoekSummary: TextView? = null

    private fun zoekRows() {
        val view = layoutInflater.inflate(R.layout.item_setting, content, false)
        view.findViewById<TextView>(R.id.title).setText(R.string.zoek_download)
        zoekSummary = view.findViewById<TextView>(R.id.summary).apply {
            visibility = View.VISIBLE
            text = zoekText()
        }
        view.setOnClickListener { onZoekTap() }
        add(view)
        val (count, bytes) = ZoekDownloads.onUnit(this)
        note(if (count == 0) getString(R.string.zoek_none_on_unit) else getString(R.string.zoek_on_unit, count, size(bytes)))
        row(getString(R.string.zoek_source), apps.zoekSource) { editZoekSource() }
        var wasRunning = ZoekDownloads.status.running
        ZoekDownloads.onUpdate = { status ->
            zoekSummary?.text = zoekText()
            if (wasRunning && !status.running && tab == Tab.OFFLINE) buildOfflineTree() // the files on the unit changed
            wasRunning = status.running
        }
        if (!zoekChecked) checkZoek()
    }

    /** Fetch the source's index.json (off the UI thread), then show what is missing. */
    private fun checkZoek() {
        zoekChecked = false
        zoekSummary?.text = zoekText()
        val source = apps.zoekSource
        Thread({
            val result = runCatching { ZoekDownloads.manifest(source) }
            runOnUiThread {
                zoekManifest = result.getOrNull()
                zoekError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                zoekChecked = true
                zoekSummary?.text = zoekText()
            }
        }, "zoek-manifest").start()
    }

    /** The map areas on the unit, as country code + box (from the downloaded cells' ids). */
    private fun mapAreas(): List<Pair<String, OfflineArea>> =
        storedRegionIds.map { it.substringBefore("__") }.distinct().mapNotNull { id ->
            when {
                id.startsWith("c_") -> OfflineCatalog.countries.firstOrNull { "c_${it.id}" == id }?.let { it.id to it.whole() }
                id.startsWith("p_") -> {
                    val country = id.removePrefix("p_").substringBefore('_')
                    id.substringAfterLast('_').toIntOrNull()?.let { provinceStore.provinces(country).getOrNull(it) }?.let { country to it }
                }
                else -> null
            }
        }

    /** The index files the map areas still need, with the manifest they come from; null when none (or unknown). */
    private fun zoekMissing(): Pair<ZoekDownloads.Manifest, List<ZoekDownloads.Entry>>? {
        val manifest = zoekManifest ?: return null
        if (ZoekDownloads.status.running) return null
        val missing = ZoekDownloads.missing(this, ZoekDownloads.wanted(manifest, mapAreas()))
        return if (missing.isEmpty()) null else manifest to missing
    }

    private fun zoekText(): String {
        val status = ZoekDownloads.status
        if (status.running) return getString(R.string.zoek_progress, status.done + 1, status.total, status.current.orEmpty(), status.percent)
        status.error?.let { return getString(R.string.zoek_failed, it) }
        if (!zoekChecked) return getString(R.string.zoek_checking)
        zoekError?.let { return getString(R.string.zoek_unreachable, it) }
        val manifest = zoekManifest ?: return getString(R.string.zoek_checking)
        val areas = mapAreas()
        if (areas.isEmpty()) return getString(R.string.zoek_no_maps)
        val wanted = ZoekDownloads.wanted(manifest, areas)
        if (wanted.isEmpty()) return getString(R.string.zoek_not_offered)
        val missing = ZoekDownloads.missing(this, wanted)
        return if (missing.isEmpty()) {
            getString(R.string.zoek_complete, wanted.size)
        } else {
            getString(R.string.zoek_needed, missing.size, wanted.size, size(missing.sumOf { it.bytes }))
        }
    }

    /** Download what's missing; with nothing missing (or the source not read yet), look again. */
    private fun onZoekTap() {
        if (ZoekDownloads.status.running) return
        val (manifest, missing) = zoekMissing() ?: return checkZoek()
        ZoekDownloads.start(this, apps.zoekSource, manifest, missing)
        zoekSummary?.text = zoekText()
    }

    private fun editZoekSource() {
        val field = EditText(this).apply {
            setText(apps.zoekSource)
            hint = getString(R.string.zoek_source_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.zoek_source_title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                apps.zoekSource = field.text.toString()
                zoekManifest = null
                zoekError = null
                zoekChecked = false
                buildOfflineTree()
            }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    /** Mapbox's own map settings: 3D buildings and the street + speed limit without a route. */
    private fun mapboxRows() {
        val flat = apps.mapFlat
        row(
            getString(R.string.map_3d_toggle),
            getString(if (flat) R.string.map_flat_summary else R.string.map_3d_summary),
            if (flat) Badge(getString(R.string.badge_flat), R.color.text_secondary) else Badge(getString(R.string.badge_3d), R.color.ok),
        ) { apps.mapFlat = !flat; render() }
        note(getString(R.string.map_3d_hint))
        val roadOn = apps.roadInfo
        row(
            getString(R.string.road_info_toggle),
            getString(if (roadOn) R.string.road_info_on else R.string.road_info_off),
            if (roadOn) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) { apps.roadInfo = !roadOn; render() }
    }

    // --- Kaartmotor: Mapbox, or MapLibre on a PMTiles file (MapLibreConnector, KaartFile) ---

    private fun mapEngineRows() {
        val libre = apps.useMapLibre
        val licence = Licentie.state(this)
        // The choice between Mapbox and MapLibre: the Savage launcher only (kanGOnav: MapLibre).
        if (Variant.MAPBOX) row(
            getString(R.string.map_engine),
            when {
                libre && licence == Licentie.State.NONE -> getString(R.string.licentie_nodig)
                libre -> getString(R.string.map_engine_maplibre_summary)
                else -> getString(R.string.map_engine_mapbox_summary)
            },
            Badge(getString(if (libre) R.string.map_engine_maplibre else R.string.map_engine_mapbox), R.color.ok),
        ) {
            // The built-in MapLibre map (kanGOnav) needs a licence: ask for the code first.
            if (!libre && licence == Licentie.State.NONE) return@row licenceDialog(getString(R.string.licentie_nodig)) { apps.useMapLibre = true }
            apps.useMapLibre = !libre
            render()
        }
        licenceRow()
        if (!libre || licence == Licentie.State.NONE) return
        areaRows()
        KaartFile.onUpdate = { content.post { if (!isDestroyed && tab == Tab.NAVIGATION) render() } }
        val status = KaartFile.status
        val file = KaartFile.current(this)
        val summary = when {
            status.running -> getString(R.string.map_file_busy, status.doneMb, status.totalMb)
            status.error != null -> getString(R.string.map_file_failed, status.error)
            file != null -> getString(R.string.map_file_have, file.name, file.length() / (1024 * 1024))
            else -> getString(R.string.map_file_none)
        }
        row(
            getString(R.string.map_file),
            summary,
            when {
                status.running -> Badge("…", R.color.text_secondary)
                file != null -> Badge(getString(R.string.map_file_again), R.color.text_secondary)
                else -> Badge(getString(R.string.map_file_fetch), R.color.ok)
            },
        ) { if (!status.running) { KaartFile.fetch(this, apps.kaartSource); render() } }
        row(getString(R.string.map_file_source), apps.kaartSource, null) {
            editSource(R.string.map_file_source, R.string.map_file_source_hint, apps.kaartSource) { apps.kaartSource = it }
        }
        routeRows()
        note(getString(R.string.map_engine_hint))
    }

    // --- Licentie: the built-in map, areas and route server (Licentie) ---

    private fun licenceRow() {
        val info = Licentie.info(this)
        val (summary, badge) = when (Licentie.state(this)) {
            Licentie.State.NONE -> getString(R.string.licentie_geen) + "\n" + getString(R.string.licentie_waar) to
                Badge(getString(R.string.licentie_invoeren), R.color.ok)
            Licentie.State.VALID -> (
                if (info!!.until.isEmpty()) getString(R.string.licentie_altijd, info.name)
                else getString(R.string.licentie_geldig, info.name, info.until)
                ) to Badge(getString(R.string.licentie_actief), R.color.ok)
            Licentie.State.EXPIRED -> getString(R.string.licentie_verlopen, info!!.name, info.until) + "\n" + getString(R.string.licentie_waar) to
                Badge(getString(R.string.licentie_verlengen), R.color.risk_high)
        }
        row(getString(R.string.licentie), summary, badge) { licenceDialog() }
    }

    /**
     * Asks for a licence code and activates it. [needed]: what asks for the licence, shown first;
     * [then]: what to do once it works (the built-in map, a theme).
     */
    private fun licenceDialog(needed: String? = null, then: () -> Unit = {}) {
        val field = EditText(this).apply {
            hint = "KGN-XXXX-XXXX-XXXX-XXXX"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        val message = (needed?.let { it + "\n\n" } ?: "") + getString(R.string.licentie_uitleg) +
            "\n\n" + getString(R.string.licentie_waar)
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.licentie_titel)
            .setMessage(message)
            .setView(box)
            .setPositiveButton(R.string.licentie_activeer) { _, _ ->
                Licentie.activate(this, field.text.toString()) { result ->
                    if (isDestroyed) return@activate
                    result.onSuccess { info ->
                        Toast.makeText(this, getString(R.string.licentie_klaar, info.name), Toast.LENGTH_LONG).show()
                        then()
                    }.onFailure {
                        Toast.makeText(this, getString(R.string.licentie_fout, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show()
                    }
                    render()
                }
            }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    // --- Gebieden: per area a map, routes and search index, from the server (Gebieden) ---

    private var areaList: List<Gebieden.Gebied>? = null
    private var areaError: String? = null
    private var areaChecked = false
    private var areaLoading = false
    private var areaShown: Gebieden.Status? = null

    /** The areas on offer and on the unit: tap to fetch, update or take off the unit. */
    private fun areaRows() {
        Gebieden.onUpdate = { status ->
            // Downloads report every few MB: only redraw when what is shown changes.
            if (!isDestroyed && tab == Tab.NAVIGATION && status != areaShown) render()
        }
        val status = Gebieden.status
        areaShown = status
        val installed = Gebieden.installed(this)
        // Fetching needs a valid licence; an expired one keeps what is on the unit.
        val licensed = Licentie.state(this) == Licentie.State.VALID
        val list = areaList
        val onUnit = installed.sumOf { (it.kaart?.length() ?: 0) + (it.routes?.length() ?: 0) }
        val summary = when {
            !areaChecked -> getString(R.string.gebieden_checking)
            list == null -> getString(R.string.gebieden_unreachable, areaError ?: "?")
            list.isEmpty() -> getString(R.string.gebieden_empty)
            else -> getString(R.string.gebieden_summary, installed.size, Gebieden.size(this, onUnit))
        } + (status.error?.let { "\n" + getString(R.string.gebieden_failed, it) } ?: "")
        row(getString(R.string.gebieden), summary, null) { checkAreas() }
        // Those in the list, and those on the unit that the list no longer has.
        val offered = list.orEmpty()
        val shown = offered + installed.map { it.gebied }.filter { g -> offered.none { it.id == g.id } }
        shown.forEach { g ->
            val on = installed.any { it.gebied.id == g.id }
            val busy = status.running && status.current == g.name
            val queued = !busy && Gebieden.isQueued(g)
            val newer = on && offered.any { it.id == g.id } && Gebieden.isOutdated(this, offered.first { it.id == g.id })
            val parts = listOfNotNull(
                g.kaart?.let { getString(R.string.gebied_map, Gebieden.size(this, it.bytes)) },
                g.routes?.let { getString(R.string.gebied_routes, Gebieden.size(this, it.bytes)) },
                g.made.takeIf { it.isNotEmpty() },
            )
            val text = when {
                busy -> getString(R.string.gebied_busy, status.percent)
                queued -> getString(R.string.gebied_queued)
                else -> parts.joinToString(" · ")
            }
            val badge = when {
                busy || queued -> Badge("…", R.color.text_secondary)
                (newer || !on) && !licensed -> Badge(getString(R.string.licentie_badge_nodig), R.color.text_secondary)
                newer -> Badge(getString(R.string.gebied_update), R.color.ok)
                on -> Badge(getString(R.string.gebied_on_unit), R.color.text_secondary)
                else -> Badge(getString(R.string.map_file_fetch), R.color.ok)
            }
            row(g.name, text, badge) {
                when {
                    busy || queued -> Unit
                    (newer || !on) && !licensed -> licenceDialog()
                    newer || !on -> {
                        Gebieden.start(this, apps.gebiedenSource, offered.firstOrNull { it.id == g.id } ?: g)
                        render()
                    }
                    else -> confirmRemoveArea(g)
                }
            }
        }
        row(getString(R.string.gebieden_source), apps.gebiedenSource, null) {
            editSource(R.string.gebieden_source, R.string.gebieden_source_hint, apps.gebiedenSource) {
                apps.gebiedenSource = it
                areaChecked = false
                areaList = null
            }
        }
        note(getString(R.string.gebieden_hint))
        if (!areaChecked && !areaLoading) checkAreas()
    }

    /** Fetch the list of areas (off the UI thread), then show it. */
    private fun checkAreas() {
        if (areaLoading) return
        areaLoading = true
        val source = apps.gebiedenSource
        Thread({
            val result = runCatching { Gebieden.list(source) }
            runOnUiThread {
                areaLoading = false
                areaChecked = true
                areaList = result.getOrNull()
                areaError = result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                if (!isDestroyed && tab == Tab.NAVIGATION) render()
            }
        }, "gebieden-lijst").start()
    }

    private fun confirmRemoveArea(g: Gebieden.Gebied) {
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(getString(R.string.gebied_remove_title, g.name))
            .setMessage(getString(R.string.gebied_remove_message, Gebieden.size(this, g.bytes)))
            .setPositiveButton(R.string.gebied_remove) { _, _ ->
                Gebieden.remove(this, g.id)
                render()
            }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    /** Where routes come from: Valhalla on the unit (its route package) and/or the route server. */
    private fun routeRows() {
        val mode = apps.routeMode
        val (label, summary) = when (mode) {
            ValhallaRouter.RouteMode.AUTO -> R.string.route_mode_auto to R.string.route_mode_auto_summary
            ValhallaRouter.RouteMode.UNIT -> R.string.route_mode_unit to R.string.route_mode_unit_summary
            ValhallaRouter.RouteMode.SERVER -> R.string.route_mode_server to R.string.route_mode_server_summary
        }
        row(getString(R.string.route_mode), getString(summary), Badge(getString(label), R.color.ok)) {
            val all = ValhallaRouter.RouteMode.entries
            apps.routeMode = all[(all.indexOf(mode) + 1) % all.size]
            render()
        }
        if (mode != ValhallaRouter.RouteMode.SERVER) {
            RouteFile.onUpdate = { content.post { if (!isDestroyed && tab == Tab.NAVIGATION) render() } }
            val status = RouteFile.status
            val file = RouteFile.current(this)
            val text = when {
                status.running -> getString(R.string.map_file_busy, status.doneMb, status.totalMb)
                status.error != null -> getString(R.string.map_file_failed, status.error)
                file != null -> getString(R.string.map_file_have, file.name, file.length() / (1024 * 1024))
                else -> getString(R.string.route_file_none)
            }
            row(
                getString(R.string.route_file),
                text,
                when {
                    status.running -> Badge("…", R.color.text_secondary)
                    file != null -> Badge(getString(R.string.map_file_again), R.color.text_secondary)
                    else -> Badge(getString(R.string.map_file_fetch), R.color.ok)
                },
            ) { if (!status.running) { RouteFile.fetch(this, apps.routeFileSource); render() } }
            row(getString(R.string.route_file_source), apps.routeFileSource, null) {
                editSource(R.string.route_file_source, R.string.route_file_source_hint, apps.routeFileSource) { apps.routeFileSource = it }
            }
        }
        if (mode != ValhallaRouter.RouteMode.UNIT) {
            row(getString(R.string.map_route_source), apps.routeSource, null) {
                editSource(R.string.map_route_source, R.string.map_route_source_hint, apps.routeSource) { apps.routeSource = it }
            }
        }
    }

    /** An address to type (the map file, the route server), saved with [save]. */
    private fun editSource(title: Int, hintRes: Int, current: String, save: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(current)
            hint = getString(hintRes)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
        }
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                save(field.text.toString())
                render()
            }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    // --- Offline kaart: import from a USB stick (see MapImport) ---

    private var usbSource: MapImport.Source? = null
    private var usbSearched = false
    private var usbSummary: TextView? = null
    private var usbStatus: MapImport.Status = MapImport.Status.Idle
    private var usbDoneAsked = false

    // Between onStart and onStop (the lifecycle only reports STARTED after onStart has run).
    private var started = false

    // The copy runs in its own process (MapImportService): look every second how far it is.
    private val usbPoll = Runnable { refreshUsb() }

    private fun usbRow() {
        val view = layoutInflater.inflate(R.layout.item_setting, content, false)
        view.findViewById<TextView>(R.id.title).setText(R.string.offline_usb_import)
        usbSummary = view.findViewById<TextView>(R.id.summary).apply {
            visibility = View.VISIBLE
            text = usbText()
        }
        view.setOnClickListener { onUsbTap() }
        add(view)
        if (!usbSearched) findUsb()
        refreshUsb()
    }

    private fun usbText(): String = MapImport.describe(this, usbStatus) ?: when {
        !usbSearched -> getString(R.string.offline_usb_searching)
        else -> usbSource?.let { getString(R.string.offline_usb_found, size(it.bytes), it.made ?: "?") }
            ?: getString(R.string.offline_usb_none)
    }

    /**
     * Shows where the import stands, and keeps looking while it copies. A copy that finished while
     * the page was closed asks for the restart as soon as the page is back.
     */
    private fun refreshUsb() {
        content.removeCallbacks(usbPoll)
        val summary = usbSummary ?: return
        if (tab != Tab.OFFLINE || summary.parent == null || !started) return
        usbStatus = MapImport.status(this)
        summary.text = usbText()
        when (usbStatus) {
            is MapImport.Status.Copying -> content.postDelayed(usbPoll, USB_POLL_MS)
            MapImport.Status.Done -> if (!usbDoneAsked) {
                usbDoneAsked = true
                askRestart()
            }
            else -> {}
        }
    }

    /** Look for a KangooKaart folder on the plugged-in sticks (walks the stick: off the UI thread). */
    private fun findUsb() {
        usbSearched = false
        usbSummary?.text = usbText()
        Thread({
            val found = runCatching { MapImport.find() }.getOrNull()
            runOnUiThread {
                usbSource = found
                usbSearched = true
                usbSummary?.text = usbText()
            }
        }, "map-usb-find").start()
    }

    private fun onUsbTap() {
        when (MapImport.status(this)) {
            is MapImport.Status.Copying -> return
            MapImport.Status.Done -> return askRestart()
            else -> {}
        }
        if (!usbSearched) return
        val source = usbSource ?: return findUsb() // nothing yet: look again (stick just plugged in)
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.offline_usb_confirm_title)
            .setMessage(getString(R.string.offline_usb_confirm, size(source.bytes)))
            .setPositiveButton(R.string.offline_usb_go) { _, _ -> startImport(source) }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    private fun startImport(source: MapImport.Source) {
        MapImport.start(this, source)
        usbDoneAsked = false
        refreshUsb()
    }

    /** The maps are copied: restart now to load them, or later (they go in at the next start). */
    private fun askRestart() {
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.offline_usb_done_title)
            .setMessage(R.string.offline_usb_done)
            .setPositiveButton(R.string.offline_usb_restart) { _, _ -> MapImport.restart(this) }
            .setNegativeButton(R.string.offline_usb_later, null)
            .show()
    }

    private fun countryRow(country: OfflineCatalog.Country) {
        val view = layoutInflater.inflate(R.layout.item_setting, content, false)
        view.findViewById<TextView>(R.id.title).text = country.name
        val open = country.id in expandedCountries
        val hasDownload = storedRegionIds.any {
            it.startsWith("c_${country.id}__") || it.startsWith("p_${country.id}_")
        }
        view.findViewById<TextView>(R.id.summary).apply {
            text = (if (open) "▾ " else "▸ ") +
                getString(if (hasDownload) R.string.offline_country_some else R.string.offline_country_pick)
            visibility = View.VISIBLE
        }
        view.setOnClickListener {
            if (open) expandedCountries.remove(country.id) else expandedCountries.add(country.id)
            buildOfflineTree()
        }
        add(view)
    }

    private fun areaRow(area: OfflineArea, maxZoom: Int, label: String) {
        val view = layoutInflater.inflate(R.layout.item_setting, content, false)
        val summary = view.findViewById<TextView>(R.id.summary)
        view.findViewById<TextView>(R.id.title).text = label
        view.setPadding(dp(28), view.paddingTop, view.paddingRight, view.paddingBottom)
        rowSummaries[area.id] = summary
        val cellIds = OfflineDownloader.cellIds(area, maxZoom)
        val downloading = OfflineDownloader.progress?.takeIf { it.areaId == area.id && it.status == OfflineDownloader.Status.RUNNING }
        var done = cellIds.isNotEmpty() && cellIds.all { it in storedRegionIds }
        fun status(text: String) { summary.text = text; summary.visibility = View.VISIBLE }
        status(
            when {
                downloading != null -> getString(R.string.offline_progress, downloading.percent)
                OfflineDownloader.isQueued(area.id) -> getString(R.string.offline_queued)
                done -> getString(R.string.offline_done)
                else -> getString(R.string.offline_not_yet)
            },
        )
        view.setOnClickListener {
            if (OfflineDownloader.isQueued(area.id) ||
                OfflineDownloader.progress?.let { it.areaId == area.id && it.status == OfflineDownloader.Status.RUNNING } == true
            ) {
                return@setOnClickListener // already downloading or waiting its turn
            }
            if (done) {
                OfflineDownloader.delete(area)
                storedRegionIds.removeAll(cellIds.toSet())
                done = false
                status(getString(R.string.offline_not_yet))
                Toast.makeText(this, R.string.offline_deleted, Toast.LENGTH_SHORT).show()
            } else if (OfflineDownloader.start(area, maxZoom, label)) {
                status(getString(if (OfflineDownloader.isQueued(area.id)) R.string.offline_queued else R.string.offline_starting))
            }
        }
        add(view)
    }

    // --- Apps ---

    /**
     * Everything the unit can open, as one grid of icons, so nothing is out of reach with this launcher
     * as home screen. A long press opens Android's info page for the app.
     */
    private fun renderApps() {
        section(R.string.tab_apps)
        appGrid(apps.launchable().map { app -> GridApp(app.label, app.packageName) { apps.launch(app.packageName) || failed() } })
    }

    private class GridApp(val label: String, val packageName: String, val open: () -> Unit)

    /** [items] in rows of [APP_COLUMNS] tiles: icon with the name under it. */
    private fun appGrid(items: List<GridApp>) {
        val icons = ArrayList<Pair<ImageView, String>>()
        items.chunked(APP_COLUMNS).forEach { line ->
            val row = LinearLayout(this).apply { setPadding(dp(8), 0, dp(8), dp(4)) }
            for (i in 0 until APP_COLUMNS) {
                val item = line.getOrNull(i)
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(4), dp(12), dp(4), dp(10))
                }
                if (item != null) {
                    val icon = ImageView(this)
                    cell.addView(icon, LinearLayout.LayoutParams(dp(56), dp(56)))
                    cell.addView(
                        TextView(this).apply {
                            text = item.label
                            textSize = 15f
                            setTextColor(color(R.color.text))
                            gravity = Gravity.CENTER
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
                    )
                    cell.setBackgroundResource(R.drawable.bg_plain_ripple)
                    cell.setOnClickListener { item.open() }
                    cell.setOnLongClickListener {
                        openAppInfo(item.packageName)
                        true
                    }
                    icons += icon to item.packageName
                }
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            add(row)
        }
        // The icons off the UI thread: dozens of apps would hold up opening the tab.
        Thread({
            for ((view, pkg) in icons) {
                val icon = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull() ?: continue
                view.post { view.setImageDrawable(icon) }
            }
        }, "app-icons").start()
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            failed()
        }
    }

    private fun failed(): Boolean {
        Toast.makeText(this, R.string.apps_open_failed, Toast.LENGTH_SHORT).show()
        return false
    }

    // --- Helderheid (top of the first page) ---

    private var askedWriteSettings = false

    /** The unit's screen brightness: Android's own setting, so it holds everywhere, not only here. */
    private fun brightnessRow() {
        val view = layoutInflater.inflate(R.layout.item_brightness, content, false)
        val seek = view.findViewById<SeekBar>(R.id.brightnessSeek)
        val value = view.findViewById<TextView>(R.id.brightnessValue)
        val current = runCatching {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(BRIGHTNESS_MAX / 2)
        seek.max = BRIGHTNESS_MAX - BRIGHTNESS_MIN
        seek.progress = (current - BRIGHTNESS_MIN).coerceIn(0, seek.max)
        fun label(level: Int) {
            value.text = getString(R.string.percent, (level * 100 + BRIGHTNESS_MAX / 2) / BRIGHTNESS_MAX)
        }
        label(current)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val level = BRIGHTNESS_MIN + progress
                label(level)
                setBrightness(level)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        add(view)
    }

    private fun setBrightness(level: Int) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(this)
        if (!allowed) {
            // The system version has this right from the firmware key; the standard one asks once.
            if (!askedWriteSettings) {
                askedWriteSettings = true
                Toast.makeText(this, R.string.brightness_allow, Toast.LENGTH_LONG).show()
                startSystemScreen(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            return
        }
        runCatching {
            // Manual mode, or an automatic brightness would ignore the slider.
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, level)
        }
    }

    // --- Algemeen ---

    private fun renderGeneral() {
        section(R.string.brightness_title)
        brightnessRow()

        section(R.string.language_title)
        val languages = AppLanguage.entries
        segments(languages.map { it.label }, languages.indexOf(apps.language)) { i ->
            val chosen = languages[i]
            if (chosen != apps.language) {
                apps.language = chosen
                (application as? KangooApp)?.applyLanguage()
                recreate()
            }
        }

        section(R.string.theme_title)
        val themes = AppTheme.entries
        val themesAllowed = Licentie.allowsThemes(this)
        var themeChips: List<View> = emptyList()
        themeChips = segments(themes.map { getString(it.labelRes) }, themes.indexOf(apps.theme), themes.map { swatch(it.swatch) }, 17f) { i ->
            val chosen = themes[i]
            if (chosen == apps.theme) return@segments
            if (chosen != AppTheme.STANDARD && !themesAllowed) {
                // The other themes come with a licence: ask for the code, and switch once it works.
                themeChips.forEachIndexed { j, chip -> chip.isSelected = themes[j] == apps.theme }
                return@segments licenceDialog(getString(R.string.theme_licentie)) { apps.theme = chosen; recreate() }
            }
            apps.theme = chosen
            recreate() // the new colours; the home screen follows when it comes back
        }
        if (!themesAllowed) note(getString(R.string.theme_licentie))

        section(R.string.appearance_title)
        val looks = Appearance.entries
        segments(
            looks.map { getString(it.labelRes) },
            looks.indexOf(apps.appearance),
            looks.map {
                tinted(
                    when (it) {
                        Appearance.AUTO -> R.drawable.ic_theme_auto
                        Appearance.LIGHT -> R.drawable.ic_weather_sun
                        Appearance.DARK -> R.drawable.ic_weather_moon
                        Appearance.LIGHTS -> R.drawable.ic_headlights
                        Appearance.MIXED -> R.drawable.ic_map
                    },
                )
            },
        ) { i -> choose(looks[i]) }
        note(getString(R.string.appearance_note))

        section(R.string.accent_title)
        val accents = Accent.entries
        segments(accents.map { getString(it.labelRes) }, accents.indexOf(apps.accent), accents.map { swatch(color(it.swatch)) }, 17f) { i ->
            val chosen = accents[i]
            if (chosen != apps.accent) {
                apps.accent = chosen
                recreate()
            }
        }
        note(getString(R.string.accent_note))

        section(R.string.status_bar_title)
        val hidden = StatusBarClock.isHidden(this)
        row(
            getString(R.string.status_bar_clock),
            getString(if (hidden) R.string.status_bar_clock_hidden else R.string.status_bar_clock_shown),
            if (hidden) Badge(getString(R.string.badge_hidden), R.color.ok) else Badge(getString(R.string.badge_shown), R.color.text_secondary),
        ) { toggleStatusBarClock(!hidden) }
        note(getString(R.string.status_bar_hint))
    }

    // --- Geluid ---

    /** The sound chip's tone control (see [SoundSettings]); each change is set straight away. */
    private fun renderSound() {
        var v = SoundSettings.load(this)
        fun store(next: SoundSettings.Values) {
            v = next
            SoundSettings.set(this, next)
        }

        section(R.string.sound_eq_title)
        val presets = SoundSettings.Preset.entries
        val bandsView = EqBandsView(this).apply { set(v.bands) }
        val presetChips = segments(presets.map { getString(it.labelRes) }, presets.indexOf(v.preset), textSize = 17f) { i ->
            val gains = presets[i].gains.toList()
            store(v.copy(bands = gains))
            bandsView.set(gains)
        }
        fun markPreset() = presetChips.forEachIndexed { i, chip -> chip.isSelected = presets[i] == v.preset }
        bandsView.onChange = { band, gain, _ ->
            store(v.copy(bands = v.bands.toMutableList().also { it[band] = gain }))
            markPreset()
        }
        add(
            bandsView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
            },
        )
        if (SoundSettings.equalizerEngine() == null) note(getString(R.string.sound_eq_unavailable))

        // The sound chip's own two tone controls.
        section(R.string.sound_tone_title)
        SoundSettings.problem?.let { note(getString(R.string.sound_unavailable, it)) }
        val level = { n: Int -> signed(n - SoundSettings.MID) }
        slider(getString(R.string.sound_bass), SoundSettings.MAX, v.bass, level) { n -> store(v.copy(bass = n)) }
        slider(getString(R.string.sound_treble), SoundSettings.MAX, v.treble, level) { n -> store(v.copy(treble = n)) }

        section(R.string.sound_balance_title)
        val pad = BalancePad(this).apply {
            frontLabel = getString(R.string.sound_front)
            rearLabel = getString(R.string.sound_rear)
            set(v.balance, v.fader)
        }
        val where = TextView(this).apply {
            textSize = 22f
            setTextColor(color(R.color.text))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            text = balanceText(v.balance, v.fader)
        }
        pad.onChange = { b, f, _ ->
            store(v.copy(balance = b, fader = f))
            where.text = balanceText(b, f)
        }
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        side.addView(where)
        side.addView(
            TextView(this, null, 0, R.style.SettingsButton).apply {
                setText(R.string.sound_center)
                setOnClickListener {
                    pad.set(0, 0)
                    store(v.copy(balance = 0, fader = 0))
                    where.text = balanceText(0, 0)
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) },
        )
        val balanceRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(14))
            addView(pad, LinearLayout.LayoutParams(dp(300), dp(260)))
            addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(28) })
        }
        add(balanceRow)

        section(R.string.sound_extra_title)
        fun toggle(titleRes: Int, summaryRes: Int, on: Boolean, flip: (Boolean) -> SoundSettings.Values) = row(
            getString(titleRes),
            getString(summaryRes),
            if (on) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) {
            store(flip(!on))
            render()
        }
        toggle(R.string.sound_loudness, R.string.sound_loudness_summary, v.loudness) { v.copy(loudness = it) }
        toggle(R.string.sound_surround, R.string.sound_surround_summary, v.surround) { v.copy(surround = it) }
        toggle(R.string.sound_subwoofer, R.string.sound_subwoofer_summary, v.subwoofer) { v.copy(subwoofer = it) }

        // The steering wheel's source button: the unit's carousel, or the launcher (see SourceKey).
        section(R.string.source_key_title)
        val takeOver = apps.sourceKey
        row(
            getString(R.string.source_key_row),
            getString(
                when {
                    !takeOver -> R.string.source_key_off
                    SourceKey.unitAnswerOn(this) == true -> R.string.source_key_on_both
                    else -> R.string.source_key_on
                },
            ),
            if (takeOver) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) {
            SourceKey.setTakeOver(this, !takeOver)
            render()
        }
        note(
            SourceKey.lastSeen(this)?.let { getString(R.string.source_key_seen, SimpleDateFormat("d MMM HH:mm:ss", Locale.getDefault()).format(Date(it))) }
                ?: getString(R.string.source_key_never),
        )
        // Pressed while this page is open: show it at once.
        SourceKey.onSeen = { content.post { if (!isDestroyed && tab == Tab.SOUND) render() } }

        section(R.string.sound_more_title)
        val eqApp = packageManager.getLaunchIntentForPackage(UNIT_EQ)
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.sound_reset) to {
                SoundSettings.reset(this)
                render()
            },
        )
        if (eqApp != null) actions += getString(R.string.sound_open_eq) to { open(eqApp) }
        buttons(*actions.toTypedArray())
    }

    /** "Links 2 · Voor 3", or "Midden". */
    private fun balanceText(balance: Int, fader: Int): String {
        val parts = mutableListOf<String>()
        if (balance < 0) parts += getString(R.string.sound_left) + " " + -balance
        if (balance > 0) parts += getString(R.string.sound_right) + " " + balance
        if (fader > 0) parts += getString(R.string.sound_front) + " " + fader
        if (fader < 0) parts += getString(R.string.sound_rear) + " " + -fader
        return if (parts.isEmpty()) getString(R.string.sound_center) else parts.joinToString(" · ")
    }

    private fun signed(n: Int) = if (n > 0) "+$n" else "$n"

    /**
     * A named slider 0..[max] in the current section; [format] writes the value beside it, [onMove]
     * gets each step the driver makes. Returns a setter that moves it without calling [onMove].
     */
    private fun slider(title: String, max: Int, value: Int, format: (Int) -> String, onMove: (Int) -> Unit): (Int) -> Unit {
        val view = layoutInflater.inflate(R.layout.item_slider, content, false)
        view.findViewById<TextView>(R.id.sliderTitle).text = title
        val seek = view.findViewById<SeekBar>(R.id.sliderSeek)
        val label = view.findViewById<TextView>(R.id.sliderValue)
        seek.max = max
        seek.progress = value
        label.text = format(value)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                label.text = format(progress)
                if (fromUser) onMove(progress)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        add(view)
        return { seek.progress = it }
    }

    /**
     * A row of equal chips with one on (accent), like the radio presets: quicker to read and to tap
     * in the car than a dropdown or a column of radio buttons. [onPick] gets the tapped position;
     * the chips are returned so a caller can move the "on" mark itself.
     */
    private fun segments(
        labels: List<CharSequence>,
        selected: Int,
        icons: List<Drawable?> = emptyList(),
        textSize: Float = 18f,
        onPick: (Int) -> Unit,
    ): List<View> {
        val bar = LinearLayout(this).apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        val chips = ArrayList<View>()
        labels.forEachIndexed { i, label ->
            val chip = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(56)
                setPadding(dp(8), 0, dp(8), 0)
                setBackgroundResource(R.drawable.bg_toggle)
                setOnClickListener {
                    chips.forEachIndexed { j, c -> c.isSelected = j == i }
                    onPick(i)
                }
            }
            icons.getOrNull(i)?.let { icon ->
                chip.addView(
                    ImageView(this).apply { setImageDrawable(icon) },
                    LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(10) },
                )
            }
            chip.addView(
                TextView(this).apply {
                    text = label
                    this.textSize = textSize
                    setTextColor(getColorStateList(R.color.toggle_fg))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            chip.isSelected = i == selected
            chips += chip
            bar.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(10) },
            )
        }
        add(bar)
        return chips
    }

    /** An icon that turns white with the chip it sits on. */
    private fun tinted(res: Int): Drawable? =
        getDrawable(res)?.mutate()?.apply { setTintList(getColorStateList(R.color.toggle_fg)) }

    /** A colour dot for the accent chips; the white ring keeps it visible on its own accent fill. */
    private fun swatch(fill: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(dp(2), 0xFFFFFFFF.toInt())
    }

    // --- Inspectie ---

    private var inspection: List<Inspection.Finding>? = null
    private var traffic: List<NetTraffic.Usage>? = null
    private var inspecting = false

    private fun startInspection() {
        if (inspecting) return
        inspecting = true
        Thread({
            val found = runCatching { Inspection(this).run() }.getOrDefault(emptyList())
            val usage = runCatching { NetTraffic.read(this) }.getOrNull()
            runOnUiThread {
                inspecting = false
                traffic = usage
                inspection = found
                if (!isDestroyed && tab == Tab.INSPECT) render()
            }
        }, "inspect").start()
    }

    /** What the unit leaves open, per group, with the worst first in each (see [Inspection]). */
    private fun renderInspect() {
        val found = inspection
        section(R.string.tab_inspect)
        if (found == null) {
            startInspection()
            row(getString(R.string.inspect_running), "")
            return
        }
        val risks = found.count { it.level == Inspection.Level.RISK }
        val warnings = found.count { it.level == Inspection.Level.WARN }
        val fine = found.count { it.level == Inspection.Level.OK }
        row(
            getString(R.string.inspect_summary, risks, warnings, fine),
            getString(R.string.inspect_intro),
            if (risks > 0) Badge(getString(R.string.inspect_level_risk), R.color.risk_high) else null,
        )
        buttons(getString(R.string.inspect_again) to {
            inspection = null
            render()
        })
        for (group in Inspection.Group.entries) {
            val list = found.filter { it.group == group }.sortedBy { it.level.ordinal }
            if (list.isEmpty()) continue
            section(group.titleRes)
            list.forEach { f -> row(f.title, f.detail, Badge(getString(f.level.labelRes), f.level.colorRes)) }
            if (group == Inspection.Group.NETWORK && Inspection.portalElsewhere(this)) {
                buttons(getString(R.string.inspect_portal_fix) to { portalToGoogle() })
            }
        }
        renderTraffic()
        renderBlockList()
    }

    /** Sent and received per app since the unit started, most first; blocked apps marked. */
    private fun renderTraffic() {
        section(R.string.inspect_traffic_title)
        val usage = traffic
        if (usage == null) {
            note(getString(R.string.inspect_traffic_unavailable))
            return
        }
        if (usage.isEmpty()) {
            note(getString(R.string.inspect_traffic_none))
            return
        }
        val blocked = NetBlock.blocked(this)
        usage.take(TRAFFIC_ROWS).forEach { u ->
            val isBlocked = u.packages.any { it in blocked }
            row(
                u.label,
                getString(R.string.inspect_traffic_row, size(u.sent), size(u.received)) +
                    (if (u.uid >= android.os.Process.FIRST_APPLICATION_UID && u.packages.isNotEmpty()) "\n" + u.packages.joinToString() else ""),
                if (isBlocked) Badge(getString(R.string.block_blocked), R.color.risk_high) else null,
            )
        }
    }

    /** Apps to cut off from the internet (see [NetBlock]); a tap switches one. */
    private fun renderBlockList() {
        section(R.string.block_title)
        note(getString(R.string.block_hint))
        val blocked = NetBlock.blocked(this)
        val candidates = NetBlock.candidates(this)
        if (candidates.isEmpty()) {
            note(getString(R.string.block_none))
            return
        }
        if (blocked.isNotEmpty() && !NetBlock.hasConsent(this)) note(getString(R.string.block_vpn_denied))
        candidates.forEach { app ->
            val on = app.packageName in blocked
            val warning = NetBlock.NEEDED_FOR[app.packageName]?.let { " · " + getString(it) }.orEmpty()
            row(
                app.label,
                app.packageName + warning,
                if (on) Badge(getString(R.string.block_blocked), R.color.risk_high) else Badge(getString(R.string.block_allowed), R.color.text_secondary),
            ) {
                NetBlock.setBlocked(this, app.packageName, !on)
                applyBlockList()
                render()
            }
        }
    }

    /** Starts or updates the block, asking Android's one-time VPN consent first when needed. */
    private fun applyBlockList() {
        if (NetBlock.apply(this)) return
        val consent = runCatching { android.net.VpnService.prepare(this) }.getOrNull() ?: return
        runCatching { startActivityForResult(consent, REQUEST_VPN) }
    }

    private fun portalToGoogle() {
        if (Inspection.usePortalOfGoogle(this)) {
            Toast.makeText(this, R.string.inspect_portal_fixed, Toast.LENGTH_LONG).show()
            inspection = null
            render()
            return
        }
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.inspect_portal_title)
            .setMessage(getString(R.string.inspect_portal_denied, Inspection.PORTAL_ADB))
            .setPositiveButton(R.string.close, null)
            .show()
    }

    // --- Navigatie ---

    private fun renderNavigation() {
        section(R.string.map_panel_title)
        mapPanelPicker()
        note(getString(if (MapAppPanel.canEmbed(this)) R.string.map_panel_hint_embed else R.string.map_panel_hint_tap))

        section(R.string.places_title)
        MyPlace.entries.forEach { which ->
            val place = apps.place(which)
            row(
                getString(which.labelRes),
                place?.let { listOf(it.name, it.detail).filter(String::isNotEmpty).joinToString(", ") }
                    ?: getString(R.string.place_not_set),
                if (place != null) Badge(getString(R.string.place_change), R.color.text_secondary) else Badge(getString(R.string.place_set), R.color.ok),
            ) { pickPlace(which) }
        }

        section(R.string.map_title)
        mapEngineRows()
        if (Variant.MAPBOX) mapboxRows()

        section(R.string.route_title)
        val prefs = apps.routePrefs
        avoidRow(R.string.avoid_tolls, prefs.avoidTolls) { apps.routePrefs = prefs.copy(avoidTolls = !prefs.avoidTolls) }
        avoidRow(R.string.avoid_motorways, prefs.avoidMotorways) { apps.routePrefs = prefs.copy(avoidMotorways = !prefs.avoidMotorways) }
        avoidRow(R.string.avoid_ferries, prefs.avoidFerries) { apps.routePrefs = prefs.copy(avoidFerries = !prefs.avoidFerries) }
        note(getString(R.string.avoid_hint))

        section(R.string.voice_title)
        val voiceOn = apps.voiceGuidance
        row(
            getString(R.string.voice_toggle),
            getString(if (voiceOn) R.string.voice_on else R.string.voice_off),
            if (voiceOn) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) { apps.voiceGuidance = !voiceOn; render() }
        if (voiceOn) {
            voicePicker()
            slider(getString(R.string.voice_volume), (VOICE_MAX - VOICE_MIN) / 10, (apps.navVoiceVolume - VOICE_MIN) / 10, { "${VOICE_MIN + it * 10}%" }) { n ->
                apps.navVoiceVolume = VOICE_MIN + n * 10
            }
            slider(getString(R.string.voice_duck), 10, apps.navDuckLevel / 10, { "${it * 10}%" }) { n -> setDuckLevel(n * 10) }
            note(getString(R.string.voice_volume_hint))
            buttons(getString(R.string.voice_test) to { testVoice() })
        }
    }

    /** Kaartvlak: the own navigation, or any app with an icon, each shown with its icon (see MapAppPanel). */
    private fun mapPanelPicker() {
        val choices = listOf<LaunchableApp?>(null) + apps.launchable()
        val current = apps.mapApp
        val size = dp(36)
        val icons = HashMap<String, android.graphics.drawable.Drawable?>()
        picker(choices, choices.indexOfFirst { it?.packageName == current }.coerceAtLeast(0), { tv, app ->
            // kanGOnav's own navigation needs a licence; without one that choice shows the question.
            tv.text = app?.label ?: getString(
                if (Variant.MAPBOX || Licentie.allowsMap(this)) R.string.map_panel_own else R.string.map_panel_own_licence,
            )
            val icon = if (app == null) {
                getDrawable(R.drawable.ic_map)?.mutate()?.apply { setTint(color(R.color.text)) }
            } else {
                icons.getOrPut(app.packageName) { runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull() }
            }
            icon?.setBounds(0, 0, size, size)
            tv.setCompoundDrawables(icon, null, null, null)
        }) { i ->
            val pkg = choices[i]?.packageName
            if (pkg != apps.mapApp) chooseMapApp(pkg)
        }
    }

    /**
     * A new app for the Home panel; the home screen rebuilds when it comes back. Apps that don't say
     * they can be resized only open inside the panel once Android allows that for every app, which
     * it reads when it starts: then offer the restart.
     */
    private fun chooseMapApp(pkg: String?) {
        apps.mapApp = pkg
        if (pkg == null || !MapAppPanel.canEmbed(this) || !MapAppPanel.allowAllResizable(this)) return
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.map_panel_title)
            .setMessage(R.string.map_panel_restart)
            .setPositiveButton(R.string.reboot) { _, _ -> rebootNow() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    /** A route wish (avoid tolls, motorways, ferries) with an on/off badge; tap to flip it. */
    private fun avoidRow(title: Int, on: Boolean, flip: () -> Unit) {
        row(
            getString(title),
            getString(if (on) R.string.avoid_on else R.string.avoid_off),
            if (on) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) { flip(); render() }
    }

    /**
     * Home or work: type the address, pick it from the suggestions. "Wissen" forgets it again. The
     * home screen shows its button beside the search bar once it's set.
     */
    private fun pickPlace(which: MyPlace) {
        val field = EditText(this).apply {
            hint = getString(R.string.place_search_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            isSingleLine = true
            textSize = 18f
            setTextColor(color(R.color.text))
            setHintTextColor(color(R.color.text_secondary))
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field)
            addView(ScrollView(this@SettingsActivity).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)))
        }
        var dialog: AlertDialog? = null
        val search = PlaceSearch(this) { places ->
            list.removeAllViews()
            when {
                places == null -> Unit
                places.isEmpty() -> list.addView(placeHint(getString(R.string.nav_no_results)))
                else -> places.forEach { place ->
                    list.addView(
                        placeRow(place) {
                            apps.setPlace(which, SavedPlace.of(place))
                            dialog?.dismiss()
                            render()
                        },
                    )
                }
            }
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = search.typed(s?.toString().orEmpty()) { lastFix() }
        })
        field.setOnEditorActionListener { _, actionId, _ ->
            (actionId == EditorInfo.IME_ACTION_SEARCH).also { if (it) search.now(field.text.toString(), lastFix()) }
        }
        val builder = AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(which.labelRes)
            .setView(box)
            .setNegativeButton(R.string.nav_cancel, null)
        if (apps.place(which) != null) {
            builder.setNeutralButton(R.string.place_clear) { _, _ ->
                apps.setPlace(which, null)
                render()
            }
        }
        dialog = builder.create().apply {
            setOnDismissListener { search.cancel() }
            // At the top of the screen, so the suggestions stay above the keyboard (720 px high).
            window?.setGravity(Gravity.TOP)
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            show()
        }
        field.requestFocus()
    }

    /**
     * How loud radio and music stay under the voice: our USB player reads it as it ducks; the
     * unit's radio service reads the unit's own setting for it (default 86), so that is set too.
     */
    private fun setDuckLevel(level: Int) {
        apps.navDuckLevel = level
        runCatching { Settings.System.putInt(contentResolver, UNIT_DUCK_SETTING, level) }
    }

    /** A sample announcement at the chosen voice and volume. */
    private fun testVoice() {
        val engine = voice ?: return
        engine.selectVoice(apps.voiceName)
        engine.speak(getString(R.string.voice_test_phrase))
    }

    // --- Muziek ---

    private fun renderMusic() {
        section(R.string.music)
        val covers = apps.musicOnlineCovers
        row(
            getString(R.string.music_covers_toggle),
            getString(if (covers) R.string.music_covers_on else R.string.music_covers_off),
            if (covers) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) {
            apps.musicOnlineCovers = !covers
            if (!covers) CoverFetcher.kick()
            render()
        }
        val hideMissing = apps.musicHideMissing
        row(
            getString(R.string.music_missing_toggle),
            getString(if (hideMissing) R.string.music_missing_hidden else R.string.music_missing_grey),
            if (hideMissing) Badge(getString(R.string.badge_hidden), R.color.ok) else Badge(getString(R.string.music_missing_badge_grey), R.color.text_secondary),
        ) { apps.musicHideMissing = !hideMissing; render() }
        note(getString(R.string.music_settings_hint))
    }

    private fun toggleStatusBarClock(hide: Boolean) {
        if (StatusBarClock.canChange(this) && StatusBarClock.setHidden(this, hide)) return render()
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.status_bar_clock)
            .setMessage(
                getString(
                    R.string.status_bar_grant,
                    "adb shell pm grant $packageName ${StatusBarClock.PERMISSION}",
                    "adb shell settings put secure icon_blacklist clock",
                ),
            )
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun choose(appearance: Appearance) {
        apps.appearance = appearance
        // The home screen follows when it comes back (ShellActivity.onStart).
        if (DayNight.wantsNight(appearance) != night) recreate()
    }

    /** Spinner of the installed TTS voices (Dutch first) plus a device-default option. The speech
     *  engine is started on first need (not on every Settings visit); the tab redraws once it's up. */
    private fun voicePicker() {
        // Without a usable speech engine Android answers from inside the constructor, before `voice`
        // is set: redrawing right there built a new engine, and so on until the memory ran out.
        // Redraw afterwards instead.
        val engine = voice ?: VoiceGuidance(this) {
            content.post { if (!isDestroyed && tab == Tab.NAVIGATION) render() }
        }.also { voice = it }
        if (!engine.isSettled) return
        val voices = engine.voices()
        if (voices.isEmpty()) {
            note(getString(R.string.voice_none))
            return
        }
        // Several voices for one language get a number: "Nederlands (Nederland) 1", "… 2".
        val bases = voices.map { it.locale.displayName.ifBlank { it.locale.toLanguageTag() } }
        val totals = bases.groupingBy { it }.eachCount()
        val counts = HashMap<String, Int>()
        val labels = listOf(getString(R.string.voice_default)) + bases.map { base ->
            if ((totals[base] ?: 1) > 1) {
                val n = (counts[base] ?: 0) + 1
                counts[base] = n
                "$base $n"
            } else {
                base
            }
        }
        val names = listOf<String?>(null) + voices.map { it.name }
        picker(labels, names.indexOf(apps.voiceName).coerceAtLeast(0), { tv, label -> tv.text = label }) { i ->
            if (names[i] != apps.voiceName) apps.voiceName = names[i]
        }
    }

    /** A full-width dropdown under the current section, styled like the other Weergave pickers;
     *  [onPick] gets the chosen position. */
    private fun <T> picker(items: List<T>, selected: Int, bind: (TextView, T) -> Unit, onPick: (Int) -> Unit) {
        val spinner = Spinner(this)
        spinner.adapter = object : ArrayAdapter<T>(this, 0, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup) = item(position, convertView)

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup) =
                item(position, convertView)

            private fun item(position: Int, convertView: View?): View {
                val tv = convertView as? TextView ?: TextView(this@SettingsActivity).apply {
                    textSize = 20f
                    setTextColor(color(R.color.text))
                    minHeight = dp(56)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    compoundDrawablePadding = dp(16)
                }
                bind(tv, items[position])
                return tv
            }
        }
        spinner.setSelection(selected)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) =
                onPick(position)

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
        add(
            spinner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                topMargin = dp(4)
            },
        )
    }

    // --- Beveiliging ---

    private fun startScan() {
        if (scanning) return
        scanning = true
        val appContext = applicationContext
        Thread {
            val result = runCatching { security.scan() }.getOrNull()
            val file = result?.let { SecurityCheck(appContext).writeReport(it) }
            runOnUiThread {
                scanning = false
                if (isDestroyed) return@runOnUiThread
                if (result != null) scan = result
                report = file?.absolutePath
                if (tab == Tab.SECURITY) render()
            }
        }.start()
    }

    private fun renderSecurity() {
        val result = scan
        if (result == null) {
            startScan()
            section(R.string.tab_security)
            row(getString(R.string.scanning), "")
            return
        }
        // Apps that are already switched off no longer count, but are still listed.
        val on = result.apps.filter { it.enabled }
        val high = on.count { it.risk == Risk.HIGH }
        val medium = on.count { it.risk == Risk.MEDIUM }
        val off = result.apps.count { !it.enabled && it.risk != Risk.NONE }
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(result.time)
        val counts = listOfNotNull(
            getString(R.string.scan_count_high, high).takeIf { high > 0 },
            getString(R.string.scan_count_medium, medium).takeIf { medium > 0 },
        )
        section(R.string.tab_security)
        row(
            title = counts.joinToString(", ").ifEmpty { getString(R.string.scan_clean) },
            summary = listOfNotNull(
                getString(R.string.scan_summary, result.apps.size, time),
                getString(R.string.scan_count_off, off).takeIf { off > 0 },
            ).joinToString(" · "),
            badge = if (high > 0) Badge(getString(R.string.risk_high), R.color.risk_high) else null,
        )
        buttons(
            getString(R.string.scan_again) to { startScan() },
            getString(if (showAll) R.string.show_flagged else R.string.show_all) to {
                showAll = !showAll
                render()
            },
        )
        if (result.systemFiles.isNotEmpty()) {
            row(
                getString(R.string.vo1d_title),
                getString(R.string.vo1d_summary, result.systemFiles.joinToString()),
                Badge(getString(R.string.risk_high), R.color.risk_high),
            )
        }
        Root.makerBackdoor()?.let { path ->
            row(getString(R.string.backdoor_title), getString(R.string.backdoor_summary, path), Badge(getString(R.string.risk_high), R.color.risk_high))
        }
        val shown = if (showAll) Risk.entries else listOf(Risk.HIGH, Risk.MEDIUM)
        for (risk in shown) {
            val list = result.apps.filter { it.risk == risk }
            if (list.isEmpty()) continue
            section(risk.labelRes)
            list.forEach(::appRow)
        }
        note(getString(R.string.security_explained))
        note(getString(if (SecurityCheck.canSwitchApps(this)) R.string.switch_yes else R.string.switch_no))
        report?.let { note(getString(R.string.report_saved, it)) }
    }

    private fun appRow(app: AppCheck) {
        val state = listOfNotNull(
            getString(R.string.state_system).takeIf { app.system },
            getString(R.string.state_off).takeIf { !app.enabled },
        )
        val first = (listOf(app.packageName) + state).joinToString(" · ")
        val summary = listOf(first) + app.reasons
        val badge = when {
            !app.enabled -> Badge(getString(R.string.badge_off), R.color.text_secondary)
            app.risk == Risk.HIGH -> Badge(getString(R.string.risk_high), R.color.risk_high)
            app.risk == Risk.MEDIUM -> Badge(getString(R.string.risk_medium), R.color.risk_medium)
            else -> null
        }
        row(app.label, summary.joinToString("\n"), badge) { showApp(app) }
    }

    /** What is known about one app, and switching it off (root) or the way to do that instead. */
    private fun showApp(app: AppCheck) {
        val canSwitch = SecurityCheck.canSwitchApps(this)
        val message = buildString {
            append(app.packageName).append('\n')
            append(getString(if (app.system) R.string.app_installed_by_maker else R.string.app_installed_later))
            if (!app.enabled) append(' ').append(getString(R.string.app_is_off))
            if (app.reasons.isNotEmpty()) append("\n\n").append(app.reasons.joinToString("\n") { "• $it" })
            if (app.carPart) append("\n\n").append(getString(R.string.car_part_warning))
            when {
                app.protected -> append("\n\n").append(getString(R.string.protected_warning))
                !canSwitch -> append("\n\n").append(getString(R.string.adb_hint)).append('\n')
                    .append(SecurityCheck.adbCommand(app.packageName, enable = !app.enabled))
            }
        }
        val dialog = AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(app.label)
            .setMessage(message)
            .setNeutralButton(R.string.app_info) { _, _ -> openAppInfo(app.packageName) }
            .setNegativeButton(R.string.close, null)
        if (canSwitch && !app.protected) {
            dialog.setPositiveButton(if (app.enabled) R.string.disable else R.string.enable) { _, _ ->
                switchApp(app, enable = !app.enabled)
            }
        }
        dialog.show()
    }

    private fun switchApp(app: AppCheck, enable: Boolean) {
        val appContext = applicationContext
        Thread {
            val ok = SecurityCheck(appContext).setEnabled(app.packageName, enable)
            runOnUiThread {
                val text = when {
                    !ok -> getString(R.string.root_failed)
                    enable -> getString(R.string.enabled_done, app.label)
                    else -> getString(R.string.disabled_done, app.label)
                }
                Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
                if (!isDestroyed) startScan()
            }
        }.start()
    }

    private fun openAppInfo(packageName: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        startSystemScreen(intent)
    }

    // --- Opruimen ---

    // What should be off, per app; starts as the suggestion plus whatever is off already.
    private var cleanupWanted: MutableMap<String, Boolean>? = null
    private var cleaning = false
    private var exportFull = true

    private fun renderCleanup() {
        val items = Cleanup.items(this)
        val wanted = cleanupWanted ?: items.associate { it.packageName to (!it.enabled || it.suggested) }.toMutableMap()
            .also { cleanupWanted = it }
        section(R.string.cleanup_title)
        note(getString(R.string.cleanup_intro))
        buttons(
            getString(R.string.cleanup_apply) to ::confirmCleanup,
            getString(R.string.cleanup_undo) to ::confirmUndoCleanup,
        )
        for ((suggested, title) in listOf(true to R.string.cleanup_suggested, false to R.string.cleanup_choice)) {
            val group = items.filter { it.suggested == suggested }
            if (group.isEmpty()) continue
            section(title)
            group.forEach { item -> cleanupRow(item, wanted) }
        }
    }

    private fun cleanupRow(item: Cleanup.Item, wanted: MutableMap<String, Boolean>) {
        val summary = listOfNotNull(item.packageName, getString(R.string.cleanup_state_off).takeIf { !item.enabled })
            .joinToString(" · ") + "\n" + getString(item.reasonRes)
        val text = android.text.SpannableStringBuilder(item.label).apply {
            append('\n')
            val start = length
            append(summary)
            setSpan(android.text.style.ForegroundColorSpan(color(R.color.text_secondary)), start, length, 0)
            setSpan(android.text.style.RelativeSizeSpan(0.8f), start, length, 0)
        }
        add(android.widget.CheckBox(this).apply {
            this.text = text
            textSize = 20f
            setTextColor(color(R.color.text))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = dp(72)
            isChecked = wanted[item.packageName] == true
            setOnCheckedChangeListener { _, checked -> wanted[item.packageName] = checked }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(12)
        })
    }

    private fun confirmCleanup() {
        val wanted = cleanupWanted ?: return
        val items = Cleanup.items(this)
        val off = items.filter { it.enabled && wanted[it.packageName] == true }.map { it.packageName }
        val mine = Cleanup.switchedOff(this)
        val on = items.filter { !it.enabled && wanted[it.packageName] == false && it.packageName in mine }.map { it.packageName }
        if (off.isEmpty() && on.isEmpty()) {
            Toast.makeText(this, R.string.cleanup_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.cleanup_title)
            .setMessage(getString(R.string.cleanup_confirm, off.size, on.size))
            .setPositiveButton(R.string.cleanup_apply) { _, _ -> runCleanup(off, on) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun confirmUndoCleanup() {
        val mine = Cleanup.switchedOff(this)
        if (mine.isEmpty()) {
            Toast.makeText(this, R.string.cleanup_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.cleanup_undo)
            .setMessage(getString(R.string.cleanup_undo_confirm, mine.size))
            .setPositiveButton(R.string.cleanup_undo) { _, _ -> runCleanup(emptyList(), mine.toList()) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun runCleanup(off: List<String>, on: List<String>) {
        if (cleaning) return
        cleaning = true
        val appContext = applicationContext
        Toast.makeText(appContext, R.string.cleanup_busy, Toast.LENGTH_SHORT).show()
        Thread {
            val failed = Cleanup.apply(appContext, off, on)
            runOnUiThread {
                cleaning = false
                val text = if (failed.isEmpty()) getString(R.string.cleanup_done) else getString(R.string.cleanup_failed, failed.joinToString())
                Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
                cleanupWanted = null
                if (!isDestroyed && tab == Tab.CLEANUP) render()
            }
        }.start()
    }

    // --- Systeem ---

    private fun openSite() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SITE))) }
            .onFailure { Toast.makeText(this, R.string.apps_open_failed, Toast.LENGTH_SHORT).show() }
    }

    /** Systeem's last tile: who made the launcher, its version, and the website. */
    private fun aboutCard() {
        section(R.string.about_title)
        val view = layoutInflater.inflate(R.layout.item_about, content, false)
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
        view.findViewById<TextView>(R.id.aboutVersion).text = getString(R.string.about_version, version)
        view.setOnClickListener { openSite() }
        add(view)
    }

    // This app's memory (Systeem), read off the main thread; null until the first reading.
    private var appMemory: AppMemory.Usage? = null
    private var appMemoryAt = 0L

    /** "Deze app": now, and the highest seen (on a trip, say) with when; a tap clears the highest. */
    private fun appMemoryRow() {
        val usage = appMemory
        val peak = AppMemory.peak(this)
        val lines = listOfNotNull(
            usage?.let { getString(R.string.app_memory_now, it.totalMb, it.javaMb, it.nativeMb, it.graphicsMb) }
                ?: getString(R.string.app_memory_measuring),
            peak?.let {
                getString(
                    R.string.app_memory_peak, it.mb, getString(it.state.labelRes),
                    SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it.at)),
                )
            },
        )
        val badge = usage?.let { Badge("${it.totalMb} MB", if (it.totalMb > AppMemory.BUDGET_MB) R.color.risk_medium else R.color.ok) }
        row(getString(R.string.app_memory), lines.joinToString("\n"), badge) {
            AppMemory.clearPeak(this)
            render()
        }
        if (android.os.SystemClock.elapsedRealtime() - appMemoryAt > 2000) {
            appMemoryAt = android.os.SystemClock.elapsedRealtime()
            Thread({
                val read = AppMemory.read()
                runOnUiThread {
                    appMemory = read
                    if (!isDestroyed && tab == Tab.SYSTEM) render()
                }
            }, "app-memory").start()
        }
    }

    private fun renderSystem() {
        section(R.string.android_title)
        row(getString(R.string.android_settings), getString(R.string.android_settings_summary)) {
            startSystemScreen(Intent(Settings.ACTION_SETTINGS))
        }
        row(getString(R.string.apps_developer), getString(R.string.apps_developer_summary)) {
            open(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        row(getString(R.string.home_app), getString(R.string.home_app_summary), onClick = ::chooseHomeApp)
        val unitHome = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(UNIT_HOME)
        if (unitHome.resolveActivity(packageManager) != null) {
            row(getString(R.string.apps_unit_home), getString(R.string.apps_unit_home_summary)) { open(unitHome) }
        }
        row(getString(R.string.reboot), getString(R.string.reboot_summary), onClick = ::confirmReboot)

        section(R.string.device_title)
        row(getString(R.string.device_model), "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        row(getString(R.string.device_android), androidVersion())
        row(getString(R.string.device_patch), Build.VERSION.SECURITY_PATCH.ifEmpty { "?" })
        row(getString(R.string.device_chip), chip())
        val memory = ActivityManager.MemoryInfo().also {
            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        row(getString(R.string.device_ram), getString(R.string.ram_summary, size(memory.totalMem), size(memory.availMem)))
        appMemoryRow()
        val live = apps.showMemory
        row(
            getString(R.string.app_memory_bar),
            getString(if (live) R.string.app_memory_bar_on else R.string.app_memory_bar_off),
            if (live) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.badge_off), R.color.text_secondary),
        ) {
            apps.showMemory = !live
            render()
        }
        val storage = StatFs(Environment.getDataDirectory().path)
        row(getString(R.string.device_storage), getString(R.string.storage_summary, size(storage.totalBytes), size(storage.availableBytes)))
        val testKeys = Build.TAGS.orEmpty().contains("test-keys")
        row(
            getString(R.string.device_firmware),
            listOfNotNull(Build.DISPLAY, getString(R.string.test_keys).takeIf { testKeys }).joinToString("\n"),
            Badge("test-keys", R.color.risk_medium).takeIf { testKeys },
        )

        section(R.string.permissions_title)
        val listener = hasListenerAccess()
        row(getString(R.string.perm_listener), permission(R.string.perm_listener_summary, listener), onOff(listener)) {
            startSystemScreen(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }
        val sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        row(getString(R.string.perm_light), getString(R.string.perm_light_summary), yesNo(sensors.getDefaultSensor(Sensor.TYPE_LIGHT) != null))
        val system = when {
            SystemRights.isSystemUser() -> Badge(getString(R.string.present), R.color.ok) to R.string.perm_system_full
            SystemRights.hasSystemRights(this) -> Badge(getString(R.string.partly), R.color.ok) to R.string.perm_system_key
            else -> Badge(getString(R.string.absent), R.color.text_secondary) to R.string.perm_system_none
        }
        row(getString(R.string.perm_system), getString(system.second), system.first)
        row(getString(R.string.perm_root), getString(R.string.perm_root_summary), yesNo(Root.available()))

        if (UsbMode.exists()) {
            section(R.string.adb_title)
            val mode = UsbMode.current()
            row(
                getString(R.string.usb_mode),
                getString(R.string.usb_mode_summary, mode ?: "?"),
                Badge(if (mode == "device") getString(R.string.usb_mode_device) else getString(R.string.usb_mode_host), R.color.text_secondary),
            ) { switchUsbMode(if (mode == "device") "host" else "device") }
        }

        section(R.string.export_title)
        row(getString(R.string.export), getString(R.string.export_summary)) { startExport(full = true) }
        row(getString(R.string.export_quick), getString(R.string.export_quick_summary)) { startExport(full = false) }

        aboutCard()
    }

    /**
     * Straight onto the USB stick when the unit lets apps write there (its own folder on the stick);
     * otherwise asks where to save, and without a file picker it goes to the app's own folder.
     */
    private fun startExport(full: Boolean) {
        exportFull = full
        val kind = if (full) "gegevens" else "systeem"
        val name = "kangoo-$kind-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())}.zip"
        val stick = getExternalFilesDirs(null).drop(1).firstOrNull { dir ->
            dir != null && runCatching {
                Environment.isExternalStorageRemovable(dir) && Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
            }.getOrDefault(false)
        }
        if (stick != null) {
            val target = File(stick, name)
            runExport(getString(R.string.export_on_stick, name)) { target.outputStream() }
            return
        }
        val pick = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_TITLE, name)
        try {
            startActivityForResult(pick, REQUEST_EXPORT)
        } catch (e: ActivityNotFoundException) {
            val dir = getExternalFilesDir(null) ?: filesDir
            runExport(File(dir, name).absolutePath) { File(dir, name).outputStream() }
        }
    }

    @Deprecated("Framework Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN) {
            if (resultCode == RESULT_OK) NetBlock.apply(this) else Toast.makeText(this, R.string.block_vpn_denied, Toast.LENGTH_LONG).show()
            render()
            return
        }
        val uri = data?.data
        if (requestCode != REQUEST_EXPORT || resultCode != RESULT_OK || uri == null) return
        val name = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        runExport(name ?: uri.lastPathSegment ?: uri.toString()) {
            contentResolver.openOutputStream(uri) ?: throw java.io.IOException("kan $uri niet openen")
        }
    }

    private fun runExport(where: String, open: () -> java.io.OutputStream) {
        val dialog = AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.export)
            .setMessage(R.string.export_busy)
            .setCancelable(false)
            .setPositiveButton(R.string.close, null)
            .show()
        val close = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        close.visibility = View.GONE
        val appContext = applicationContext
        Thread {
            val result = runCatching {
                open().use { out ->
                    DiagnosticsExport(appContext).write(out, exportFull) { step ->
                        runOnUiThread { if (dialog.isShowing) dialog.setMessage(getString(R.string.export_step, step)) }
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                dialog.setCancelable(true)
                dialog.setMessage(
                    result.fold(
                        { bytes -> getString(R.string.export_done, size(bytes), where) },
                        { e -> getString(R.string.export_failed, e.toString()) },
                    ),
                )
                close.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun switchUsbMode(mode: String) {
        val error = UsbMode.set(mode)
        val now = UsbMode.current() ?: "?"
        val text = if (error == null) getString(R.string.usb_mode_done, now) else getString(R.string.usb_mode_failed, error)
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.usb_mode)
            .setMessage(text)
            .setPositiveButton(R.string.close, null)
            .show()
        render()
    }

    /** Restarts the unit. Handy to catch the chip's flash window with mtkclient on the next boot. */
    private fun confirmReboot() {
        AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.reboot)
            .setMessage(R.string.reboot_confirm)
            .setPositiveButton(R.string.reboot) { _, _ -> rebootNow() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun rebootNow() {
        try {
            (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).reboot(null)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.reboot_failed, e.message ?: e.toString()), Toast.LENGTH_LONG).show()
        }
    }

    /** Android's own choice of home app; older or stripped-down units only have the general settings. */
    private fun chooseHomeApp() {
        val screens = listOfNotNull(
            Settings.ACTION_HOME_SETTINGS,
            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS.takeIf { Build.VERSION.SDK_INT >= 24 },
            Settings.ACTION_SETTINGS,
        )
        val intent = screens.map(::Intent).firstOrNull { it.resolveActivity(packageManager) != null }
        startSystemScreen(intent ?: Intent(Settings.ACTION_SETTINGS))
    }

    /** Cheap units claim a newer Android than they run; the API level tells the truth. */
    private fun androidVersion(): String {
        val sdk = Build.VERSION.SDK_INT
        val real = Inspection.RELEASE_BY_API[sdk]
        return if (real != null && !real.startsWith(Build.VERSION.RELEASE.substringBefore('.'))) {
            getString(R.string.android_real, Build.VERSION.RELEASE, real, sdk)
        } else {
            getString(R.string.android_plain, Build.VERSION.RELEASE, sdk)
        }
    }

    private fun chip(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else null
        return listOfNotNull(soc, Build.HARDWARE, Build.BOARD).distinct().joinToString(" · ")
    }

    private fun hasListenerAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val ours = ComponentName(this, MediaListenerService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == ours }
    }

    // --- Building blocks ---

    /** What a permission is for, and while it is off how to get it. */
    private fun permission(summaryRes: Int, on: Boolean) =
        if (on) getString(summaryRes) else getString(R.string.tap_to_enable, getString(summaryRes))

    private class Badge(val text: String, val colorRes: Int)

    private fun onOff(on: Boolean) =
        if (on) Badge(getString(R.string.on), R.color.ok) else Badge(getString(R.string.off), R.color.risk_high)

    private fun yesNo(yes: Boolean) =
        if (yes) Badge(getString(R.string.present), R.color.ok) else Badge(getString(R.string.absent), R.color.text_secondary)

    /** The tile that rows, notes and buttons go into: the current section's, or none yet. */
    private var card: LinearLayout? = null

    /** Empties the page (and forgets the current tile). */
    private fun clear() {
        content.removeAllViews()
        card = null
    }

    /** Starts a section: its own tile with the title on top, like the home screen's cards. */
    private fun section(textRes: Int) {
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(0, 0, 0, dp(6))
        }
        content.addView(
            tile,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = resources.getDimensionPixelSize(R.dimen.gap)
            },
        )
        card = tile
        tile.addView(TextView(this, null, 0, R.style.SettingsSection).apply { setText(textRes) })
    }

    /** Adds [view] to the current section's tile (or to the page before the first section). */
    private fun add(view: View, params: ViewGroup.LayoutParams? = null) {
        val target = card ?: content
        if (params != null) target.addView(view, params) else target.addView(view)
    }

    private fun note(text: String) {
        add(TextView(this, null, 0, R.style.SettingsNote).apply { this.text = text })
    }

    private fun row(title: String, summary: String, badge: Badge? = null, onClick: (() -> Unit)? = null) {
        val view = layoutInflater.inflate(R.layout.item_setting, content, false)
        view.findViewById<TextView>(R.id.title).text = title
        view.findViewById<TextView>(R.id.summary).apply {
            text = summary
            visibility = if (summary.isEmpty()) View.GONE else View.VISIBLE
        }
        if (badge != null) {
            view.findViewById<TextView>(R.id.badge).apply {
                visibility = View.VISIBLE
                text = badge.text
                // A soft chip in the badge's colour, like the home screen's toggles.
                val tint = color(badge.colorRes)
                setTextColor(tint)
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor((tint and 0x00FFFFFF) or 0x24000000)
                }
            }
        }
        if (onClick != null) view.setOnClickListener { onClick() } else view.background = null
        add(view)
    }

    private fun buttons(vararg actions: Pair<String, () -> Unit>) {
        val bar = LinearLayout(this).apply { setPadding(dp(16), dp(4), dp(16), dp(8)) }
        actions.forEachIndexed { i, (label, action) ->
            bar.addView(
                TextView(this, null, 0, R.style.SettingsButton).apply {
                    text = label
                    setOnClickListener { action() }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) leftMargin = dp(12)
                },
            )
        }
        add(bar)
    }

    private fun startSystemScreen(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.app_info_missing, Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            Toast.makeText(this, R.string.app_info_missing, Toast.LENGTH_LONG).show()
        }
    }

    private fun size(bytes: Long): String = Formatter.formatShortFileSize(this, bytes)

    @Suppress("DEPRECATION")
    private fun color(res: Int) = resources.getColor(res)

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val SITE = "https://savage-software.com"

        // Android's brightness scale; never fully dark (the slider's left end stays readable).
        const val BRIGHTNESS_MIN = 10
        const val BRIGHTNESS_MAX = 255
        const val KEY_TAB = "tab"
        const val USB_POLL_MS = 1000L
        const val KEY_SHOW_ALL = "show_all"
        const val REQUEST_EXPORT = 7
        const val REQUEST_VPN = 8
        const val TRAFFIC_ROWS = 15
        const val UNIT_HOME = "com.android.launcher3"
        const val UNIT_EQ = "com.hcn.autoeq"
        const val APP_COLUMNS = 7
        const val VOICE_MIN = 20
        const val VOICE_MAX = 200
        const val UNIT_DUCK_SETTING = "audio_background_volume"
    }
}
