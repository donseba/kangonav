package com.donseba.kangonav

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The source button on the steering wheel (Settings > Geluid > Stuurwiel).
 *
 * The wheel's buttons go to the unit's MCU. The maker's MCU service (com.hcn.mediaservice) passes
 * the source button on as the broadcast [ACTION], and the maker's com.hcn.autosource answers it
 * with its source carousel. As read from this firmware's apps (2026-11-28), the broadcast asks no
 * permission and names no receiver, so the launcher hears it too.
 *
 * The launcher always notes when it heard the button; Settings shows that, so it can be checked on
 * the unit without adb. Once the driver lets it take over, the launcher switches between FM and
 * USB itself, like the now-playing bar, and switches off the unit's answer. Only that one receiver
 * of com.hcn.autosource goes off, so the carousel stays away and the rest of that app is left alone.
 */
object SourceKey {
    private const val TAG = "SourceKey"
    const val ACTION = "android.intent.action.KSRC_BUTTON"
    private val UNIT_RECEIVER = ComponentName("com.hcn.autosource", "com.hcn.autosource.KSrcIntentReceiver")
    private const val PREFS = "source_key"
    private const val KEY_SEEN = "seen"
    private const val KEY_EXTRAS = "extras"
    private const val KEY_COUNT = "count"

    // A press may arrive twice (down and up, or a repeat); one switch per press.
    private const val DEBOUNCE_MS = 700L

    // How long the USB music gets to start before "no music on USB" is shown.
    private const val CHECK_MS = 2500L

    private var registered = false
    private var lastHandled = 0L
    private val main = Handler(Looper.getMainLooper())

    /** Called on the main thread each time the button is heard (Settings shows it at once). */
    var onSeen: (() -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION) return
            val app = context.applicationContext
            note(app, intent)
            onSeen?.invoke()
            if (!Apps(app).sourceKey) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastHandled < DEBOUNCE_MS) return
            lastHandled = now
            next(app)
        }
    }

    /** Listens for the button for as long as the launcher's process runs (started by KangooApp). */
    fun listen(context: Context) {
        if (registered) return
        val app = context.applicationContext
        registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
            true
        }.onFailure { Log.w(TAG, "can't listen for the source button", it) }.getOrDefault(false)
        // The unit's answer stays off while the launcher has taken over; a firmware update may have
        // switched it on again.
        if (Apps(app).sourceKey) setUnitAnswer(app, on = false)
    }

    /** The driver's choice in Settings: the launcher switches the source itself (true), or the unit does. */
    fun setTakeOver(context: Context, takeOver: Boolean) {
        Apps(context).sourceKey = takeOver
        setUnitAnswer(context, on = !takeOver)
    }

    /** Whether the unit has its own answer to the button (com.hcn.autosource's carousel). */
    fun unitPresent(context: Context): Boolean =
        runCatching { context.packageManager.getReceiverInfo(UNIT_RECEIVER, PackageManager.MATCH_DISABLED_COMPONENTS) }.isSuccess

    /** Whether the unit's answer is on; null when the unit has none. */
    fun unitAnswerOn(context: Context): Boolean? {
        if (!unitPresent(context)) return null
        return context.packageManager.getComponentEnabledSetting(UNIT_RECEIVER) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    // Switches com.hcn.autosource's receiver for the button on or off. Needs the firmware's key
    // (CHANGE_COMPONENT_ENABLED_STATE, see SystemRights), as Cleanup does.
    private fun setUnitAnswer(context: Context, on: Boolean): Boolean {
        if (!unitPresent(context)) return false
        return runCatching {
            context.packageManager.setComponentEnabledSetting(
                UNIT_RECEIVER,
                if (on) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
            true
        }.onFailure { Log.w(TAG, "can't switch the unit's source carousel ${if (on) "on" else "off"}", it) }.getOrDefault(false)
    }

    /** Remembers when the button was heard and what came with it (for Settings and the diagnostics export). */
    private fun note(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val extras = intent.extras?.let { b -> b.keySet().sorted().joinToString(", ") { "$it=${b.get(it)}" } }.orEmpty()
        val prefs = prefs(context)
        prefs.edit()
            .putLong(KEY_SEEN, System.currentTimeMillis())
            .putString(KEY_EXTRAS, extras)
            .putInt(KEY_COUNT, prefs.getInt(KEY_COUNT, 0) + 1)
            .apply()
        Log.i(TAG, "source button heard ($extras)")
    }

    /** When the button was last heard (milliseconds since 1970), or null. */
    fun lastSeen(context: Context): Long? = prefs(context).getLong(KEY_SEEN, 0L).takeIf { it > 0 }

    /** One line for the diagnostics export. */
    fun report(context: Context): String {
        val prefs = prefs(context)
        val seen = lastSeen(context)?.let { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(it)) } ?: "nooit"
        val extras = prefs.getString(KEY_EXTRAS, null)?.takeIf { it.isNotEmpty() }?.let { ", extras: $it" }.orEmpty()
        val unit = when (unitAnswerOn(context)) {
            null -> "afwezig"
            true -> "aan"
            false -> "uit"
        }
        return "Bronknop stuur ($ACTION): ${prefs.getInt(KEY_COUNT, 0)}x gehoord, laatst $seen$extras; " +
            "launcher neemt over: ${Apps(context).sourceKey}; bronkiezer van de unit (com.hcn.autosource): $unit"
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The next source, the way the now-playing bar sees them: when the radio is the chosen source,
     * the USB music; otherwise the radio, or the USB music when there is no radio.
     */
    private fun next(context: Context) {
        RadioAudio.attach(context)
        MusicPlayer.attach(context)
        val radio = RadioAudio.available(context) || Device.isEmulator
        if (RadioAudio.selected || !radio) toMusic(context) else toRadio(context)
    }

    private fun toRadio(context: Context) {
        MusicPlayer.pause()
        RadioAudio.play()
        toast(context, R.string.source_key_radio)
    }

    // The music takes the audio focus, which mutes the radio. The radio is only let go once the
    // music really plays, so a missing stick never leaves the car silent.
    private fun toMusic(context: Context) {
        runCatching { MusicService.start(context) }.onFailure {
            // Android 12+ may refuse a foreground service from the background; the player alone will do.
            Log.w(TAG, "music service not started", it)
            MusicPlayer.play()
        }
        toast(context, R.string.source_key_usb)
        main.postDelayed({
            if (MusicPlayer.state.playing) RadioAudio.stoppedByOther() else toast(context, R.string.source_key_no_usb)
        }, CHECK_MS)
    }

    private fun toast(context: Context, text: Int) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}
