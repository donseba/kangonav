package com.donseba.kangonav

import android.graphics.Color
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The new launcher home: a nav rail on the left, a top status bar, a content area that swaps between
 * Home / Radio / Muziek / Bellen, and a persistent now-playing bar at the bottom (reusing MediaBar).
 * Android Auto and Offline kaart are launch shortcuts, not sections. The per-section screens are
 * filled in over the following phases; for now the non-Home sections are placeholders.
 */
class ShellActivity : ComponentActivity() {
    private enum class Section { HOME, RADIO, MUSIC, PHONE }

    private lateinit var apps: Apps

    // The map on Home with the navigation on it, through the seam to the map provider
    // (MapConnector; Mapbox in this launcher, see MapboxConnector).
    private lateinit var navigator: MapConnector

    // The app on the Home panel this screen was built with; null = the own navigation (then the
    // navigator above exists, otherwise the map is never made).
    private var mapApp: String? = null
    private var voice: VoiceGuidance? = null
    private val barChange: (MusicPlayer.State) -> Unit = { state ->
        runOnUiThread {
            // USB music started: it took the audio focus (the radio has muted), so it is the source now.
            if (state.playing) RadioAudio.stoppedByOther()
            renderBottomBar()
        }
    }
    private var night = false
    private var accent: Accent = Accent.TEAL
    private val radioController = RadioController()
    private var radio: RadioScreen? = null
    private var music: MusicScreen? = null
    private var phone: PhoneScreen? = null
    private var currentCall: CallInfo? = null
    // Suggestions under the search bar while typing (online, or from the offline index).
    // The list under the search bar: kinds of place, home/work/starred/recent, then the results.
    private val browser by lazy {
        PlaceBrowser(
            this, apps, findViewById(R.id.navResults), navResultsScrollV,
            near = { navigator.center },
            along = { navigator.routeAhead(ALONG_M) },
            onPick = ::pickDestination,
        )
    }

    // The name of the destination being previewed or driven to ("Thuis", a search result), for
    // "Verder naar …" after a restart; null for a point tapped on the map.
    private var destinationName: String? = null
    private var destinationDetail: String? = null

    private enum class Source { NONE, MUSIC, RADIO }

    private val audio by lazy { getSystemService(AUDIO_SERVICE) as android.media.AudioManager }

    private val timeFormat by lazy { SimpleDateFormat("HH:mm", language.locale) }
    private val dateFormat by lazy { SimpleDateFormat("EEEE d MMMM", language.locale) }

    private lateinit var navRows: Map<Section, View>
    private lateinit var navTexts: Map<Section, TextView>
    private lateinit var navIcons: Map<Section, ImageView>
    private lateinit var sections: Map<Section, View>

    private lateinit var navRail: LinearLayout
    private lateinit var navRowViews: List<View>
    private lateinit var navTextViews: List<TextView>
    private lateinit var navCollapseIcon: ImageView
    private var collapsed = false

