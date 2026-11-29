package com.donseba.kangonav

import android.audio.AudioEffect
import android.content.Context
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Settings > Geluid. Two layers:
 * - the equalizer: [BANDS] bands of Android's own sound processing on everything the unit plays
 *   (session 0: radio, music, navigation), see [SoftEq];
 * - the unit's sound chip (cd3313): bass, treble, loudness, surround, subwoofer and the
 *   balance/fader, set through the framework's android.audio.AudioEffect with the same calls the
 *   unit's own EQ app (com.hcn.autoeq, AspSettings) makes. The chip has no more than bass and treble:
 *   the EQ app's twelve sliders are averaged into those two. Its values are the EQ app's: bass and
 *   treble 0..14 with 7 flat; balance -7 (left) .. +7 (right), fader -7 (rear) .. +7 (front).
 *
 * The EQ app writes its own stored values to the chip each time the unit starts or wakes up. So once
 * the driver has set something here, [reapplyLater] puts ours back shortly after; until then (and
 * after [reset]) the EQ app's settings stay in charge.
 */
object SoundSettings {
    private const val TAG = "SoundSettings"
    const val MID = 7
    const val MAX = 14
    const val EDGE = 7
    private const val FULL = 15
    private val ASP_CHIPS = setOf("cd3313", "pt2348")

    /** The equalizer's bands: centre frequencies (Hz), as labelled under the sliders. */
    val BAND_HZ = intArrayOf(60, 150, 400, 1_000, 2_500, 6_000, 15_000)
    val BANDS = BAND_HZ.size
    /** Each band -[BAND_RANGE]..+BAND_RANGE dB. */
    const val BAND_RANGE = 12

    /** Ready-made equalizer settings (dB per band); the bands as set pick the preset that shows as on. */
    enum class Preset(val labelRes: Int, vararg val gains: Int) {
        FLAT(R.string.sound_preset_flat, 0, 0, 0, 0, 0, 0, 0),
        POP(R.string.sound_preset_pop, -1, 1, 3, 4, 2, 0, -1),
        ROCK(R.string.sound_preset_rock, 5, 3, -1, -2, 1, 3, 5),
        JAZZ(R.string.sound_preset_jazz, 4, 2, 0, -1, 1, 3, 4),
        CLASSICAL(R.string.sound_preset_classical, 5, 3, 0, -1, 0, 3, 4),
        BASS(R.string.sound_preset_bass, 6, 4, 1, 0, 0, 0, 0),
        VOICE(R.string.sound_preset_voice, -3, -1, 1, 4, 4, 2, -2),
    }

    data class Values(
        /** The equalizer, dB per band. */
        val bands: List<Int> = List(BANDS) { 0 },
        val bass: Int = MID,
        val treble: Int = MID,
        val loudness: Boolean = false,
        val surround: Boolean = false,
        val subwoofer: Boolean = false,
        /** -7 (left) .. +7 (right). */
        val balance: Int = 0,
        /** -7 (rear) .. +7 (front). */
        val fader: Int = 0,
    ) {
        val preset: Preset? get() = Preset.entries.firstOrNull { it.gains.toList() == bands }
    }

    /** Why the sound chip can't be set on this device, or null when it can. */
    val problem: String? by lazy {
        val chip = property("ro.hw.dsp.chip")
        when {
            chip == null -> "ro.hw.dsp.chip"
            chip !in ASP_CHIPS -> chip
            else -> try {
                if (AudioEffect.getInstance() == null) "AudioEffect = null" else null
            } catch (t: Throwable) {
                t.toString()
            }
        }
    }

    private val effect: AudioEffect? by lazy { runCatching { AudioEffect.getInstance() }.getOrNull() }

    private fun prefs(context: Context) = context.getSharedPreferences("sound", Context.MODE_PRIVATE)

    fun load(context: Context): Values {
        val p = prefs(context)
        val bands = p.getString(KEY_BANDS, null)?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
        return Values(
            bands = bands?.takeIf { it.size == BANDS } ?: List(BANDS) { 0 },
            bass = p.getInt(KEY_BASS, MID),
            treble = p.getInt(KEY_TREBLE, MID),
            loudness = p.getBoolean(KEY_LOUDNESS, false),
            surround = p.getBoolean(KEY_SURROUND, false),
            subwoofer = p.getBoolean(KEY_SUBWOOFER, false),
            balance = p.getInt(KEY_BALANCE, 0),
            fader = p.getInt(KEY_FADER, 0),
        )
    }

