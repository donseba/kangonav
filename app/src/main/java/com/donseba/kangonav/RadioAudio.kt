package com.donseba.kangonav

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * Radio sound, through the maker's own radio service (com.hcn.autoradio, FMPlugService).
 *
 * The unit's tuner (MediaTek mt6627, `ro.hw.radio.chip`, with `ro.mediatek.fm.audio_patch=0`) has no
 * direct path to the speakers: an app has to take the audio focus, switch the unit's source to the
 * tuner and keep copying the tuner input to the output. The maker's service does all of that for
 * any app bound to it (it is exported for that, e.g. for the stock launcher's radio widget), so the
 * launcher binds it for "radio on" instead of re-implementing the audio path. The tuner itself
 * (frequency, seek, scan) is still driven directly through [RadioController].
 *
 * A process-wide object like [MusicPlayer], so the radio keeps playing when the activity is
 * recreated (theme change) and the bottom bar can show it from anywhere.
 */
object RadioAudio {
    private const val TAG = "RadioAudio"
    private const val PACKAGE = "com.hcn.autoradio"
    private const val ACTION = "com.hcn.autoradio.FM_PLUG_SERVICE"
    private const val DESCRIPTOR = "com.hcn.autoradio.IRadioServiceAPI"

    // IRadioServiceAPI transaction numbers, from this firmware's AutoRadio.apk.
    private const val TX_REQUEST_PLAY_AUDIO = 29
    private const val TX_REQUEST_AUDIO_FOCUS = 30
    private const val TX_RELEASE_PLAY_AUDIO = 32

    private var app: Context? = null
    private var binder: IBinder? = null
    private var bound = false
    private var hold: Any? = null // our own audio focus while the radio is paused

    /** Radio sound is on. */
    var playing = false
        private set

    /** The radio is the chosen source (playing or paused by the driver), not the USB music. */
    var selected = false
        private set

    /** Called after [playing] or [selected] changed. */
    var onChange: (() -> Unit)? = null

    fun attach(context: Context) {
        if (app == null) app = context.applicationContext
    }

    /** Whether the unit has the maker's radio service that the sound goes through. */
    fun available(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "Radio service connected: $name")
            binder = service
            // Binding asks for the focus and the tuner source by itself; asking again also covers
            // a reconnect after the service was restarted.
            if (playing) requestSound()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Radio service disconnected")
            binder = null
        }
    }

    /** Turn the radio sound on (pauses other players, as the unit's own radio app does). */
    fun play() {
        val context = app ?: return
        releaseHold()
        playing = true
        selected = true
        if (!bound) {
            bound = runCatching {
                context.bindService(Intent(ACTION).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE)
            }.onFailure { Log.w(TAG, "Binding the radio service failed", it) }.getOrDefault(false)
            Log.i(TAG, "Bind radio service: $bound")
            if (!bound) playing = false
        } else if (binder != null) {
            requestSound()
        }
        onChange?.invoke()
    }

    /**
     * Silence the radio but keep it as the source: hand the unit's source back and take the audio
     * focus ourselves, which the radio service answers by muting (as it does for any other player).
     */
    fun pause() {
        if (!playing) return
        playing = false
        call(TX_RELEASE_PLAY_AUDIO)
        takeHold()
        onChange?.invoke()
    }

    /** Another player (the USB music) took over; its focus request has already muted the radio. */
    fun stoppedByOther() {
        if (!playing && !selected) return
        if (playing) call(TX_RELEASE_PLAY_AUDIO)
        playing = false
        selected = false
        releaseHold()
        onChange?.invoke()
    }

    private fun requestSound() {
        call(TX_REQUEST_AUDIO_FOCUS)
        call(TX_REQUEST_PLAY_AUDIO)
    }

    private fun call(code: Int) {
        val b = binder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            b.transact(code, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Log.w(TAG, "Radio service call $code failed: $t")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    // --- Our own focus while paused ---------------------------------------------------------------

    private val holdListener = AudioManager.OnAudioFocusChangeListener { change ->
        // Someone else (the USB music) took the focus for good: nothing left to hold.
        if (change == AudioManager.AUDIOFOCUS_LOSS) hold = null
    }

    private fun audio(): AudioManager? = app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun takeHold() {
        val am = audio() ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(holdListener)
                    .build()
                am.requestAudioFocus(request)
                hold = request
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(holdListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                hold = holdListener
            }
        }.onFailure { Log.w(TAG, "Could not take the audio focus", it) }
    }

    private fun releaseHold() {
        val h = hold ?: return
        hold = null
        val am = audio() ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && h is AudioFocusRequest) {
                am.abandonAudioFocusRequest(h)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(holdListener)
            }
        }
    }
}
