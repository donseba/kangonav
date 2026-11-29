package com.donseba.kangonav

import android.radio.RadioInfo
import android.radio.RadioPlayer
import android.util.Log

/**
 * What the tuner is doing right now, in terms the UI can draw. [freqKhz] is in kHz, as the tuner
 * reports it (100700 = 100.7 MHz FM, 1008 = 1008 kHz AM); [megahertz] is that in MHz for FM.
 */
data class RadioState(
    val freqKhz: Int,
    val bandLabel: String,
    val stereo: Boolean,
    val local: Boolean,
    val psName: String?,
    val radioText: String?,
) {
    val megahertz get() = freqKhz / 1000.0
}

/**
 * Native FM/AM control through the maker's framework API (android.radio.RadioPlayer), so the launcher drives the tuner itself instead of opening the maker's radio
 * app. Needs the real framework on the head unit and the system rights the "system" flavor has;
 * everywhere else (standard flavor, emulator, a unit without a tuner) [available] is false and every
 * call is a safe no-op. Build it once and keep it; set [onState] to hear about changes.
 */
class RadioController {
    /** Why there is no radio (shown on the unit instead of a demo list), or null when there is one. */
    var problem: String? = null
        private set

    // Straight to getRadioPlayer(), as the maker's radio app does: hasRadiomodule() reads a
    // hardware flag ("hcnhw/radio_module") that is off on this unit although its built-in tuner
    // works, so asking it first left the radio unused (v0.2-v0.4).
    private val player: RadioPlayer? = try {
        RadioPlayer.getRadioPlayer().also { if (it == null) problem = "getRadioPlayer() = null" }
    } catch (t: Throwable) {
        Log.i(TAG, "No native radio on this build/unit: $t")
        problem = t.toString()
        null
    }

    /**
     * True only when the tuner is really reachable; the UI hides the radio otherwise. Every method
     * checks this before touching [player]: where android.radio doesn't exist (emulator, other
     * units) the shrunk release build would otherwise fail to resolve that class and crash.
     */
    val available: Boolean = player != null

    /** Called on the thread the framework uses, whenever the tuner state changes. */
    var onState: ((RadioState) -> Unit)? = null

    /** Called (framework thread) when the tuner's station list changed, e.g. after a scan. */
    var onStations: (() -> Unit)? = null

    /** Last known state, or null before the first report. */
    var state: RadioState? = null
        private set

    init {
        val p = if (available) player else null
        if (p != null) {
            try {
                // The framework calls these on a binder thread: anything thrown there would take the
                // whole launcher down (v0.5 did, on a RadioInfo field this firmware lacks), so they
                // never let an error out.
                p.setOnEventListener(object : RadioPlayer.OnEventListener {
                    override fun onEvent(event: Int, info: RadioInfo?) {
                        try {
                            if (info != null) publish(info)
                        } catch (t: Throwable) {
                            Log.w(TAG, "Radio event $event not handled: $t")
                        }
                    }

                    override fun onEvent(event: Int, message: String?) {
                        try {
                            Log.i(TAG, "Radio event $event: $message")
                            // A finished scan rewrites the station list ("FM-1:..."); the rest (PS/RT
                            // text) also arrives through onEvent(RadioInfo), so a fresh getRadioInfo
                            // keeps the single source of truth.
                            if (event == RadioPlayer.EVENT_LIST_CHANGED || event == RadioPlayer.EVENT_SCAN_DONE) {
                                onStations?.invoke()
                            }
                            refresh()
                        } catch (t: Throwable) {
                            Log.w(TAG, "Radio event $event not handled: $t")
                        }
                    }
                })
            } catch (t: Throwable) {
                Log.w(TAG, "Could not attach radio listener: $t")
            }
            refresh()
        }
    }

    /** Pulls the current state once (e.g. when the radio screen opens). */
    fun refresh() {
        if (!available) return
        try {
            player?.radioInfo?.let(::publish)
        } catch (t: Throwable) {
            Log.w(TAG, "getRadioInfo failed: $t")
        }
    }

    private fun publish(i: RadioInfo) {
        val s = RadioState(
            freqKhz = i.mFreq,
            bandLabel = i.mUiBand ?: "",
            stereo = i.mIsStereo,
            local = i.mIsLocal,
            psName = i.mPSname?.trim()?.ifEmpty { null },
            radioText = i.mRTtype?.trim()?.ifEmpty { null },
        )
        state = s
        onState?.invoke(s)
    }

    // This firmware's seek runs the other way round: its seekUp() searches downwards and seekDown()
    // upwards (found on the unit, 27-11-2026), so they are swapped here and up means up.
    fun seekUp() = call { seekDown(uiband) }
    fun seekDown() = call { seekUp(uiband) }
    fun stepUp() = call { stepUp() }
    fun stepDown() = call { stepDown() }
    fun setLocal(on: Boolean) = call { local(on) }

    /** Let the tuner search the band and store what it finds as its station list (FM1). */
    fun scan() = call {
        Log.i(TAG, "Scan $uiband")
        autoScan(uiband, SCAN_STATIONS)
    }

    /** Tunes to a frequency in kHz (100700 = 100.7 MHz) on the current band. */
    fun tuneTo(freqKhz: Int) = call {
        val band = uiband
        // The preset slot it sits in, or -1, as the maker's radio app passes it.
        val index = getPreset(band)?.indexOf(freqKhz) ?: -1
        Log.i(TAG, "Tune $band to $freqKhz kHz (preset $index)")
        setUibandIndexFreq(band, index, freqKhz)
    }

    /**
     * The FM stations the tuner found on its last scan, in kHz. Unused slots hold the band's lowest
     * frequency (87.5 MHz), which is left out.
     */
    fun stations(): List<Int> =
        presets(RadioPlayer.BAND.FM1).filter { it in (FM_MIN_KHZ + 1)..FM_MAX_KHZ }.distinct()

    /** Switches to a band (FM1..AM4), keeping its stored frequency. */
    fun switchBand(band: RadioPlayer.BAND) = call {
        val freq = try { radioInfo?.mFreq ?: 0 } catch (t: Throwable) { 0 }
        setUibandIndexFreq(band, 0, freq)
    }

    /** Recalls a stored preset on a band (0-based index into getPreset). */
    fun recallPreset(band: RadioPlayer.BAND, index: Int) = call {
        val freq = getPreset(band)?.getOrNull(index) ?: return@call
        setUibandIndexFreq(band, index, freq)
    }

    fun presets(band: RadioPlayer.BAND): IntArray {
        if (!available) return IntArray(0)
        return try { player?.getPreset(band) ?: IntArray(0) } catch (t: Throwable) { IntArray(0) }
    }

    private inline fun call(block: RadioPlayer.() -> Unit) {
        if (!available) return
        try {
            player?.block()
        } catch (t: Throwable) {
            Log.w(TAG, "Radio call failed: $t")
        }
    }

    private val RadioPlayer.uiband: RadioPlayer.BAND
        get() = getUiband() ?: RadioPlayer.BAND.FM1

    private companion object {
        const val TAG = "RadioController"

        // How many stations a scan stores, as the maker's radio app asks for.
        const val SCAN_STATIONS = 18
        const val FM_MIN_KHZ = 87_500
        const val FM_MAX_KHZ = 108_000
    }
}