    /** Stores [v], sets it on the chip, and from now on puts it back after each start of the unit. */
    fun set(context: Context, v: Values) {
        val old = load(context)
        prefs(context).edit()
            .putString(KEY_BANDS, v.bands.joinToString(","))
            .putInt(KEY_BASS, v.bass)
            .putInt(KEY_TREBLE, v.treble)
            .putBoolean(KEY_LOUDNESS, v.loudness)
            .putBoolean(KEY_SURROUND, v.surround)
            .putBoolean(KEY_SUBWOOFER, v.subwoofer)
            .putInt(KEY_BALANCE, v.balance)
            .putInt(KEY_FADER, v.fader)
            .putBoolean(KEY_OURS, true)
            .apply()
        // Only what changed: the balance drag sends many small steps.
        if (v.bands != old.bands) SoftEq.apply(v.bands)
        if (v.bass != old.bass) bass(v.bass)
        if (v.treble != old.treble) treble(v.treble)
        if (v.loudness != old.loudness) loudness(v.loudness)
        if (v.surround != old.surround) surround(v.surround)
        if (v.subwoofer != old.subwoofer) subwoofer(v.subwoofer)
        if (v.balance != old.balance || v.fader != old.fader) balance(v.balance, v.fader)
    }

    /** Back to neutral, and the unit's EQ app in charge again. */
    fun reset(context: Context) {
        SoftEq.apply(Values().bands)
        applyAll(Values())
        prefs(context).edit().clear().apply()
    }

    /** The equalizer at start-up (it lives in this process, so the EQ app can't undo it). */
    fun startEqualizer(context: Context) {
        val bands = load(context).bands
        if (bands.any { it != 0 }) SoftEq.apply(bands)
    }

    /** What runs the equalizer here ("DynamicsProcessing, 7 bands"), or null if nothing can. */
    fun equalizerEngine(): String? = engineLabel
    private val engineLabel by lazy { SoftEq.describe() }

    /** Whether the driver set the sound here (so it is put back after each start of the unit). */
    fun isOurs(context: Context) = prefs(context).getBoolean(KEY_OURS, false)

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var pending: Runnable? = null

