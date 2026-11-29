package com.donseba.kangonav

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/** The player the audio bar is following right now. */
data class NowPlaying(val packageName: String, val playing: Boolean)

/**
 * The audio bar: shows what is playing and sends play/pause, previous, next and volume.
 *
 * It follows only the source apps ([sources]: the FM and USB apps), in this order: the one that
 * is playing; else the chosen source ([preferredPackage]); else the one used most recently. A
 * player that reports itself to Android (Musicolet) is controlled through its media session. A
 * source app without one, typically the unit's own radio app, gets the media keys sent to it
 * directly. During a call the bar says so instead.
 */
class MediaBar(
    private val activity: Activity,
    private val apps: Apps,
    private val title: TextView,
    private val subtitle: TextView,
    private val playPause: ImageButton,
    private val volumeText: TextView,
    /** The source apps the bar follows, by package, with the name to show ("FM-radio", "USB"). */
    private val sources: () -> Map<String, String> = { emptyMap() },
    /** Package of the source picked last (FM or USB), if any. */
    private val preferredPackage: () -> String? = { null },
    /** Title and subtitle to show instead of the music while a call is going on. */
    private val callText: () -> Pair<String, String>? = { null },
    /** Called whenever the player or its state changes. */
    private val onChange: () -> Unit = {},
) {
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val sessions = activity.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val listener = ComponentName(activity, MediaListenerService::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var listening = false

    /** Source app controlled by sending it media keys, because it has no media session. */
    private var direct: String? = null

    /** Best guess for [direct], which cannot tell us whether it plays. */
    private var directPlaying = false

    /** Source app the user just opened: without a session it is assumed to be playing. */
    private var justOpened: String? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = render()
        override fun onPlaybackStateChanged(state: PlaybackState?) = render()
        override fun onSessionDestroyed() = retarget()
    }

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        target(list.orEmpty())
    }

    fun start() {
        if (hasAccess()) {
            try {
                sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener, mainHandler)
                listening = true
            } catch (e: SecurityException) {
                // Access was just revoked; work without sessions.
            }
        }
        retarget()
        renderVolume()
    }

    fun stop() {
        if (listening) {
            sessions.removeOnActiveSessionsChangedListener(sessionsChanged)
            listening = false
        }
        controller?.unregisterCallback(controllerCallback)
        controller = null
        direct = null
    }

    /** Decides again what the bar controls, e.g. after switching source. */
    fun retarget() = target(activeSessions())

    /**
     * Starts [packageName] playing without opening it, after a restart: a play key sent straight to
     * the app, as a headset button would. Works for apps that listen for media buttons.
     */
    fun playDirect(packageName: String) {
        sendKeyTo(packageName, KeyEvent.KEYCODE_MEDIA_PLAY)
        sourceOpened(packageName)
    }

    /** The user opened [packageName] as source; a radio app without session will be playing now. */
    fun sourceOpened(packageName: String) {
        justOpened = packageName
        if (direct == packageName) directPlaying = true
        retarget()
    }

    fun hasAccess(): Boolean {
        val enabled = Settings.Secure.getString(activity.contentResolver, "enabled_notification_listeners")
            ?: return false
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == listener }
    }

    fun requestAccess() {
        try {
            activity.startActivity(
                Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.access_settings_missing, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Continues [packageName]'s player right here, without opening its screen. Returns false when
     * that app has no media session we can see (not running, or no notification access), so the
     * caller can open the app instead.
     */
    fun resume(packageName: String): Boolean {
        val session = activeSessions().firstOrNull { it.packageName == packageName } ?: return false
        if (!isPlaying(session)) session.transportControls.play()
        attach(session, null)
        return true
    }

    /** Pauses [packageName]'s player if it is playing, e.g. when switching to the radio. */
    fun pause(packageName: String) {
        activeSessions()
            .filter { it.packageName == packageName && isPlaying(it) }
            .forEach { it.transportControls.pause() }
    }

    /**
     * Sends a play key to whichever player Android routes media keys to. With no session running
     * (after a restart) that is the player used last, which then picks up where it left off.
     */
    fun sendPlayKey() {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
    }

    fun nowPlaying(): NowPlaying? {
        controller?.let { return NowPlaying(it.packageName, isPlaying(it)) }
        return direct?.let { NowPlaying(it, directPlaying) }
    }

    fun previous() = send(KeyEvent.KEYCODE_MEDIA_PREVIOUS) { it.transportControls.skipToPrevious() }

    fun next() = send(KeyEvent.KEYCODE_MEDIA_NEXT) { it.transportControls.skipToNext() }

    fun playPause() = send(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
        if (isPlaying(it)) it.transportControls.pause() else it.transportControls.play()
    }

    fun volumeUp() = adjustVolume(AudioManager.ADJUST_RAISE)

    fun volumeDown() = adjustVolume(AudioManager.ADJUST_LOWER)

    fun renderVolume() {
        volumeText.text = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toString()
    }

    private fun adjustVolume(direction: Int) {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        renderVolume()
    }

    private fun send(keyCode: Int, viaSession: (MediaController) -> Unit) {
        val c = controller
        val d = direct
        when {
            c != null -> viaSession(c)
            d != null -> {
                sendKeyTo(d, keyCode)
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                    directPlaying = !directPlaying
                    justOpened = null
                    render()
                }
            }
            else -> {
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }
    }

    /** Media keys straight to one app, the way a headset button reaches it. */
    private fun sendKeyTo(packageName: String, keyCode: Int) {
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            activity.sendBroadcast(
                Intent(Intent.ACTION_MEDIA_BUTTON)
                    .setPackage(packageName)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, keyCode)),
            )
        }
    }

    private fun activeSessions(): List<MediaController> {
        if (!hasAccess()) return emptyList()
        return try {
            sessions.getActiveSessions(listener)
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    private fun target(list: List<MediaController>) {
        val ours = sources().keys
        val players = list.filter { it.packageName in ours }
        players.firstOrNull(::isPlaying)?.let { return attach(it, null) }
        val preferred = preferredPackage()?.takeIf { it in ours }
        if (preferred != null) {
            players.firstOrNull { it.packageName == preferred }?.let { return attach(it, null) }
            return attach(null, preferred)
        }
        attach(players.firstOrNull(), null)
    }

    /** "FM-radio" or "USB" rather than the app's own name. */
    private fun nameOf(packageName: String) = sources()[packageName] ?: apps.labelOf(packageName)

    private fun attach(next: MediaController?, directPackage: String?) {
        if (directPackage != direct) {
            direct = directPackage
            directPlaying = directPackage != null && directPackage == justOpened
        }
        if (next?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(controllerCallback)
            controller = next
            next?.registerCallback(controllerCallback, mainHandler)
        }
        render()
    }

    private fun render() {
        val c = controller
        val d = direct
        val call = callText()
        when {
            call != null -> {
                title.text = call.first
                subtitle.text = call.second
            }
            c != null -> {
                val metadata = c.metadata
                val app = nameOf(c.packageName)
                val song = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                title.text = song?.takeIf { it.isNotBlank() } ?: app
                subtitle.text = when {
                    song.isNullOrBlank() -> ""
                    artist.isNullOrBlank() -> app
                    else -> "$artist · $app"
                }
            }
            d != null -> {
                title.text = nameOf(d)
                if (hasAccess()) subtitle.text = "" else subtitle.setText(R.string.now_playing_off_hint)
            }
            hasAccess() -> {
                title.setText(R.string.nothing_playing)
                subtitle.text = ""
            }
            else -> {
                title.setText(R.string.now_playing_off)
                subtitle.setText(R.string.now_playing_off_hint)
            }
        }
        val playing = if (c != null) isPlaying(c) else d != null && directPlaying
        playPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        onChange()
    }

    private fun isPlaying(c: MediaController) = c.playbackState?.state == PlaybackState.STATE_PLAYING
}
