package com.donseba.kangonav

import android.graphics.Typeface
import android.radio.RadioPlayer
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * The Radio screen: binds section_radio to [RadioController] (the tuner) and [RadioAudio] (the
 * sound). On the head unit the frequency, band and RDS come live from the tuner and the station list
 * is the tuner's own scan result; every radio action switches the sound to the radio. On the
 * emulator (no tuner) it shows a set of default stations so the screen can be looked at and clicked
 * through; the controller no-ops there.
 *
 * The five preset buttons are on this screen and, while the radio plays and another screen is open,
 * in the shared bottom bar ([barPresets]), so a station is one tap away from everywhere.
 */
class RadioScreen(
    root: View,
    private val controller: RadioController,
    private val barPresets: LinearLayout,
    private val onStateChanged: (() -> Unit)? = null,
) {
    /** A station at [khz] (kHz, 100700 = 100.7 MHz). */
    private data class Station(val khz: Int, val name: String) {
        val mhz: Double get() = khz / 1000.0
    }

    private val ctx = root.context
    private val freq = root.findViewById<TextView>(R.id.radioFreq)
    private val stationName = root.findViewById<TextView>(R.id.radioStation)
    private val rds = root.findViewById<TextView>(R.id.radioRds)
    private val fmBtn = root.findViewById<TextView>(R.id.radioFm)
    private val amBtn = root.findViewById<TextView>(R.id.radioAm)
    private val star = root.findViewById<ImageView>(R.id.radioStar)
    private val list = root.findViewById<LinearLayout>(R.id.radioList)
    private val screenPresets = root.findViewById<LinearLayout>(R.id.radioPresets)
    private val scale = root.findViewById<TuningScaleView>(R.id.radioScale)
    private val scanBtn = root.findViewById<TextView>(R.id.radioScan)
    private val filterAll = root.findViewById<TextView>(R.id.radioFilterAll)
    private val filterFav = root.findViewById<TextView>(R.id.radioFilterFav)

    private val apps = Apps(ctx)
    private val accent = android.util.TypedValue().let { tv ->
        ctx.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }

    // Without a tuner (emulator): a fixed set to look at. On the unit: the tuner's scan result.
    private val demo = listOf(
        Station(100_700, "Radio 100,7"),
        Station(98_400, "Radio Parkstad"),
        Station(102_100, "Qmusic"),
        Station(104_600, "Radio 538"),
        Station(106_900, "Sky Radio"),
    )

    // Station names (RDS) heard on the air, by frequency, to label the scanned list.
    private val heardNames = HashMap<Int, String>()
    // On a unit without a working tuner the list stays empty and says why (no demo stations there).
    private var stations: List<Station> = when {
        controller.available -> tunerStations()
        Device.isEmulator -> demo
        else -> emptyList()
    }
    private var current = stations.firstOrNull() ?: Station(DEFAULT_KHZ, "")
    private var fm = true
    private var favoritesOnly = false
    private var scanning = false

    private val WHITE = 0xFFFFFFFF.toInt()

    init {
        root.findViewById<View>(R.id.radioPrev).setOnClickListener { soundOn(); controller.seekDown() }
        root.findViewById<View>(R.id.radioNext).setOnClickListener { soundOn(); controller.seekUp() }
        fmBtn.setOnClickListener { selectBand(fm = true) }
        amBtn.setOnClickListener { selectBand(fm = false) }
        star.setOnClickListener { toggleFavorite(current) }
        scanBtn.setOnClickListener { scan() }
        filterAll.setOnClickListener { setFilter(false) }
        filterFav.setOnClickListener { setFilter(true) }
        paintBands()
        paintStar()
        setFilter(false)
        buildPresets()
        showStation(current)
        controller.onState = { s -> root.post { applyState(s); onStateChanged?.invoke() } }
        controller.onStations = { root.post { stationsChanged() } }
        controller.refresh()
    }

    /**
     * The screen came into view: switch the sound to the radio, as the unit's own radio app does,
     * unless the USB music is playing (then a station tap or play switches over).
     */
    fun onShown() {
        if (controller.available && !RadioAudio.playing && !MusicPlayer.state.playing) RadioAudio.play()
    }

    private fun soundOn() {
        // The emulator has no radio service, but choosing a station still makes the radio the source.
        if ((controller.available || Device.isEmulator) && !RadioAudio.playing) RadioAudio.play()
    }

    /** The station tuned now, for the bottom bar before the tuner reports (and on the emulator). */
    val nowFrequency: String get() = mhz(current.mhz)
    val nowName: String get() = current.name

    private fun tunerStations(): List<Station> =
        controller.stations().map { khz -> Station(khz, nameFor(khz)) }

    private fun nameFor(khz: Int): String =
        heardNames[khz] ?: apps.radioFavorites.firstOrNull { it.khz == khz }?.name.orEmpty()

    /** The tuner's list changed (a scan finished): show it. */
    private fun stationsChanged() {
        scanning = false
        paintScan()
        stations = tunerStations()
        buildPresets()
        buildList()
    }

    private fun paintScan() {
        scanBtn.setText(if (scanning) R.string.radio_scanning else R.string.radio_scan)
    }

    private fun toggleFavorite(station: Station) {
        apps.toggleRadioFavorite(station.khz, station.name)
        paintStar()
        buildList()
    }

    private fun setFilter(favOnly: Boolean) {
        favoritesOnly = favOnly
        filterAll.isSelected = !favOnly
        filterFav.isSelected = favOnly
        filterAll.setTextColor(if (!favOnly) WHITE else textColor())
        filterFav.setTextColor(if (favOnly) WHITE else textColor())
        filterFav.compoundDrawables.firstOrNull()?.setTint(if (favOnly) WHITE else iconColor())
        buildList()
    }

    /** Let the tuner search the band itself (native auto-scan); unit only. */
    private fun scan() {
        if (!controller.available) return
        soundOn()
        scanning = true
        paintScan()
        controller.scan()
    }

    private fun selectBand(fm: Boolean) {
        this.fm = fm
        paintBands()
        // RadioPlayer.BAND only exists where the tuner framework does; never touch it otherwise.
        if (controller.available) {
            soundOn()
            controller.switchBand(if (fm) RadioPlayer.BAND.FM1 else RadioPlayer.BAND.AM1)
        }
        showStation(current)
    }

    /** Selected toggle gets white content on the accent fill; unselected the normal text colour. */
    private fun paintBands() {
        fmBtn.isSelected = fm
        amBtn.isSelected = !fm
        fmBtn.setTextColor(if (fm) WHITE else textColor())
        amBtn.setTextColor(if (!fm) WHITE else textColor())
    }

    private fun paintStar() {
        val fav = apps.isRadioFavorite(current.khz)
        star.isSelected = fav
        star.setImageResource(if (fav) R.drawable.ic_star_on else R.drawable.ic_star)
        star.setColorFilter(if (fav) WHITE else iconColor())
    }

    private fun tuneTo(station: Station) {
        current = station
        soundOn()
        controller.tuneTo(station.khz)
        showStation(station)
        paintStar()
        buildList()
    }

    /** Tune the next preset (wraps around). Used by the shared bottom bar. */
    fun nextPreset() = stepPreset(+1)

    /** Tune the previous preset (wraps around). Used by the shared bottom bar. */
    fun prevPreset() = stepPreset(-1)

    private fun stepPreset(dir: Int) {
        if (stations.isEmpty()) {
            // Nothing scanned yet: let the tuner seek to the next station instead.
            soundOn()
            if (dir > 0) controller.seekUp() else controller.seekDown()
            return
        }
        val i = stations.indexOf(current).let { if (it < 0) 0 else it }
        tuneTo(stations[(i + dir + stations.size) % stations.size])
    }

    private fun showStation(station: Station) {
        freq.text = mhz(station.mhz)
        stationName.text = station.name
        rds.text = ctx.getString(if (fm) R.string.fm else R.string.am) + " · Stereo"
        scale.freqMhz = station.mhz.toFloat()
    }

    /** Live data from the tuner (head unit only) overrides the defaults. */
    private fun applyState(s: RadioState) {
        if (s.freqKhz > 0) {
            freq.text = mhz(s.megahertz)
            scale.freqMhz = s.megahertz.toFloat()
            val name = s.psName
            // Remember the RDS name for the list; relabel it when a station's name is new.
            if (name != null && heardNames[s.freqKhz] != name) {
                heardNames[s.freqKhz] = name
                if (stations.any { it.khz == s.freqKhz && it.name != name }) {
                    stations = stations.map { if (it.khz == s.freqKhz) it.copy(name = name) else it }
                    buildList()
                }
            }
            val now = stations.firstOrNull { it.khz == s.freqKhz } ?: Station(s.freqKhz, name.orEmpty())
            if (now != current) {
                current = now
                paintStar()
                markPresets()
                markList()
            }
        }
        s.psName?.let { stationName.text = it }
        rds.text = buildString {
            append(s.bandLabel.ifEmpty { if (fm) "FM" else "AM" })
            if (s.stereo) append(" · Stereo")
            s.radioText?.let { append(" · ").append(it) }
        }
    }

    /** The five preset buttons: what the driver stored on them, else the scan's first stations. */
    private fun presetStations(): List<Station?> {
        val saved = apps.radioPresets
        return (0 until Apps.RADIO_PRESETS).map { i -> saved[i]?.let { Station(it.khz, it.name) } ?: stations.getOrNull(i) }
    }

    /** Long-press (or tap on an empty "+"): put the station playing now on preset button [index]. */
    private fun storePreset(index: Int) {
        apps.setRadioPreset(index, RadioFavorite(current.khz, current.name))
        buildPresets()
        android.widget.Toast.makeText(
            ctx, ctx.getString(R.string.radio_preset_saved, mhz(current.mhz), index + 1), android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /** The preset buttons, here and in the bar: frequency, with the station name under it when known. */
    private fun buildPresets() {
        val d = ctx.resources.displayMetrics.density
        for (row in listOf(screenPresets, barPresets)) {
            row.removeAllViews()
            val inBar = row === barPresets
            presetStations().forEachIndexed { i, st ->
                row.addView(
                    TextView(ctx).apply {
                        text = st?.let { presetLabel(it) } ?: "+"
                        textSize = if (st == null) 22f else if (inBar) 17f else 19f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        gravity = Gravity.CENTER
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        includeFontPadding = false
                        setTextColor(ctx.getColorStateList(R.color.toggle_fg))
                        setBackgroundResource(R.drawable.bg_toggle)
                        setOnClickListener { presetTapped(i, st) }
                        setOnLongClickListener {
                            storePreset(i)
                            true
                        }
                        layoutParams = if (inBar) {
                            LinearLayout.LayoutParams((100 * d).toInt(), (56 * d).toInt()).apply { if (i > 0) leftMargin = (8 * d).toInt() }
                        } else {
                            LinearLayout.LayoutParams(0, (64 * d).toInt(), 1f).apply { if (i > 0) leftMargin = (10 * d).toInt() }
                        }
                    },
                )
            }
        }
        markPresets()
    }

    private fun presetLabel(st: Station): CharSequence {
        val freq = mhz(st.mhz)
        if (st.name.isBlank()) return freq
        return android.text.SpannableString("$freq\n${st.name.trim()}").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.72f), freq.length + 1, length, 0)
        }
    }

    /**
     * A tap: another station tunes in (and the radio sounds); the one playing pauses the radio, and
     * plays it again when paused; an empty "+" stores the station playing now.
     */
    private fun presetTapped(index: Int, st: Station?) {
        when {
            st == null -> storePreset(index)
            st.khz != current.khz -> tuneTo(st)
            RadioAudio.playing -> RadioAudio.pause()
            else -> soundOn()
        }
        markPresets()
    }

    private fun buildList() {
        list.removeAllViews()
        val d = ctx.resources.displayMetrics.density
        val shown = if (favoritesOnly) apps.radioFavorites.map { Station(it.khz, it.name) } else stations
        if (shown.isEmpty()) {
            val problem = controller.problem
            list.addView(
                TextView(ctx).apply {
                    text = when {
                        favoritesOnly -> ctx.getString(R.string.radio_no_favorites)
                        problem != null -> ctx.getString(R.string.radio_unavailable, problem)
                        else -> ctx.getString(R.string.radio_no_stations)
                    }
                    setTextColor(iconColorDim())
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setPadding(0, (36 * d).toInt(), 0, 0)
                },
            )
            markPresets()
            return
        }
        shown.forEach { st ->
            val row = LinearLayout(ctx).apply {
                tag = st.khz
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_plain_ripple)
                setPadding((12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt())
                isSelected = st.khz == current.khz
                setOnClickListener { tuneTo(st) }
            }
            row.addView(
                TextView(ctx).apply {
                    text = mhz(st.mhz)
                    setTextColor(textColor())
                    textSize = 18f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams((64 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
                },
            )
            row.addView(
                TextView(ctx).apply {
                    text = st.name
                    setTextColor(textColor())
                    textSize = 17f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            val fav = apps.isRadioFavorite(st.khz)
            row.addView(
                ImageView(ctx).apply {
                    setImageResource(if (fav) R.drawable.ic_star_on else R.drawable.ic_star)
                    setColorFilter(if (fav) accent else iconColorDim())
                    isClickable = true
                    setBackgroundResource(R.drawable.bg_round_button)
                    setPadding((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
                    setOnClickListener { toggleFavorite(st) }
                    layoutParams = LinearLayout.LayoutParams((30 * d).toInt(), (30 * d).toInt())
                },
            )
            list.addView(row)
        }
        markPresets()
    }

    /** Highlight the current station's row in the list. */
    private fun markList() {
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            row.isSelected = row.tag == current.khz
        }
    }

    /**
     * The current station's button: filled while it plays, an accent edge while the radio is paused.
     * Also called by the bar when the sound starts or stops.
     */
    fun markPresets() {
        val shown = presetStations()
        // Without a tuner (emulator) nothing plays, so show the choice as playing.
        val playing = RadioAudio.playing || !controller.available
        for (row in listOf(screenPresets, barPresets)) {
            for (i in 0 until row.childCount) {
                val here = shown.getOrNull(i)?.khz == current.khz
                row.getChildAt(i).apply {
                    isSelected = here && playing
                    isActivated = here && !playing
                }
            }
        }
    }

    private fun mhz(value: Double) = String.format(Locale.US, "%.1f", value)

    private companion object {
        // Where the dial starts before the tuner has reported anything (100.0 MHz).
        const val DEFAULT_KHZ = 100_000
    }

    @Suppress("DEPRECATION")
    private fun textColor() = ctx.resources.getColor(R.color.text)

    @Suppress("DEPRECATION")
    private fun iconColor() = ctx.resources.getColor(R.color.icon)

    @Suppress("DEPRECATION")
    private fun iconColorDim() = ctx.resources.getColor(R.color.text_secondary)
}