    private val timeChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderClock()
            // Automatic light/dark: sunset and sunrise are checked with the clock, every minute.
            followAutomatic()
            sampleMemory()
        }
    }

    /** Once a minute: this app's memory, keeping the highest with its state (Settings > Systeem). */
    private fun sampleMemory() {
        val state = memoryState()
        val app = applicationContext
        Thread({ runCatching { AppMemory.sample(app, state) } }, "app-memory").start()
    }

    private fun memoryState() = when {
        !::navigator.isInitialized -> AppMemory.State.MAP
        navigator.navigating -> AppMemory.State.DRIVING
        navigator.previewing -> AppMemory.State.PREVIEW
        else -> AppMemory.State.MAP
    }

    // This app's memory live in the top bar, between the date and the weather (for testing).
    private val memoryV by lazy { findViewById<TextView>(R.id.memoryLive) }
    private val memoryTick = object : Runnable {
        override fun run() {
            val state = memoryState()
            val app = applicationContext
            Thread({
                val usage = runCatching { AppMemory.sample(app, state) }.getOrNull() ?: return@Thread
                val peak = AppMemory.peak(app)?.mb ?: usage.totalMb
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    memoryV.text = "${usage.totalMb} MB · max $peak"
                    memoryV.setTextColor(getColor(if (usage.totalMb > AppMemory.BUDGET_MB) R.color.speed_over else R.color.text_secondary))
                }
            }, "app-memory").start()
            memoryV.postDelayed(this, MEMORY_LIVE_MS)
        }
    }

    /** Shows or hides the live memory per the setting; from onStart. */
    private fun followMemoryLive() {
        memoryV.removeCallbacks(memoryTick)
        memoryV.visibility = if (apps.showMemory) View.VISIBLE else View.GONE
        if (apps.showMemory) memoryV.post(memoryTick)
    }

    // Automatic light/dark only: dark in a tunnel or car park (see LightSensor), while visible.
    private var lightSensor: LightSensor? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        night = DayNight.wantsNight(Apps(newBase).appearance)
        look = Apps(newBase).theme
        language = AppLanguage.current(newBase)
        applyOverrideConfiguration(DayNight.configuration(newBase, night))
    }

    // The language this screen was built in; a change in Settings rebuilds it (followDayNight).
    private var language = AppLanguage.EN

    // The theme this screen was built in (standard or Outrun); a change rebuilds it too.
    private var look = AppTheme.STANDARD

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Licentie.refresh(this) // an extension or withdrawal from the server, when online
        apps = Apps(this)
        accent = apps.accent
        setTheme(accent.themeRes)
        setContentView(R.layout.activity_shell)

        // The shared now-playing bar reflects and controls whichever internal source is active
        // (the USB MusicPlayer or the FM RadioController), per the Home mockup.
        findViewById<View>(R.id.btnPrev).setOnClickListener { barPrevious() }
        findViewById<View>(R.id.btnNext).setOnClickListener { barNext() }
        findViewById<View>(R.id.btnPlayPause).setOnClickListener { barPlayPause() }
        findViewById<View>(R.id.btnVolDown).setOnClickListener { adjustVolume(android.media.AudioManager.ADJUST_LOWER) }
        findViewById<View>(R.id.btnVolUp).setOnClickListener { adjustVolume(android.media.AudioManager.ADJUST_RAISE) }
        MusicPlayer.onBarChange = barChange

        // Call controls on the shared bar: answer / reject while ringing, hang up while in a call.
        findViewById<View>(R.id.callAccept).setOnClickListener { phone?.answer() }
        findViewById<View>(R.id.callReject).setOnClickListener { phone?.end() }
        findViewById<View>(R.id.callHangup).setOnClickListener { phone?.end() }

        navRows = mapOf(
            Section.HOME to findViewById(R.id.navHome),
            Section.RADIO to findViewById(R.id.navRadio),
            Section.MUSIC to findViewById(R.id.navMusic),
            Section.PHONE to findViewById(R.id.navPhone),
        )
        navTexts = mapOf(
            Section.HOME to findViewById(R.id.navHomeText),
            Section.RADIO to findViewById(R.id.navRadioText),
            Section.MUSIC to findViewById(R.id.navMusicText),
            Section.PHONE to findViewById(R.id.navPhoneText),
        )
        navIcons = navRows.mapValues { (it.value as ViewGroup).getChildAt(0) as ImageView }
        sections = mapOf(
            Section.HOME to findViewById(R.id.sectionHome),
            Section.RADIO to findViewById(R.id.sectionRadio),
            Section.MUSIC to findViewById(R.id.sectionMusic),
            Section.PHONE to findViewById(R.id.sectionPhone),
        )
        navRows.forEach { (section, row) -> row.setOnClickListener { select(section) } }

        findViewById<View>(R.id.navAuto).setOnClickListener { launch(AppSlot.ANDROID_AUTO) }
        findViewById<View>(R.id.navSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Collapse the nav rail to icons only (remembered across restarts).
        navRail = findViewById(R.id.navRail)
        navCollapseIcon = findViewById(R.id.navCollapseIcon)
        val collapseRow = findViewById<View>(R.id.navCollapse)
        navRowViews = navRows.values.toList() +
            listOf(findViewById(R.id.navAuto), findViewById(R.id.navSettings), collapseRow)
        navTextViews = navTexts.values.toList() + listOf(
            findViewById(R.id.navAutoText),
            findViewById(R.id.navSettingsText),
            findViewById(R.id.navCollapseText),
        )
        collapseRow.setOnClickListener { setCollapsed(!collapsed) }
        setCollapsed(apps.navCollapsed)

        // The Home panel: the own navigation, or another app chosen in Settings > Navigatie (see
        // MapAppPanel). With another app the Mapbox map is never made, so it costs no memory.
        // kanGOnav has its built-in map only with a licence; without one the panel asks for an app.
        val chosen = apps.mapApp
        mapApp = chosen
        when {
            chosen != null -> showMapApp(chosen)
            ownMapAllowed() -> setUpOwnMap()
            else -> showMapChoice()
        }
        startScreens()
    }

    /** The own navigation on the Home panel: the map with the in-launcher navigator on it. */
    private fun setUpOwnMap() {
        MapAppPanel.release()
        // The whole Home tile has round corners, so the compact nav panel's banner and strip get
        // them too (the map itself rounds its own).
        val radius = resources.getDimension(R.dimen.corner)
        findViewById<View>(R.id.sectionHome).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
            clipToOutline = true
        }
        // The map and its navigation, through the connector: Mapbox, or MapLibre on a map file
        // (Settings > Navigatie > Kaart). A trip that was running before the screen was rebuilt
        // carries on once the map is in, route line and all.
        val light = DayNight.mapPreset(apps.appearance).also { mapPreset = it }
        builtWithMapLibre = wantsMapLibre()
        navigator = if (builtWithMapLibre) {
            MapLibreConnector.create(this, findViewById(R.id.mapHost), light, accentInt) {
                ValhallaRouter.Source(apps.routeMode, apps.routeSource)
            }
        } else {
            MapboxConnector.create(this, findViewById(R.id.mapHost), light = light, flat = apps.mapFlat)
        }
        if (isDebuggable()) listenForCameraTest()
        navigator.onGuidance = { g -> runOnUiThread { renderNav(g) } }
        // Spoken guidance via the device's TextToSpeech, bound only during a trip (see ensureVoice).
        navigator.speak = { text -> voice?.speak(text) }
        navigator.onFasterRoute = { minutes -> runOnUiThread { renderFaster(minutes) } }
        navigator.onPreview = { preview -> runOnUiThread { renderPreview(preview) } }
        navigator.onRoad = { info -> runOnUiThread { renderRoad(info) } }
        navigator.onTripStarted = { point ->
            val dest = SavedPlace(destinationName.orEmpty(), destinationDetail.orEmpty(), point.lat, point.lon)
            apps.saveTrip(dest, navigator.stopsAhead)
            // Named destinations come back under the search bar (home and work have their own button).
            if (destinationName != null && MyPlace.entries.none { apps.place(it)?.near(dest) == true }) apps.addRecent(dest)
        }
        navigator.routePrefs = { apps.routePrefs }
        navigator.onChoices = { choices, selected -> runOnUiThread { renderChoices(choices, selected) } }
        navigator.onAvoidIgnored = { ignored ->
            runOnUiThread { findViewById<View>(R.id.navAvoidNote).visibility = if (ignored) View.VISIBLE else View.GONE }
        }
        navigator.onStops = { stops -> runOnUiThread { renderStops(stops) } }
        navigator.onArrived = { apps.clearTrip() }
        if (hasLocationPermission()) {
            navigator.showPuck()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
        }
        navigator.onMapTap = { point ->
            // On the compact panel a tap opens the full map. In preview or while navigating, a tap
            // on another route line switches to it; otherwise it shows the route choices there.
            when {
                // A tap beside the open search list closes it.
                browser.showing -> closeSearch()
                panelSection != null -> select(Section.HOME)
                navigator.navigating || navigator.previewing -> navigator.selectRouteAt(point)
                navigator.canRoute -> goTo(point, null)
                else -> Unit // a map without routes: a tap just looks
            }
        }
        findViewById<View>(R.id.navStop).setOnClickListener { confirmStop() }
        findViewById<View>(R.id.navMiniStop).setOnClickListener { confirmStop() }
        // The compact panel is a window onto the trip: tapping it opens the full map.
        findViewById<View>(R.id.navMiniBanner).setOnClickListener { select(Section.HOME) }
        findViewById<View>(R.id.navMiniBottom).setOnClickListener { select(Section.HOME) }
        navPanelToggleV.setOnClickListener {
            listOverNav = !listOverNav
            applyNavPanel()
        }
        findViewById<View>(R.id.navFaster).setOnClickListener { navigator.acceptFasterRoute() }
        findViewById<View>(R.id.navStart).setOnClickListener { navigator.startNavigation() }
        findViewById<View>(R.id.navPreviewCancel).setOnClickListener { navigator.stop() }
        findViewById<View>(R.id.navAddStop).setOnClickListener { openStopPicker() }
        findViewById<View>(R.id.navAlong).setOnClickListener { openStopPicker() }
        findViewById<View>(R.id.navNextStop).setOnClickListener { confirmSkipStop() }
        findViewById<View>(R.id.navPreviewStar).setOnClickListener {
            destinationPlace()?.let(apps::toggleFavorite)
            renderStar()
        }
        avoidChips.forEach { (chip, toggle) ->
            chip.setOnClickListener {
                apps.routePrefs = toggle(apps.routePrefs)
                renderAvoid()
                navigator.refreshRoutes()
            }
        }
        val navQuery = findViewById<android.widget.EditText>(R.id.navQuery)
        navQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                browser.now(navQuery.text.toString()); true
            } else {
                false
            }
        }
        // Into the field (or tapped again): the shortcuts and kinds of place, before anything is typed.
        navQuery.setOnFocusChangeListener { _, focused ->
            if (focused && navQuery.text.trim().length < MIN_TYPED) browser.showSuggestions()
        }
        navQuery.setOnClickListener {
            if (!browser.showing && navQuery.text.trim().length < MIN_TYPED) browser.showSuggestions()
        }
        // Back closes the search list. The home screen itself stays: it is the launcher, nothing lies
        // behind it (finishing it showed the unit's own launcher until Android brought this one back).
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (browser.showing) closeSearch()
                }
            },
        )
        navQuery.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                if (navQuery.hasFocus()) browser.typed(s?.toString().orEmpty())
            }
        })
        placeButtons.forEach { (which, button) ->
            button.setOnClickListener {
                apps.place(which)?.let { place -> goTo(place.point, getString(which.labelRes)) }
            }
        }
        findViewById<View>(R.id.navResumeGo).setOnClickListener {
            val trip = apps.tripToResume() ?: return@setOnClickListener renderResume()
            destinationName = trip.name.ifEmpty { null }
            destinationDetail = trip.detail
            navResumeV.visibility = View.GONE
            navigator.navigateTo(trip.point, apps.tripStops())
        }
        findViewById<View>(R.id.navResumeClose).setOnClickListener {
            apps.clearTrip()
            renderResume()
        }
    }

    // kanGOnav without a licence: the panel shows the choice instead of a map (see showMapChoice).
    private var mapChoiceShown = false

    /** kanGOnav without a licence and without an app chosen: the panel asks for one, or a licence. */
    private fun showMapChoice() {
        mapChoiceShown = true
        val mapHost = findViewById<FrameLayout>(R.id.mapHost)
        for (i in 0 until mapHost.childCount) mapHost.getChildAt(i).visibility = View.GONE
        MapAppPanel.showChoice(this, mapHost)
    }

    /** Another app on the Home panel instead of the own navigation (see MapAppPanel). */
    private fun showMapApp(pkg: String) {
        val mapHost = findViewById<FrameLayout>(R.id.mapHost)
        // The own navigation's search bar and trip overlays have nothing to show here.
        for (i in 0 until mapHost.childCount) mapHost.getChildAt(i).visibility = View.GONE
        MapAppPanel.show(this, mapHost, pkg)
    }

    /** The Radio, Muziek and Bellen screens and the shared bars: the same with either Home panel. */
    private fun startScreens() {
        RadioAudio.attach(this)
        // The apps cut off in Settings > Inspectie stay cut off after the unit starts.
        if (NetBlock.blocked(this).isNotEmpty()) NetBlock.apply(this)
        RadioAudio.onChange = { runOnUiThread { renderBottomBar() } }
        radio = RadioScreen(findViewById(R.id.sectionRadio), radioController, findViewById(R.id.radioBarPresets)) { renderBottomBar() }
        music = MusicScreen(findViewById(R.id.sectionMusic), this)
        phone = PhoneScreen(findViewById(R.id.sectionPhone), this, PhoneController(this))
        phone?.onCall = { info -> currentCall = info; renderBottomBar() }

        select(Section.HOME)
        renderClock()
        renderBottomBar()
        renderVolume()
    }

    private fun select(section: Section) {
        val activeText = resources.getColor(R.color.nav_item_text_active)
        val idleText = resources.getColor(R.color.nav_item_text)
        val onTeal = resources.getColor(R.color.on_teal)
        for (s in Section.entries) {
            val active = s == section
            navRows.getValue(s).isSelected = active
            navTexts.getValue(s).setTextColor(if (active) activeText else idleText)
            navIcons.getValue(s).apply { if (active) setColorFilter(onTeal) else clearColorFilter() }
            sections.getValue(s).visibility = if (active) View.VISIBLE else View.GONE
        }
        currentSection = section
        if (section == Section.RADIO) radio?.onShown()
        if (::navigator.isInitialized) applyNavPanel()
        // The bar's radio presets give way on the Radio screen.
        renderBottomBar()
    }

    private fun launch(slot: AppSlot) {
        val pkg = apps.packageFor(slot) ?: return
        packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it) }
    }

    // ===== Shared now-playing bar =====

    private fun activeSource(): Source = when {
        // On the emulator (no tuner) a tapped station still counts, so the bar can be looked at.
        RadioAudio.selected && (radioController.available || Device.isEmulator) -> Source.RADIO
        MusicPlayer.current != null -> Source.MUSIC
        radioController.available && radioController.state != null -> Source.RADIO
        else -> Source.NONE
    }

    /** Draws the bottom bar: the active call takes over while ringing / in a call, otherwise it
     *  shows the active media source, like the Home mockup: [icon] [bold source] | [track + detail]. */
    private fun renderBottomBar() {
        val mediaTransport = findViewById<View>(R.id.mediaTransport)
        val radioPresets = findViewById<View>(R.id.radioBarPresets)
        val mediaVolume = findViewById<View>(R.id.mediaVolume)
        val callControls = findViewById<View>(R.id.callControls)
        val call = currentCall
        // Volume stays visible in both modes so the call buttons sit centred (where the play button is).
        mediaVolume.visibility = View.VISIBLE
        if (call != null) {
            mediaTransport.visibility = View.GONE
            radioPresets.visibility = View.GONE
            callControls.visibility = View.VISIBLE
            renderCallBar(call)
            return
        }
        // The radio has no tracks to skip: while it is the source (playing or paused), its five preset
        // stations take the transport's place, except on the Radio screen, which has them itself.
        val presets = radio != null && activeSource() == Source.RADIO && currentSection != Section.RADIO
        mediaTransport.visibility = if (presets) View.GONE else View.VISIBLE
        radioPresets.visibility = if (presets) View.VISIBLE else View.GONE
        // The presets sit on the right, against the volume, so a long station name never moves
        // them; the transport stays centred (the volume group then takes half the free room).
        val volumeWeight = if (presets) 0f else 1f
        (mediaVolume.layoutParams as LinearLayout.LayoutParams).let { lp ->
            if (lp.weight != volumeWeight) {
                lp.weight = volumeWeight
                lp.width = if (presets) ViewGroup.LayoutParams.WRAP_CONTENT else 0
                mediaVolume.layoutParams = lp
            }
        }
        if (presets) radio?.markPresets()
        callControls.visibility = View.GONE

        val icon = findViewById<ImageView>(R.id.mediaIcon)
        val source = findViewById<TextView>(R.id.mediaSource)
        val divider = findViewById<View>(R.id.mediaDivider)
        val title = findViewById<TextView>(R.id.mediaTitle)
        val sub = findViewById<TextView>(R.id.mediaSubtitle)
        val play = findViewById<ImageView>(R.id.btnPlayPause)
        fun showSource(show: Boolean) {
            source.visibility = if (show) View.VISIBLE else View.GONE
            divider.visibility = if (show || mediaArtV.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        }
        if (activeSource() != Source.MUSIC) showBarArt(null)
        title.visibility = View.VISIBLE
        when (activeSource()) {
            Source.MUSIC -> {
                val t = MusicPlayer.current
                icon.setImageResource(R.drawable.ic_music)
                source.text = getString(R.string.usb)
                // The album art, when the track has one, stands in for "♪ USB".
                val art = barArtFor(t)
                showBarArt(art)
                showSource(art == null)
                title.text = t?.title ?: getString(R.string.music)
                sub.text = t?.artist?.takeIf { it.isNotBlank() } ?: ""
                sub.visibility = if (sub.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                play.setImageResource(if (MusicPlayer.state.playing) R.drawable.ic_pause else R.drawable.ic_play)
            }
            Source.RADIO -> {
                val s = radioController.state
                icon.setImageResource(R.drawable.ic_radio)
                showSource(true)
                // One label: the station's name when it is known, else its frequency.
                val frequency = s?.let {
                    if (fmBand(it)) String.format(Locale.US, "FM %.1f", it.megahertz) else "AM ${it.freqKhz}"
                } ?: radio?.let { "FM ${it.nowFrequency}" }
                val name = s?.psName?.trim()?.takeIf { it.isNotEmpty() } ?: radio?.nowName?.trim()?.takeIf { it.isNotEmpty() }
                source.text = name ?: frequency ?: getString(R.string.radio)
                divider.visibility = View.GONE
                title.text = ""
                title.visibility = View.GONE
                sub.text = ""
                sub.visibility = View.GONE
                play.setImageResource(if (RadioAudio.playing) R.drawable.ic_pause else R.drawable.ic_play)
            }
            Source.NONE -> {
                icon.setImageResource(R.drawable.ic_music)
                showSource(false)
                title.setText(R.string.nothing_playing)
                sub.text = ""
                sub.visibility = View.GONE
                play.setImageResource(R.drawable.ic_play)
            }
        }
    }

    // ===== Album art in the bottom bar =====

    private val mediaArtV by lazy {
        findViewById<ImageView>(R.id.mediaArt).apply {
            val radius = resources.getDimension(R.dimen.corner) / 2
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
            clipToOutline = true
        }
    }
    private val mediaIconV by lazy { findViewById<ImageView>(R.id.mediaIcon) }
    private var barArtKey: String? = null
    private var barArt: android.graphics.Bitmap? = null
    private var shownBarArt: android.graphics.Bitmap? = null
    private var barArtToken = 0

    /** The art for [track] once loaded (small, off the main thread); null until then or if none. */
    private fun barArtFor(track: Track?): android.graphics.Bitmap? {
        val key = track?.let { "${it.id}:${it.cover}:${apps.musicOnlineCovers}" }
        if (key != barArtKey) {
            barArtKey = key
            barArt = null
            val token = ++barArtToken
            if (track != null) {
                Thread({
                    val bmp = runCatching { MusicLibrary.artFor(track, BAR_ART_PX) }.getOrNull()
                    runOnUiThread {
                        if (token == barArtToken && !isDestroyed) {
                            barArt = bmp
                            renderBottomBar()
                        }
                    }
                }, "bar-art").start()
            }
        }
        return barArt
    }

    private fun showBarArt(art: android.graphics.Bitmap?) {
        if (art !== shownBarArt) {
            mediaArtV.setImageBitmap(art)
            shownBarArt = art
        }
        mediaArtV.visibility = if (art != null) View.VISIBLE else View.GONE
        mediaIconV.visibility = if (art != null) View.GONE else View.VISIBLE
    }

    private fun fmBand(s: RadioState): Boolean =
        s.bandLabel.isEmpty() || s.bandLabel.uppercase(Locale.US).startsWith("FM")

    /** The bottom bar during a call: name/number + (ringing) answer+reject, or (active) timer+hang up. */
    private fun renderCallBar(call: CallInfo) {
        val icon = findViewById<ImageView>(R.id.mediaIcon)
        findViewById<View>(R.id.mediaSource).visibility = View.GONE
        findViewById<View>(R.id.mediaDivider).visibility = View.GONE
        val title = findViewById<TextView>(R.id.mediaTitle)
        val sub = findViewById<TextView>(R.id.mediaSubtitle)
        title.visibility = View.VISIBLE // the radio hides it
        val accept = findViewById<View>(R.id.callAccept)
        val reject = findViewById<View>(R.id.callReject)
        val hangup = findViewById<View>(R.id.callHangup)
        icon.setImageResource(R.drawable.ic_phone)
        val who = call.name ?: call.number?.takeIf { it.isNotBlank() }
        when (call.phase) {
            CallPhase.RINGING -> {
                title.text = getString(R.string.call_incoming)
                sub.text = who ?: ""
                sub.visibility = if (who != null) View.VISIBLE else View.GONE
                accept.visibility = View.VISIBLE
                reject.visibility = View.VISIBLE
                hangup.visibility = View.GONE
            }
            CallPhase.ACTIVE -> {
                title.text = who ?: getString(R.string.call_active)
                val secs = if (call.startedAt > 0) (System.currentTimeMillis() - call.startedAt) / 1000 else 0
                sub.text = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
                sub.visibility = View.VISIBLE
                accept.visibility = View.GONE
                reject.visibility = View.GONE
                hangup.visibility = View.VISIBLE
            }
        }
    }

    private fun barPlayPause() {
        when (activeSource()) {
            Source.MUSIC -> MusicPlayer.playPause()
            Source.RADIO -> if (RadioAudio.playing) RadioAudio.pause() else RadioAudio.play()
            Source.NONE -> {}
        }
        renderBottomBar()
    }

    // The two centre buttons step per source: tracks for music, presets for radio.
    private fun barPrevious() {
        when (activeSource()) {
            Source.MUSIC -> MusicPlayer.prev()
            Source.RADIO -> radio?.prevPreset()
            Source.NONE -> {}
        }
    }

    private fun barNext() {
        when (activeSource()) {
            Source.MUSIC -> MusicPlayer.next(user = true)
            Source.RADIO -> radio?.nextPreset()
            Source.NONE -> {}
        }
    }

    private fun adjustVolume(direction: Int) {
        audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, android.media.AudioManager.FLAG_SHOW_UI)
        renderVolume()
    }

    private fun renderVolume() {
        findViewById<TextView>(R.id.volumeText).text =
            audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toString()
    }

    // ===== In-launcher navigation (on the Home map) =====

    // Nav overlay views, looked up once — route progress fires ~1 Hz and findViewById every tick adds up.
    private val navManeuverCard by lazy { findViewById<View>(R.id.navManeuverCard) }
    private val navColumn by lazy { findViewById<View>(R.id.navColumn) }
    private val navSpeedPill by lazy { findViewById<View>(R.id.navSpeedPill) }
    private val navPreviewV by lazy { findViewById<View>(R.id.navPreview) }
    private val navSearchView by lazy { findViewById<View>(R.id.navSearch) }
    private val navResultsScrollV by lazy { findViewById<View>(R.id.navResultsScroll) }
    private val navSpeedV by lazy { findViewById<TextView>(R.id.navSpeed) }
    private val navLimitSignV by lazy { findViewById<TextView>(R.id.navLimitSign) }
    private val navStreetV by lazy { findViewById<TextView>(R.id.navStreet) }
    private val navStreetSepV by lazy { findViewById<View>(R.id.navStreetSep) }
    private val navRemainingV by lazy { findViewById<TextView>(R.id.navRemaining) }
    private val navEtaV by lazy { findViewById<TextView>(R.id.navEta) }
    private val navTravelTimeV by lazy { findViewById<TextView>(R.id.navTravelTime) }
    private val navDelayV by lazy { findViewById<TextView>(R.id.navDelay) }
    private val navFasterV by lazy { findViewById<TextView>(R.id.navFaster) }
    private val navMiniV by lazy { findViewById<View>(R.id.navMini) }
    private val navMiniSpeedV by lazy { findViewById<TextView>(R.id.navMiniSpeed) }
    private val navMiniLimitV by lazy { findViewById<TextView>(R.id.navMiniLimit) }
    private val navMiniEtaV by lazy { findViewById<TextView>(R.id.navMiniEta) }
    private val navMiniInfoV by lazy { findViewById<TextView>(R.id.navMiniInfo) }
    private val navMiniDelayV by lazy { findViewById<TextView>(R.id.navMiniDelay) }

    // Resolved once: an accent change recreates the activity anyway (see followDayNight).
    private val accentInt by lazy { accentColor() }

    /** The maneuver card on the full map (accent on white). */
    private val fullManeuver by lazy {
        ManeuverView(
            findViewById(R.id.navManeuverIcon), findViewById(R.id.navDistance), findViewById(R.id.navManeuver),
            findViewById(R.id.navNextRow), findViewById(R.id.navNextIcon),
            findViewById(R.id.navLanes), findViewById(R.id.navLaneSep),
            arcColor = accentInt,
            laneValid = accentInt,
            laneDim = ContextCompat.getColor(this, R.color.text_secondary),
            laneSize = dp(26),
        )
    }

    /** The same maneuver on the compact panel's banner (white on accent). */
    private val miniManeuver by lazy {
        ManeuverView(
            findViewById(R.id.navMiniIcon), findViewById(R.id.navMiniDistance), findViewById(R.id.navMiniStreet),
            findViewById(R.id.navMiniNext), findViewById(R.id.navMiniNext),
            findViewById(R.id.navMiniLanes), null,
            arcColor = Color.WHITE,
            laneValid = Color.WHITE,
            laneDim = Color.WHITE,
            laneSize = dp(24),
        )
    }

    /** The driving overlays: the full set on Home, or the compact panel beside Radio/Muziek/Bellen. */
    private fun showDriveOverlays(show: Boolean) {
        val compact = panelSection != null
        val full = if (show && !compact) View.VISIBLE else View.GONE
        navManeuverCard.visibility = full
        navColumn.visibility = full
        renderSpeedPill()
        navMiniV.visibility = if (show && compact) View.VISIBLE else View.GONE
    }

    // The road under the car (street, speed, posted limit) from the navigation engine; null = unknown.
    private var road: MapConnector.RoadInfo? = null

    /** The bar at the bottom of the map: posted limit, our speed and the street we're on. */
    private fun renderRoad(info: MapConnector.RoadInfo?) {
        road = info
        val speed = (info?.speedKmh ?: 0).toString()
        navSpeedV.setTextIfChanged(speed)
        navMiniSpeedV.setTextIfChanged(speed)
        val limit = info?.limitKmh
        val limitVis = if (limit != null) View.VISIBLE else View.GONE
        navLimitSignV.visibility = limitVis
        navMiniLimitV.visibility = limitVis
        if (limit != null) {
            navLimitSignV.setTextIfChanged(limit.toString())
            navMiniLimitV.setTextIfChanged(limit.toString())
        }
        // Too fast: up to 5 km/h over the limit the speed turns orange, more and it turns red.
        val speedColor = getColor(
            when (speeding(info?.speedKmh ?: 0, limit)) {
                Speeding.NONE -> R.color.text
                Speeding.SLIGHT -> R.color.speed_slight
                Speeding.OVER -> R.color.speed_over
            },
        )
        navSpeedV.setTextColor(speedColor)
        navMiniSpeedV.setTextColor(speedColor)
        val street = info?.street
        val streetVis = if (street != null) View.VISIBLE else View.GONE
        navStreetV.visibility = streetVis
        navStreetSepV.visibility = streetVis
        if (street != null) navStreetV.setTextIfChanged(street)
        renderSpeedPill()
    }

    /**
     * The bar shows on the full Home map: always on a trip, and in free drive once the street or the
     * limit is known; not during the route preview (its Start bar sits there).
     */
    private fun renderSpeedPill() {
        if (!::navigator.isInitialized) return
        val compact = panelSection != null
        val show = !compact && when {
            navigator.navigating -> true
            navigator.previewing -> false
            else -> road?.let { it.street != null || it.limitKmh != null } == true
        }
        navSpeedPill.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun renderNav(g: MapConnector.Guidance?) {
        if (g == null) {
            // Back to the plain map: drop the trip's overlays, cached state and the voice engine.
            showDriveOverlays(false)
            navSearchView.visibility = View.VISIBLE
            fullManeuver.reset()
            miniManeuver.reset()
            releaseVoice()
            listOverNav = false // the next trip starts with the panel again
            applyNavPanel()
            renderResume()
            return
        }
        // Navigating: the overlays take over, the search bar steps aside.
        navSearchView.visibility = View.GONE
        navResultsScrollV.visibility = View.GONE
        showDriveOverlays(true)

        // Current maneuver, next one and lanes; both views, so switching screens shows no stale data.
        fullManeuver.render(g)
        miniManeuver.render(g)

        // Remaining distance, arrival, travel time, delay.
        navRemainingV.setTextIfChanged(g.remainingDistance)
        navEtaV.setTextIfChanged(g.eta)
        navTravelTimeV.setTextIfChanged(g.remainingTime)
        navMiniEtaV.setTextIfChanged(g.eta)
        navMiniInfoV.setTextIfChanged(getString(R.string.nav_mini_info, g.remainingDistance, g.remainingTime))
        val delay = g.delayMin
        val delayVis = if (delay != null) View.VISIBLE else View.GONE
        navDelayV.visibility = delayVis
        navMiniDelayV.visibility = delayVis
        if (delay != null) {
            val text = getString(R.string.nav_delay, delay)
            navDelayV.setTextIfChanged(text)
            navMiniDelayV.setTextIfChanged(text)
        }
    }

    // ===== Compact nav panel beside Radio / Muziek / Bellen =====

    private var currentSection = Section.HOME

    /** The section whose list currently gives way to the nav panel, or null (no panel). */
    private var panelSection: Section? = null

    /** While driving, the driver chose the screen's own list over the nav panel (top-right toggle). */
    private var listOverNav = false
    private val navPanelToggleV by lazy { findViewById<TextView>(R.id.navPanelToggle) }
    private var savedListVisibility = View.VISIBLE
    private val panelWidth by lazy { resources.getDimensionPixelSize(R.dimen.nav_panel_width) }
    private val listCards by lazy {
        mapOf(
            Section.RADIO to findViewById<View>(R.id.radioListCard),
            Section.MUSIC to findViewById(R.id.musicListCard),
            Section.PHONE to findViewById(R.id.phoneListCard),
        )
    }

    /**
     * While driving, Radio/Muziek/Bellen keep the route in view: their right-hand list gives way and
     * the Home map narrows into that column with the compact panel on it. Reusing the one map costs
     * no extra memory, where a second MapView would on the 2GB unit.
     */
    private fun applyNavPanel() {
        val driving = currentSection != Section.HOME && navigator.navigating
        renderPanelToggle(driving)
        val target = currentSection.takeIf { driving && !listOverNav }
        if (target != panelSection) {
            panelSection?.let { makeRoom(it, false) }
            target?.let { makeRoom(it, true) }
            panelSection = target
            val compact = target != null
            // The map's credits stay visible above the arrival strip.
            navigator.setCompact(compact, if (compact) resources.getDimension(R.dimen.nav_mini_strip) else 0f)
            showDriveOverlays(navigator.navigating)
        }
        val home = sections.getValue(Section.HOME)
        val width = if (target != null) panelWidth else ViewGroup.LayoutParams.MATCH_PARENT
        if (home.layoutParams.width != width) home.layoutParams = home.layoutParams.apply { this.width = width }
        home.visibility = if (target != null || currentSection == Section.HOME) View.VISIBLE else View.GONE
    }

    /** The top-right toggle: offers the list while the panel shows, and the panel while the list does. */
    private fun renderPanelToggle(show: Boolean) {
        navPanelToggleV.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val label = when {
            listOverNav -> R.string.panel_nav
            currentSection == Section.RADIO -> R.string.panel_stations
            currentSection == Section.MUSIC -> R.string.panel_tracks
            else -> R.string.panel_contacts
        }
        navPanelToggleV.setText(label)
        navPanelToggleV.setCompoundDrawablesWithIntrinsicBounds(
            if (listOverNav) R.drawable.ic_map else R.drawable.ic_list, 0, 0, 0,
        )
    }

    /** Hide [section]'s list card and keep the panel's width free on its right ([room]), or undo it. */
    private fun makeRoom(section: Section, room: Boolean) {
        val view = sections.getValue(section)
        view.layoutParams = (view.layoutParams as ViewGroup.MarginLayoutParams).apply {
            rightMargin = if (room) panelWidth else 0
        }
        listCards[section]?.let { card ->
            if (room) {
                savedListVisibility = card.visibility
                card.visibility = View.GONE
            } else {
                card.visibility = savedListVisibility
            }
        }
        // Muziek's own list toggle would squeeze its list back in beside the panel.
        if (section == Section.MUSIC) {
            findViewById<View>(R.id.musicQueueToggle).visibility = if (room) View.GONE else View.VISIBLE
        }
    }

    /** Stopping ends the trip for good, so ask first (an easy mis-tap while driving). */
    private fun confirmStop() {
        confirmDialog(
            this, night, R.string.nav_stop_confirm, R.string.nav_stop_message,
            R.string.nav_stop, R.string.nav_continue,
        ) {
            apps.clearTrip()
            navigator.stop()
        }.show()
    }

    /** Route-preview mode: show the Start/cancel bar and hide the search + driving overlays. */
    private fun renderPreview(preview: Boolean) {
        if (preview) {
            navSearchView.visibility = View.GONE
            browser.hide()
            findViewById<TextView>(R.id.navPreviewTitle).text = destinationName ?: getString(R.string.place_on_map)
            renderStar()
            renderAvoid()
            showDriveOverlays(false)
            // Bind the speech engine now, so it's warm by the time the driver presses Start.
            ensureVoice()
        }
        navPreviewV.visibility = if (preview) View.VISIBLE else View.GONE
        if (!preview) renderResume()
        // Started (or stopped): the driving column shows the next stop, the preview list goes.
        renderStops(navigator.stopsAhead)
        renderSpeedPill()
    }

    /** Show/hide the "faster route" offer in the column. */
    private fun renderFaster(minutes: Int?) {
        val show = minutes != null && minutes > 0
        navFasterV.visibility = if (show) View.VISIBLE else View.GONE
        if (show) navFasterV.text = getString(R.string.nav_faster, minutes)
    }

    /** Apply the Settings "3D-gebouwen" toggle to the map. */
    private fun applyMap3d() {
        if (::navigator.isInitialized) navigator.setFlat(apps.mapFlat)
    }

    // The device's TextToSpeech engine runs in its own process and stays alive while bound, so it's
    // bound only while a route is previewed or driven, and only when spoken guidance is on.
    private fun ensureVoice() {
        if (!apps.voiceGuidance) return
        val v = voice ?: VoiceGuidance(this).also { voice = it }
        v.selectVoice(apps.voiceName)
    }

    private fun releaseVoice() {
        voice?.shutdown()
        voice = null
    }

    /** Pick up a voice change made in Settings (on/off, which voice) for a trip in progress. */
    private fun applyVoiceSettings() {
        if (!apps.voiceGuidance) releaseVoice()
        else if (::navigator.isInitialized && (navigator.previewing || navigator.navigating)) ensureVoice()
    }

    private fun pickDestination(place: Geocoder.Place) {
        closeSearch()
        goTo(place.point, place.name, place.detail)
    }

    /** Empty the search bar and close its list (and the keyboard). */
    private fun closeSearch() {
        hideKeyboard()
        val field = findViewById<android.widget.EditText>(R.id.navQuery)
        field.setText("")
        field.clearFocus()
        browser.hide()
    }

    /** Show the route choices to [point]; [name] is kept for "Verder naar …" and the recent places. */
    private fun goTo(point: LatLon, name: String?, detail: String? = null) {
        // A map without routes (MapLibre, for now) shows the place instead.
        if (!navigator.canRoute) return navigator.show(point)
        destinationName = name
        destinationDetail = detail
        navigator.previewTo(point)
    }

    // The map engine this screen was built with (Mapbox or MapLibre), to rebuild when it changes.
    private var builtWithMapLibre = false

    private fun isDebuggable() = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    // Debug builds only: puts the map's camera somewhere from adb, to compare the map engines on the
    // same view: am broadcast -a com.donseba.kangonav.CAMERA_TEST --ef lat 51.0 --ef lon 5.87
    // --ef zoom 16 --ef pitch 60 --ef bearing 90
    private var cameraTest: BroadcastReceiver? = null

    private fun listenForCameraTest() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent) {
                if (!::navigator.isInitialized) return
                navigator.moveCamera(
                    LatLon(intent.getFloatExtra("lat", 51.0014f).toDouble(), intent.getFloatExtra("lon", 5.8691f).toDouble()),
                    zoom = intent.getFloatExtra("zoom", 14f).toDouble(),
                    pitch = intent.getFloatExtra("pitch", 0f).toDouble(),
                    bearing = intent.getFloatExtra("bearing", 0f).toDouble(),
                )
            }
        }
        cameraTest = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(CAMERA_TEST), ContextCompat.RECEIVER_EXPORTED)
    }

    // ===== Route preview: route cards, stops, star, what to avoid =====

    /** One card per route on offer; tap one to take it. */
    private fun renderChoices(choices: List<RouteChoice>, selected: Int) {
        val box = findViewById<LinearLayout>(R.id.navChoices)
        box.removeAllViews()
        val fastest = choices.minOfOrNull { it.durationSec }
        choices.forEachIndexed { i, choice ->
            box.addView(
                choiceCard(choice, i == selected, choices.size > 1 && choice.durationSec == fastest) { navigator.selectChoice(i) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6) },
            )
        }
    }

    private fun choiceCard(choice: RouteChoice, selected: Boolean, fastest: Boolean, onClick: () -> Unit): View {
        val accent = accentInt
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                if (selected) {
                    setColor(accent and 0x00FFFFFF or 0x26000000)
                    setStroke(dp(2), accent)
                } else {
                    setStroke(dp(1), getColor(R.color.text_secondary) and 0x00FFFFFF or 0x66000000)
                }
            }
            foreground = getDrawable(R.drawable.bg_plain_ripple)
            setOnClickListener { onClick() }
        }
        card.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(cardText(formatTripDuration(choice.durationSec), 20f, R.color.text, medium = true))
                addView(cardText("  " + formatTripDistance(choice.distanceM), 15f, R.color.text_secondary))
            },
        )
        val arrival = timeFormat.format(Date(System.currentTimeMillis() + (choice.durationSec * 1000).toLong()))
        card.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(cardText(getString(R.string.route_arrival, arrival), 14f, R.color.text_secondary))
                if (fastest) addView(cardText("  ·  " + getString(R.string.route_fastest), 14f, R.color.route_faster, medium = true))
            },
        )
        val tags = listOfNotNull(
            getString(R.string.route_toll).takeIf { choice.toll },
            getString(R.string.route_ferry).takeIf { choice.ferry },
            choice.vignettes.takeIf { it.isNotEmpty() }?.let { getString(R.string.route_vignette, it.joinToString(", ")) },
        )
        if (tags.isNotEmpty()) card.addView(cardText(tags.joinToString("  ·  "), 14f, R.color.speed_slight, medium = true))
        return card
    }

    private fun cardText(value: String, size: Float, color: Int, medium: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(getColor(color))
        maxLines = 1
        if (medium) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    /** The stops: listed in the preview (cross = leave out), the next one in the driving column. */
    private fun renderStops(stops: List<SavedPlace>) {
        val box = findViewById<LinearLayout>(R.id.navPreviewStops)
        box.removeAllViews()
        stops.forEachIndexed { i, stop ->
            box.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        cardText(getString(R.string.stop_via, stop.name), 15f, R.color.text).apply { ellipsize = android.text.TextUtils.TruncateAt.END },
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) },
                    )
                    addView(
                        ImageView(this@ShellActivity).apply {
                            setImageResource(R.drawable.ic_close)
                            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.text_secondary))
                            contentDescription = getString(R.string.stop_remove)
                            setPadding(dp(10), dp(10), dp(10), dp(10))
                            setBackgroundResource(R.drawable.bg_plain_ripple)
                            setOnClickListener { navigator.removeStop(i) }
                        },
                        LinearLayout.LayoutParams(dp(40), dp(40)),
                    )
                },
            )
        }
        findViewById<View>(R.id.navAddStop).visibility = if (stops.size < MAX_STOPS) View.VISIBLE else View.GONE
        val next = findViewById<TextView>(R.id.navNextStop)
        val first = stops.firstOrNull()
        next.visibility = if (first != null && navigator.navigating) View.VISIBLE else View.GONE
        if (first != null) next.text = getString(R.string.stop_via, first.name)
        // Keep the trip to resume up to date with the stops still ahead.
        if (navigator.navigating) navigator.target?.let { t ->
            apps.saveTrip(SavedPlace(destinationName.orEmpty(), destinationDetail.orEmpty(), t.lat, t.lon), stops)
        }
    }

    private fun confirmSkipStop() {
        val stop = navigator.stopsAhead.firstOrNull() ?: return
        android.app.AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.stop_skip_title)
            .setMessage(getString(R.string.stop_skip_message, stop.name))
            .setPositiveButton(R.string.stop_skip) { _, _ -> navigator.removeStop(0) }
            .setNegativeButton(R.string.nav_cancel, null)
            .show()
    }

    /**
     * Add a stop (preview, or on the way): search by name, or a kind of place along the route, or a
     * starred / recent place. The navigator puts it where it costs the least detour.
     */
    private fun openStopPicker() {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = android.widget.ScrollView(this).apply { addView(list) }
        val field = android.widget.EditText(this).apply {
            hint = getString(R.string.place_search_hint)
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(field)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(PICKER_LIST_DP)))
        }
        var dialog: android.app.AlertDialog? = null
        val picker = PlaceBrowser(
            this, apps, list, scroll,
            near = { lastFix() ?: navigator.center },
            along = { navigator.routeAhead(ALONG_M) },
        ) { place ->
            navigator.addStop(SavedPlace.of(place))
            dialog?.dismiss()
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = picker.typed(s?.toString().orEmpty())
        })
        field.setOnEditorActionListener { _, _, _ -> picker.now(field.text.toString()); true }
        dialog = android.app.AlertDialog.Builder(this, dialogTheme(night))
            .setTitle(R.string.stop_add_title)
            .setView(box)
            .setNegativeButton(R.string.nav_cancel, null)
            .create()
        dialog.setOnDismissListener { picker.hide() }
        dialog.show()
        picker.showSuggestions()
    }

    /** The destination as a place to star (a spot tapped on the map has no name of its own). */
    private fun destinationPlace(): SavedPlace? = navigator.target?.let {
        SavedPlace(destinationName ?: getString(R.string.place_on_map), destinationDetail.orEmpty(), it.lat, it.lon)
    }

    private fun renderStar() {
        val starred = destinationPlace()?.let(apps::isFavorite) == true
        findViewById<ImageView>(R.id.navPreviewStar).apply {
            setImageResource(if (starred) R.drawable.ic_star_on else R.drawable.ic_star)
            contentDescription = getString(if (starred) R.string.favorite_remove else R.string.favorite_add)
        }
    }

    // The preview's avoid switches and what each one flips.
    private val avoidChips by lazy {
        listOf<Pair<TextView, (RoutePrefs) -> RoutePrefs>>(
            findViewById<TextView>(R.id.navAvoidTolls) to { p -> p.copy(avoidTolls = !p.avoidTolls) },
            findViewById<TextView>(R.id.navAvoidMotorways) to { p -> p.copy(avoidMotorways = !p.avoidMotorways) },
            findViewById<TextView>(R.id.navAvoidFerries) to { p -> p.copy(avoidFerries = !p.avoidFerries) },
        )
    }

    /** Avoided = filled with the accent colour; not avoided = an outline. */
    private fun renderAvoid() {
        val prefs = apps.routePrefs
        val on = listOf(prefs.avoidTolls, prefs.avoidMotorways, prefs.avoidFerries)
        avoidChips.forEachIndexed { i, (chip, _) ->
            chip.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                if (on[i]) setColor(accentInt) else setStroke(dp(1), getColor(R.color.text_secondary))
            }
            chip.setTextColor(if (on[i]) getColor(R.color.on_accent) else getColor(R.color.text))
            chip.isSelected = on[i]
        }
    }

    private val placeButtons by lazy {
        mapOf(MyPlace.HOME to findViewById<View>(R.id.navGoHome), MyPlace.WORK to findViewById(R.id.navGoWork))
    }

    /** Home and Work beside the search bar, each only once set in Settings. */
    private fun renderPlaces() {
        placeButtons.forEach { (which, button) ->
            button.visibility = if (apps.place(which) != null) View.VISIBLE else View.GONE
        }
    }

    private val navResumeV by lazy { findViewById<View>(R.id.navResume) }

    /**
     * "Verder naar …" under the search bar: the trip that was being driven when the launcher last
     * stopped (the unit went off, say), until it is taken up, closed, or we are already there.
     */
    private fun renderResume() {
        if (!::navigator.isInitialized) return
        if (!navigator.canRoute) {
            navResumeV.visibility = View.GONE
            return
        }
        val trip = apps.tripToResume()?.takeUnless { navigator.navigating || navigator.previewing }
        if (trip != null && lastFix()?.let { distanceM(it, trip.point) < ARRIVED_M } == true) {
            apps.clearTrip()
            navResumeV.visibility = View.GONE
            return
        }
        navResumeV.visibility = if (trip != null) View.VISIBLE else View.GONE
        if (trip == null) return
        findViewById<TextView>(R.id.navResumeGo).text =
            if (trip.name.isNotEmpty()) getString(R.string.nav_resume_to, trip.name) else getString(R.string.nav_resume)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(findViewById<View>(R.id.navQuery).windowToken, 0)
    }


    private fun hasLocationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION && hasLocationPermission() && ::navigator.isInitialized) {
            navigator.showPuck()
            navigator.startIdleLocation()
            followRoad()
        }
        // Storage access asked for by the Muziek screen's "Opnieuw scannen" (standard flavor only).
        if (requestCode == MusicScreen.REQ_STORAGE &&
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            MusicLibrary.rescan()
        }
    }

    override fun onDestroy() {
        cameraTest?.let { runCatching { unregisterReceiver(it) } }
        // A rebuild (colour, light/dark or language changed in Settings) keeps a trip going.
        if (::navigator.isInitialized) navigator.destroy(rebuilding = isChangingConfigurations)
        // The app on the panel moves into the rebuilt screen; otherwise it goes with this one.
        if (mapApp != null) {
            if (isChangingConfigurations) MapAppPanel.detach() else MapAppPanel.release()
        }
        releaseVoice()
        // MusicPlayer is process-wide: don't let it keep this activity (and its map) alive.
        if (MusicPlayer.onBarChange === barChange) MusicPlayer.onBarChange = null
        music?.destroy()
        super.onDestroy()
    }

    private companion object {
        const val REQ_LOCATION = 77
        // Closer than this to a kept trip's destination: we're there, no "Verder naar …".
        const val ARRIVED_M = 300.0

        // "Along the route": how far ahead to look for fuel, parking and the like.
        const val ALONG_M = 80_000.0
        const val MAX_STOPS = 8
        const val MIN_TYPED = 3
        const val PICKER_LIST_DP = 340
        const val BAR_ART_PX = 160
        const val MEMORY_LIVE_MS = 5000L
        const val CAMERA_TEST = "com.donseba.kangonav.CAMERA_TEST"
    }

    /** Narrows the rail to icons only (or back), hiding the labels, and remembers the choice. */
    private fun setCollapsed(c: Boolean) {
        collapsed = c
        apps.navCollapsed = c
        val d = resources.displayMetrics.density
        navRail.layoutParams = navRail.layoutParams.apply {
            width = resources.getDimensionPixelSize(if (c) R.dimen.rail_width_collapsed else R.dimen.rail_width)
        }
        navRail.requestLayout()
        navTextViews.forEach { it.visibility = if (c) View.GONE else View.VISIBLE }
        val left = if (c) 0 else (16 * d).toInt()
        val right = if (c) 0 else (12 * d).toInt()
        navRowViews.forEach {
            it.setPadding(left, it.paddingTop, right, it.paddingBottom)
            (it as? LinearLayout)?.gravity = if (c) Gravity.CENTER else Gravity.CENTER_VERTICAL
        }
        navCollapseIcon.rotation = if (c) 180f else 0f
    }

    private fun renderClock() {
        findViewById<TextView>(R.id.clock).text = timeFormat.format(Date())
        findViewById<TextView>(R.id.date).text = dateFormat.format(Date())
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        updateWeather()
    }

    // ===== Weather (top bar, while online) =====

    private val weatherV by lazy { findViewById<View>(R.id.weather) }
    private val weatherIconV by lazy { findViewById<ImageView>(R.id.weatherIcon) }
    private val weatherTempV by lazy { findViewById<TextView>(R.id.weatherTemp) }
    private var shownWeatherIcon = 0

    /** Called with the clock (every minute): fetch when online and due, then draw what's fresh. */
    private fun updateWeather() {
        if (isOnline()) weatherPoint()?.let { p -> Weather.refreshIfStale(p.lat, p.lon, ::renderWeather) }
        renderWeather()
    }

    private fun renderWeather() {
        val w = Weather.fresh
        weatherV.visibility = if (w != null) View.VISIBLE else View.GONE
        if (w == null) return
        val icon = Weather.icon(w.code, w.day)
        if (icon != shownWeatherIcon) {
            weatherIconV.setImageResource(icon)
            shownWeatherIcon = icon
        }
        weatherTempV.setTextIfChanged(getString(R.string.weather_temp, w.tempC))
    }

    /** Where we are for the weather: the last GPS/network fix, else the middle of the map. */
    private fun weatherPoint(): LatLon? =
        (if (hasLocationPermission()) lastFix() else null)
            ?: if (::navigator.isInitialized) navigator.center else null

    /**
     * Automatic light/dark while the screen is up: after sunset or sunrise, or when the light sensor
     * changed its mind. Not while route choices are shown (the rebuild would drop them): the next
     * minute catches up. A trip being driven carries on through the rebuild (see MapNavigator.destroy).
     */
    private fun followAutomatic() {
        if (::navigator.isInitialized && navigator.previewing) return
        followDayNight()
    }

    /**
     * Whether the Home panel has the own navigation at all: the Savage launcher always (Mapbox
     * without a licence), kanGOnav only with a licence (an expired licence still
     * runs what is on the unit). Without one, kanGOnav's panel holds an app of your choice.
     */
    private fun ownMapAllowed() = Variant.MAPBOX || (MapLibreConnector.supported() && Licentie.allowsMap(this))

    /**
     * The built-in MapLibre map: chosen, possible on this Android, and licensed. Without a licence
     * the Savage launcher shows the Mapbox map; kanGOnav has no other engine (see ownMapAllowed).
     */
    private fun wantsMapLibre() =
        if (!Variant.MAPBOX) MapLibreConnector.supported()
        else apps.useMapLibre && MapLibreConnector.supported() && Licentie.allowsMap(this)

    /** Rebuilds the screen when light/dark, the theme, the accent colour, the language or the map panel's app changed. */
    private fun followDayNight(): Boolean {
        val panelChanged = apps.mapApp != mapApp
        // A licence activated or gone (kanGOnav: map or choice), or another engine.
        val engineChanged = mapApp == null &&
            (mapChoiceShown == ownMapAllowed() || (!mapChoiceShown && wantsMapLibre() != builtWithMapLibre))
        if (DayNight.wantsNight(apps.appearance) == night && apps.theme == look && apps.accent == accent && apps.language == language &&
            !panelChanged && !engineChanged
        ) {
            followMapLight()
            return false
        }
        // Another app for the panel: end the current one now, while its view is still on screen
        // (once the screen is gone, Android 9 can't let go of it cleanly).
        if (panelChanged) MapAppPanel.release()
        recreate()
        return true
    }

    // The map's light preset now ("day", "dusk"…), see DayNight.mapPreset.
    private var mapPreset: String? = null

    /** The map alone follows the light ("Dag en nacht"): a new preset, without rebuilding the screen. */
    private fun followMapLight() {
        if (!::navigator.isInitialized) return // another app on the Home panel
        val preset = DayNight.mapPreset(apps.appearance)
        if (preset == mapPreset) return
        mapPreset = preset
        navigator.setLight(preset) // the connector keeps it until its map is ready
    }

    override fun onStart() {
        super.onStart()
        // Picks up a light/dark change made in Settings (recreates with the new colours).
        if (followDayNight()) return
        if (apps.appearance == Appearance.AUTO) {
            lightSensor = (lightSensor ?: LightSensor(this) { followAutomatic() }).also { it.start() }
        }
        // The car's lights decide (Lichtschakelaar), or tint the map (Dag en nacht).
        if (apps.appearance == Appearance.LIGHTS || apps.appearance == Appearance.MIXED) {
            CarLights.start(this) { followAutomatic() }
            if (followDayNight()) return
        }
        // Pick up a 3D/flat map change made in Settings.
        applyMap3d()
        // Pick up a voice-guidance change made in Settings.
        applyVoiceSettings()
        // The unit's EQ app resets the sound chip when the unit starts or wakes up: put ours back.
        SoundSettings.reapplyLater(this)
        // The car on the plain map follows the GPS while the launcher is visible.
        if (::navigator.isInitialized && hasLocationPermission()) navigator.startIdleLocation()
        // Street and speed limit without a route too (or not: a change made in Settings).
        followRoad()
        // The app on the panel to the front again; it starts anew if it was closed.
        if (mapApp != null) MapAppPanel.refresh()
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(timeChanged, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(timeChanged, filter)
        }
        renderClock()
        renderVolume()
        renderBottomBar()
        renderPlaces()
        renderResume()
        phone?.reload()
        followMemoryLive()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(timeChanged) }
        memoryV.removeCallbacks(memoryTick)
        lightSensor?.stop()
        CarLights.stop()
        if (::navigator.isInitialized) {
            navigator.stopIdleLocation()
            navigator.stopFreeDrive(release = false)
        }
        super.onStop()
    }

    /** Free drive per the setting in Settings > Navigatie: the road bar also without a route. */
    private fun followRoad() {
        if (!::navigator.isInitialized) return
        if (apps.roadInfo && hasLocationPermission()) navigator.startFreeDrive() else navigator.stopFreeDrive(release = true)
    }
}