    /**
     * After the unit starts or wakes up (the home screen comes back): the EQ app writes its own values
     * then, about a second in, so ours go back a little later, twice to be safe.
     */
    fun reapplyLater(context: Context) {
        if (problem != null || !isOurs(context)) return
        val app = context.applicationContext
        pending?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            var round = 0
            override fun run() {
                if (isOurs(app)) applyAll(load(app))
                if (++round < REAPPLY_DELAYS.size) handler.postDelayed(this, REAPPLY_DELAYS[round] - REAPPLY_DELAYS[round - 1])
            }
        }
        pending = task
        handler.postDelayed(task, REAPPLY_DELAYS[0])
    }

    private fun applyAll(v: Values) {
        bass(v.bass)
        treble(v.treble)
        loudness(v.loudness)
        surround(v.surround)
        subwoofer(v.subwoofer)
        balance(v.balance, v.fader)
        Log.i(TAG, "Applied $v")
    }

    private inline fun chip(what: String, block: AudioEffect.() -> Unit) {
        // Not even a look at `effect` without the chip: reading it resolves the class, which a
        // device without the unit's framework (emulator) doesn't have.
        if (problem != null) return
        val e = effect ?: return
        try {
            e.block()
        } catch (t: Throwable) {
            Log.w(TAG, "Setting $what failed", t)
        }
    }

    // The second arguments are the values the EQ app passes.
    private fun bass(level: Int) = chip("bass") { setBassBoost(level.coerceIn(0, MAX), 200) }

    private fun treble(level: Int) = chip("treble") { setTreble(level.coerceIn(0, MAX), Int.MAX_VALUE) }

    private fun loudness(on: Boolean) = chip("loudness") { setLoud(if (on) 1 else 0) }

    private fun surround(on: Boolean) = chip("surround") { setSurround(if (on) 1 else 0) }

    private fun subwoofer(on: Boolean) = chip("subwoofer") { setSubWoofer(if (on) 1 else 0, 20) }

    /**
     * The four speaker levels (0..15) for [balance] and [fader]: the side and end the sound moves away
     * from are turned down in seven steps, as the EQ app does; plus Android's own left/right level.
     */
    private fun balance(balance: Int, fader: Int) = chip("balance") {
        val x = balance.coerceIn(-EDGE, EDGE)
        val y = fader.coerceIn(-EDGE, EDGE)
        val left = if (x > 0) EDGE - x else EDGE
        val right = if (x < 0) EDGE + x else EDGE
        val front = if (y < 0) EDGE + y else EDGE
        val rear = if (y > 0) EDGE - y else EDGE
        val all = EDGE * EDGE
        val fl = FULL * left * front / all
        val fr = FULL * right * front / all
        val rl = FULL * left * rear / all
        val rr = FULL * right * rear / all
        setBalance(fl, fr, rl, rr)
        setMasterVolume(maxOf(fl, rl) / FULL.toFloat(), maxOf(fr, rr) / FULL.toFloat())
    }

    private fun property(name: String): String? = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (get.invoke(null, name) as String).takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /**
     * Android's own equalizer on the output mix (session 0), so it shapes everything the unit plays.
     * DynamicsProcessing (Android 9) takes our bands as they are; where it is missing, the older
     * Equalizer gets its own bands set from ours. Nothing runs while all bands are at 0.
     */
    private object SoftEq {
        private var dynamics: DynamicsProcessing? = null
        private var legacy: Equalizer? = null
        private var unavailable = false

        // Each band reaches up to halfway (on a log scale) to the next centre.
        private val cutoffs = FloatArray(BANDS) { i ->
            if (i == BANDS - 1) 20_000f else Math.sqrt(BAND_HZ[i].toDouble() * BAND_HZ[i + 1]).toFloat()
        }

        fun apply(gains: List<Int>) {
            if (gains.all { it == 0 }) return release()
            if (dynamics == null && legacy == null && !unavailable) create()
            dynamics?.let { dp ->
                runCatching {
                    gains.forEachIndexed { i, g -> dp.setPreEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, cutoffs[i], g.toFloat())) }
                }.onFailure { Log.w(TAG, "Equalizer bands failed", it) }
            }
            legacy?.let { eq ->
                runCatching {
                    val range = eq.bandLevelRange
                    for (b in 0 until eq.numberOfBands) {
                        val hz = eq.getCenterFreq(b.toShort()) / 1000f
                        val millibel = (gainAt(gains, hz) * 100).toInt().coerceIn(range[0].toInt(), range[1].toInt())
                        eq.setBandLevel(b.toShort(), millibel.toShort())
                    }
                }.onFailure { Log.w(TAG, "Equalizer bands failed", it) }
            }
        }

        private fun create() {
            try {
                val config = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    true, BANDS, false, 0, false, 0, true,
                ).build()
                dynamics = DynamicsProcessing(0, 0, config).apply { enabled = true }
                Log.i(TAG, "Equalizer: DynamicsProcessing, $BANDS bands")
                return
            } catch (t: Throwable) {
                Log.w(TAG, "DynamicsProcessing not available", t)
            }
            try {
                legacy = Equalizer(0, 0).apply { enabled = true }
                Log.i(TAG, "Equalizer: legacy, ${legacy?.numberOfBands} bands")
            } catch (t: Throwable) {
                Log.w(TAG, "No equalizer on this device", t)
                unavailable = true
            }
        }

        private fun release() {
            dynamics?.let { runCatching { it.release() } }
            legacy?.let { runCatching { it.release() } }
            dynamics = null
            legacy = null
        }

        fun describe(): String? {
            if (dynamics == null && legacy == null && !unavailable) {
                create()
                // Only looked; nothing stays running for a flat equalizer.
                val text = label()
                release()
                return text
            }
            return label()
        }

        private fun label(): String? = when {
            dynamics != null -> "DynamicsProcessing, $BANDS"
            legacy != null -> "Equalizer, ${legacy?.numberOfBands}"
            else -> null
        }

        /** Our gain at [hz], read off the band curve on a log-frequency scale. */
        private fun gainAt(gains: List<Int>, hz: Float): Float {
            if (hz <= BAND_HZ.first()) return gains.first().toFloat()
            if (hz >= BAND_HZ.last()) return gains.last().toFloat()
            val i = BAND_HZ.indexOfLast { it <= hz }
            val t = (Math.log(hz / BAND_HZ[i].toDouble()) / Math.log(BAND_HZ[i + 1] / BAND_HZ[i].toDouble())).toFloat()
            return gains[i] + (gains[i + 1] - gains[i]) * t
        }
    }

    private val REAPPLY_DELAYS = longArrayOf(4_000, 12_000)
    private const val KEY_BANDS = "bands"
    private const val KEY_BASS = "bass"
    private const val KEY_TREBLE = "treble"
    private const val KEY_LOUDNESS = "loudness"
    private const val KEY_SURROUND = "surround"
    private const val KEY_SUBWOOFER = "subwoofer"
    private const val KEY_BALANCE = "balance"
    private const val KEY_FADER = "fader"
    private const val KEY_OURS = "ours"
}
