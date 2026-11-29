package com.donseba.kangonav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * The car's lights as the unit sees them (android.carstatus.CarStatus): one wire, on with side light,
 * dipped beam and main beam alike, so it says lights on or off and not which. The unit has no light
 * sensor, so this is what "dark outside" comes down to. Read every [POLL_MS] while a screen shows it
 * ([start] / [stop]); [on] is null where the unit's framework is missing (emulator, other devices).
 * A change only counts once it has held for [HOLD_MS], so turning the key doesn't flip the screen.
 */
object CarLights {
    private const val TAG = "CarLights"
    private const val POLL_MS = 2_000L
    private const val HOLD_MS = 3_000L

    // Debug builds on an emulator (which has no CarStatus): pretend the lights went on or off with
    //   adb shell am broadcast -a com.donseba.kangonav.TEST_LIGHTS --ez on true
    private const val TEST_LIGHTS = "com.donseba.kangonav.TEST_LIGHTS"

    /** Lights on (true) or off (false); null when the unit can't tell. Kept across screen rebuilds. */
    @Volatile
    var on: Boolean? = null
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var listener: (() -> Unit)? = null
    private var pending: Boolean? = null
    private var pendingSince = 0L
    private var testReceiver: BroadcastReceiver? = null

    // The framework class exists only on the head unit: anything thrown (NoClassDefFoundError
    // included) means "not here". Held as Any and only touched inside try, so no cast to the missing
    // class happens outside it (that crashed on the emulator).
    private val status: Any? by lazy {
        try {
            android.carstatus.CarStatus()
        } catch (t: Throwable) {
            Log.i(TAG, "No car status here: $t")
            null
        }
    }

    /** The lights now, or null when the unit can't tell. */
    private fun read(): Boolean? {
        val s = status ?: return null
        return try {
            (s as android.carstatus.CarStatus).headLightStatus
        } catch (t: Throwable) {
            null
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            read()?.let(::seen)
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** Follow the lights while a screen shows; [onChange] runs (main thread) when they go on or off. */
    fun start(context: Context, onChange: () -> Unit) {
        listener = onChange
        handler.removeCallbacks(poll)
        // The first reading counts at once: the screen should start in the right colours.
        read()?.let { on = it }
        handler.post(poll)
        if (Device.isEmulator && (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 && testReceiver == null) {
            testReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) = set(intent.getBooleanExtra("on", false))
            }.also {
                ContextCompat.registerReceiver(context.applicationContext, it, IntentFilter(TEST_LIGHTS), ContextCompat.RECEIVER_EXPORTED)
            }
        }
    }

    fun stop() {
        handler.removeCallbacks(poll)
        listener = null
        pending = null
    }

    private fun seen(value: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        when {
            value == on -> pending = null
            value != pending -> {
                pending = value
                pendingSince = now
            }
            now - pendingSince >= HOLD_MS -> set(value)
        }
    }

    private fun set(value: Boolean) {
        pending = null
        if (value == on) return
        on = value
        Log.i(TAG, "Lights ${if (value) "on" else "off"}")
        listener?.invoke()
    }
}
