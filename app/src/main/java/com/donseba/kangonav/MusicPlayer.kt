package com.donseba.kangonav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * The launcher's own USB music player: a plain [MediaPlayer] behind a framework [MediaSession], so
 * the now-playing bar and the steering-wheel media keys drive it like any player. The queue is a
 * list of track ids from [MusicDb] (never the tracks themselves, so a big stick costs little
 * memory); the current track is read from the database when it starts.
 *
 * A file that cannot be found is skipped; when its whole stick has gone (unplugged, or a bad
 * contact while driving) the player lets go of it at once — the MediaPlayer is released on a
 * thread of its own, as a read stuck on a vanished USB device must never hold up the screen — and
 * waits: when the same stick comes back it picks up at the same place, playing again if it was.
 * Everything here runs on the main thread except the database and file checks.
 */
object MusicPlayer {
    private const val TAG = "MusicPlayer"
    const val SESSION_TAG = "KangooMusic"
    private const val MAX_FAILURES = 5
    private const val RESUME_WITHIN_MS = 15 * 60 * 1000L

    enum class Repeat { OFF, ALL, ONE }

    data class State(
        val track: Track?,
        val playing: Boolean,
        val index: Int,
        val queueSize: Int,
        val shuffle: Boolean,
        val repeat: Repeat,
        /** Why nothing plays (stick pulled, files unreadable), shown on the Muziek screen; else null. */
        val problem: String? = null,
    )

    /** Called on the main thread whenever the track, play state, queue, shuffle or repeat changes. */
    var onChange: ((State) -> Unit)? = null

    /** A second listener, for the shared now-playing bar (so the Muziek screen can keep [onChange]). */
    var onBarChange: ((State) -> Unit)? = null

    private lateinit var app: Context
    private var session: MediaSession? = null
    private var player: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "music-player") }
    private val releaser = Executors.newSingleThreadExecutor { r -> Thread(r, "music-release") }

    var source: QueueSource = QueueSource.All
        private set
    private var baseIds = LongArray(0)  // the source, in library order
    private var queue = LongArray(0)    // the play order (shuffled or not)
    private var pos = -1                // position within [queue]
    private val gone = HashSet<Long>()  // queued tracks that are not there right now

    /** Bumped whenever the queue's contents or order change, so lists know to reload. */
    var queueVersion = 0
        private set

    /** Bumped whenever the set of queued tracks that are not there changes. */
    var goneVersion = 0
        private set

    private var track: Track? = null
    private var shuffle = false
    private var repeat = Repeat.OFF
    private var playing = false
    private var prepared = false
    private var startWhenReady = false
    private var loadToken = 0
    private var artToken = 0
    private var failures = 0
    private var problem: String? = null
    private var lastPositionMs = 0L
    private var seekWhenReady = 0L

    // Let go of a vanished stick; waiting for it to return.
    private var suspended = false
    private var resumeOnReturn = false
    private var suspendedAt = 0L

    private val pendingPrepare = ArrayList<(Int) -> Unit>()
    private var viaSource = false        // the current player reads through [FileSource]
    private var preferSource = false     // direct file access failed once: read through our process
    private var building = false
    private var loading = false

    val current: Track? get() = track
    val currentId: Long get() = queue.getOrElse(pos) { -1L }
    val positionMs: Long
        get() {
            if (!prepared) return lastPositionMs
            lastPositionMs = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(lastPositionMs)
            return lastPositionMs
        }
    val durationMs: Long get() = runCatching { if (prepared) player?.duration?.toLong() ?: 0L else 0L }.getOrDefault(0L)
    val isReady: Boolean get() = queue.isNotEmpty()

    /** The queue in play order. Read-only for callers; replaced (not changed) when it changes. */
    fun queueIds(): LongArray = queue

    /** Is this queued track there right now? */
    fun isGone(id: Long) = id in gone

    val state: State
        get() = State(track, playing, pos, queue.size, shuffle, repeat, problem)

    private val prefs by lazy { app.getSharedPreferences("music_player", Context.MODE_PRIVATE) }

    /** Creates the media session (idempotent). Call from the service or screen before anything else. */
    fun attach(context: Context) {
        app = context.applicationContext
        if (session != null) return
        MusicLibrary.init(app)
        MusicLibrary.addListener(libraryListener)
        shuffle = prefs.getBoolean("shuffle", false)
        repeat = runCatching { Repeat.valueOf(prefs.getString("repeat", null) ?: "OFF") }.getOrDefault(Repeat.OFF)
        session = MediaSession(app, SESSION_TAG).apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onStop() = pause()
                override fun onSkipToNext() = next(user = true)
                override fun onSkipToPrevious() = prev()
                override fun onSeekTo(posMs: Long) = seekTo(posMs)
            })
            isActive = true
        }
        publishState(PlaybackState.STATE_NONE)
    }

    /**
     * Makes sure there is a queue (paused): the last one played, else the whole library. When the
     * library is still empty it waits for the first scan. [onDone] gets the queue size.
     */
    fun prepareQueue(onDone: ((Int) -> Unit)? = null) {
        if (queue.isNotEmpty()) { onDone?.invoke(queue.size); return }
        onDone?.let { pendingPrepare += it }
        if (building) return
        building = true
        val src = QueueSource.fromKey(prefs.getString("source", null))
        val lastId = prefs.getLong("track", -1L)
        val lastPos = prefs.getLong("pos", 0L)
        work.execute {
            var s = src
            var ids = MusicLibrary.db.ids(s, presentOnly = true)
            if (ids.isEmpty() && s != QueueSource.All) {
                s = QueueSource.All
                ids = MusicLibrary.db.ids(s, presentOnly = true)
            }
            main.post {
                building = false
                if (queue.isEmpty() && ids.isNotEmpty()) {
                    setQueue(s, ids, lastId)
                    if (currentId == lastId) seekWhenReady = lastPos
                    load(startNow = false)
                }
                if (queue.isNotEmpty() || MusicLibrary.status.scannedOnce) finishPrepare()
                notifyChange()
            }
        }
    }

    private fun finishPrepare() {
        val calls = pendingPrepare.toList()
        pendingPrepare.clear()
        calls.forEach { it(queue.size) }
    }

    /** Plays [source] (a folder, the favourites, everything) starting at track [startId] (or the top). */
    fun playSource(source: QueueSource, startId: Long = -1L) {
        work.execute {
            val ids = MusicLibrary.db.ids(source, presentOnly = true)
            main.post {
                if (ids.isEmpty()) return@post
                setQueue(source, ids, startId)
                failures = 0
                clearSuspend()
                load(startNow = true)
                notifyChange()
            }
        }
    }

    /** Plays the given row of the current queue (what [queueIds] returns, in play order). */
    fun playQueuePosition(position: Int) {
        if (position < 0 || position >= queue.size) return
        if (queue[position] in gone) return
        pos = position
        failures = 0
        clearSuspend()
        load(startNow = true)
    }

    fun play() {
        if (queue.isEmpty()) {
            prepareQueue { n -> if (n > 0) play() }
            return
        }
        failures = 0
        if (loading) {
            startWhenReady = true
            return
        }
        if (suspended || track == null || currentId in gone || (!prepared && player == null)) {
            // Nothing loaded (stick was pulled, or never started): start the current or next track.
            val p = if (currentId in gone) nextPresent(pos, forward = true, wrap = true) else pos.coerceAtLeast(0)
            if (p < 0) {
                problem = problem ?: app.getString(R.string.music_none_here)
                notifyChange()
                return
            }
            if (p != pos) seekWhenReady = 0
            else if (suspended) seekWhenReady = lastPositionMs
            pos = p
            clearSuspend()
            load(startNow = true)
            return
        }
        if (!requestFocus()) return
        if (!prepared) {
            startWhenReady = true
            return
        }
        runCatching { player?.start() }
        playing = true
        publishState(PlaybackState.STATE_PLAYING)
        notifyChange()
        scheduleSave()
    }

    fun pause() {
        if (prepared && playing) runCatching { player?.pause() }
        playing = false
        startWhenReady = false
        publishState(PlaybackState.STATE_PAUSED)
        notifyChange()
        save()
    }

    fun playPause() = if (playing) pause() else play()

    fun next(user: Boolean) {
        if (queue.isEmpty()) return
        val start = playing || startWhenReady || user
        if (user) failures = 0
        val p = when {
            repeat == Repeat.ONE && !user && currentId !in gone -> pos
            else -> nextPresent(pos + 1, forward = true, wrap = repeat != Repeat.OFF || user)
        }
        if (p < 0) {
            val first = if (!user) nextPresent(0, forward = true, wrap = false) else -1
            if (first >= 0) {
                // End of the queue (repeat off): back to the top, paused, so play starts it again.
                pos = first
                seekWhenReady = 0
                load(startNow = false)
            } else {
                // Nothing left that is there.
                pause()
            }
            return
        }
        pos = p
        seekWhenReady = 0
        clearSuspend()
        load(startNow = start)
    }

    fun prev() {
        if (queue.isEmpty()) return
        if (prepared && positionMs > 3000) { seekTo(0); return }
        val p = nextPresent(pos - 1, forward = false, wrap = true)
        if (p < 0) return
        pos = p
        failures = 0
        seekWhenReady = 0
        clearSuspend()
        load(startNow = playing || startWhenReady)
    }

    fun seekTo(ms: Long) {
        if (prepared) {
            runCatching { player?.seekTo(ms.toInt()) }
            lastPositionMs = ms
            publishState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED)
        }
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        val cur = currentId
        queue = if (shuffle) shuffled(baseIds, cur) else baseIds.copyOf()
        pos = if (cur >= 0) queue.indexOf(cur) else if (queue.isEmpty()) -1 else 0
        queueVersion++
        prefs.edit().putBoolean("shuffle", shuffle).apply()
        notifyChange()
    }

    fun cycleRepeat() {
        repeat = when (repeat) {
            Repeat.OFF -> Repeat.ALL
            Repeat.ALL -> Repeat.ONE
            Repeat.ONE -> Repeat.OFF
        }
        prefs.edit().putString("repeat", repeat.name).apply()
        notifyChange()
    }

    // ===== Queue =====

    private fun setQueue(src: QueueSource, ids: LongArray, startId: Long) {
        source = src
        baseIds = ids
        queue = if (shuffle) shuffled(ids, startId) else ids.copyOf()
        pos = queue.indexOf(startId).takeIf { it >= 0 } ?: if (queue.isEmpty()) -1 else 0
        gone.clear()
        goneVersion++
        queueVersion++
    }

    /** [first] (when given) leads, the rest in random order. */
    private fun shuffled(ids: LongArray, first: Long): LongArray {
        val rest = ids.filter { it != first }.shuffled()
        return if (first >= 0 && ids.contains(first)) (listOf(first) + rest).toLongArray() else rest.toLongArray()
    }

    /** The next position from [from] whose track is there, or -1. */
    private fun nextPresent(from: Int, forward: Boolean, wrap: Boolean): Int {
        val n = queue.size
        if (n == 0) return -1
        var p = from
        repeat(n) {
            if (p >= n) { if (!wrap) return -1; p = 0 }
            if (p < 0) { if (!wrap) return -1; p = n - 1 }
            if (queue[p] !in gone) return p
            p += if (forward) 1 else -1
        }
        return -1
    }

    /** A scan finished: take in tracks that appeared (or came back) and drop those that are gone. */
    private fun rebuildFromLibrary() {
        if (queue.isEmpty()) return
        val src = source
        work.execute {
            val ids = MusicLibrary.db.ids(src, presentOnly = true)
            main.post { if (src == source) mergeQueue(ids) }
        }
    }

    private fun mergeQueue(ids: LongArray) {
        if (ids.contentEquals(baseIds) && gone.isEmpty()) return
        // Waiting for a pulled stick and nothing else to play: keep the queue for its return.
        if (suspended && ids.isEmpty()) return
        val cur = currentId
        baseIds = ids
        queue = if (shuffle) {
            val present = ids.toHashSet()
            val kept = queue.filter { it in present }
            val keptSet = kept.toHashSet()
            (kept + ids.filter { it !in keptSet }.shuffled()).toLongArray()
        } else {
            ids.copyOf()
        }
        gone.clear()
        goneVersion++
        queueVersion++
        pos = queue.indexOf(cur)
        if (pos < 0) {
            if (prepared && !suspended && cur >= 0) {
                // Still playing a file that has just left the library: keep it until it ends.
                queue = longArrayOf(cur) + queue
                pos = 0
            } else if (queue.isEmpty()) {
                stopEmpty()
            } else {
                // The current track is not there any more (another stick): start at the top, paused.
                pos = 0
                clearSuspend()
                seekWhenReady = 0
                load(startNow = false)
            }
        }
        notifyChange()
    }

    private fun stopEmpty() {
        loadToken++
        loading = false
        releasePlayer()
        playing = false
        pos = -1
        track = null
        clearSuspend()
        publishState(PlaybackState.STATE_STOPPED)
        session?.setMetadata(null)
    }

    // ===== Loading =====

    private fun load(startNow: Boolean) {
        val id = queue.getOrElse(pos) { return }
        val token = ++loadToken
        releasePlayer()
        startWhenReady = startNow
        playing = false
        loading = true
        notifyChange()
        work.execute {
            val t = runCatching { MusicLibrary.db.track(id) }.getOrNull()
            val there = t != null && !t.removed && File(t.path).let { it.isFile && it.canRead() }
            main.post {
                if (token != loadToken) return@post
                loading = false
                if (t != null) track = t
                if (!there) unplayable(id, t, startNow) else startPlayer(t!!, token, preferSource)
            }
        }
    }

    private fun startPlayer(t: Track, token: Int, throughSource: Boolean) {
        problem = null
        publishMetadata(t)
        val mp = MediaPlayer()
        player = mp
        viaSource = throughSource
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        mp.setOnPreparedListener {
            if (token != loadToken) return@setOnPreparedListener
            prepared = true
            if (pendingPreferSource && viaSource) preferSource = true
            pendingPreferSource = false
            if (seekWhenReady > 0) {
                runCatching { mp.seekTo(seekWhenReady.toInt()) }
                lastPositionMs = seekWhenReady
                seekWhenReady = 0
            } else {
                lastPositionMs = 0
            }
            save()
            if (startWhenReady) play() else { publishState(PlaybackState.STATE_PAUSED); notifyChange() }
        }
        mp.setOnCompletionListener {
            if (token != loadToken) return@setOnCompletionListener
            failures = 0
            next(user = false)
        }
        mp.setOnErrorListener { _, what, extra ->
            Log.w(TAG, "MediaPlayer error $what/$extra on ${t.path}")
            main.post { if (token == loadToken) playbackFailed(t) }
            true
        }
        try {
            if (throughSource && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                mp.setDataSource(FileSource(t.path))
            } else {
                mp.setDataSource(t.path)
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "Cannot open ${t.path}: $e")
            main.post { if (token == loadToken) playbackFailed(t) }
        }
        notifyChange()
    }

    /** The MediaPlayer gave up on [t]: a vanished file means its stick went; else skip a bad file. */
    private fun playbackFailed(t: Track) {
        val wasStarting = playing || startWhenReady
        val wasPrepared = prepared
        val triedSource = viaSource
        releasePlayer()
        playing = false
        val token = loadToken
        work.execute {
            val there = File(t.path).let { it.isFile && it.canRead() }
            main.post {
                if (token != loadToken) return@post
                when {
                    !there -> unplayable(t.id, t, wasStarting)
                    // The media server may not be allowed to read the stick itself (SELinux on some
                    // firmware, and on the emulator): we can, so feed it the file from here.
                    !triedSource && !wasPrepared && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        Log.i(TAG, "Retrying ${t.path} through our own process")
                        startWhenReady = wasStarting
                        val next = ++loadToken
                        startPlayer(t, next, throughSource = true)
                        // Remember it once that works (see onPrepared), so later tracks go straight there.
                        pendingPreferSource = true
                    }
                    else -> skipBad(t, wasStarting)
                }
            }
        }
    }

    private var pendingPreferSource = false

    /** [id] is not there: if its whole volume has gone, wait for it; otherwise skip to the next track. */
    private fun unplayable(id: Long, t: Track?, start: Boolean) {
        if (gone.add(id)) goneVersion++
        if (t == null) { skipBad(null, start); return }
        val token = loadToken
        work.execute {
            val volumeGone = MusicLibrary.reportMissing(t.path)
            main.post {
                if (token != loadToken) return@post
                if (volumeGone) {
                    // MusicLibrary now reports VOLUME_GONE; make sure we hold still even if not.
                    suspend(start)
                } else {
                    skipBad(t, start)
                }
            }
        }
    }

    private fun skipBad(t: Track?, start: Boolean) {
        failures++
        if (failures >= MAX_FAILURES) {
            Log.w(TAG, "$failures tracks in a row failed; stopping")
            problem = app.getString(R.string.music_cannot_play)
            playing = false
            startWhenReady = false
            publishState(PlaybackState.STATE_PAUSED)
            notifyChange()
            return
        }
        val p = nextPresent(pos + 1, forward = true, wrap = repeat != Repeat.OFF)
        if (p < 0) {
            problem = app.getString(R.string.music_none_here)
            playing = false
            publishState(PlaybackState.STATE_PAUSED)
            notifyChange()
            return
        }
        pos = p
        seekWhenReady = 0
        load(startNow = start)
    }

    // ===== A stick that vanishes and returns =====

    private val libraryListener = MusicLibrary.Listener { event, root ->
        when (event) {
            MusicLibrary.Event.VOLUME_GONE -> {
                val t = track
                if (root != null && t != null && t.path.startsWith("$root/") && !suspended) {
                    suspend(playing || startWhenReady)
                }
            }
            MusicLibrary.Event.CHANGED -> refreshFromLibrary()
            MusicLibrary.Event.SCANNED -> if (queue.isEmpty()) prepareQueue() else rebuildFromLibrary()
            MusicLibrary.Event.STATUS -> Unit
        }
    }

    /** Let go of the stick now: release the player (on its own thread) and wait for it to return. */
    private fun suspend(wasPlaying: Boolean) {
        Log.i(TAG, "Track's volume is gone; waiting for it (was playing: $wasPlaying)")
        loadToken++
        loading = false
        releasePlayer(readPosition = false)
        playing = false
        startWhenReady = false
        suspended = true
        resumeOnReturn = wasPlaying
        suspendedAt = SystemClock.elapsedRealtime()
        problem = app.getString(R.string.music_usb_gone)
        abandonFocus()
        publishState(PlaybackState.STATE_PAUSED, lastPositionMs)
        notifyChange()
        save()
    }

    private fun clearSuspend() {
        if (suspended) problem = null
        suspended = false
        resumeOnReturn = false
    }

    /** Tags, covers or presence changed: refresh what is gone, the current track, and maybe resume. */
    private fun refreshFromLibrary() {
        if (queue.isEmpty()) return
        val ids = queue
        val id = currentId
        work.execute {
            val g = runCatching { MusicLibrary.db.goneAmong(ids) }.getOrDefault(HashSet())
            val t = if (id >= 0) runCatching { MusicLibrary.db.track(id) }.getOrNull() else null
            val back = t != null && !t.removed && File(t.path).isFile
            main.post {
                if (ids !== queue) return@post
                if (g != gone) {
                    gone.clear()
                    gone.addAll(g)
                    goneVersion++
                }
                if (t != null && id == currentId) {
                    val before = track
                    track = t
                    if (before != null && (before.title != t.title || before.artist != t.artist ||
                            before.album != t.album || before.cover != t.cover)
                    ) {
                        publishMetadata(t)
                    }
                }
                if (suspended && back && id == currentId) resumeAfterReturn()
                notifyChange()
            }
        }
    }

    private fun resumeAfterReturn() {
        val recent = SystemClock.elapsedRealtime() - suspendedAt < RESUME_WITHIN_MS
        // Another player (the radio, a phone app) took over meanwhile: then just get ready.
        val start = resumeOnReturn && recent && !audio.isMusicActive
        Log.i(TAG, "The stick is back; resuming at ${lastPositionMs / 1000}s (play: $start)")
        clearSuspend()
        seekWhenReady = lastPositionMs
        load(startNow = start)
    }

    // ===== Player plumbing =====

    /** Releases the MediaPlayer on its own thread: a read stuck on a vanished stick can block it. */
    private fun releasePlayer(readPosition: Boolean = true) {
        val old = player ?: run { prepared = false; return }
        if (prepared && readPosition) lastPositionMs = runCatching { old.currentPosition.toLong() }.getOrDefault(lastPositionMs)
        player = null
        prepared = false
        old.setOnPreparedListener(null)
        old.setOnCompletionListener(null)
        old.setOnErrorListener(null)
        releaser.execute { runCatching { old.release() } }
    }

    private fun publishMetadata(track: Track) {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist ?: "")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, track.album ?: "")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.durationMs)
        session?.setMetadata(builder.build())

        val token = ++artToken
        work.execute {
            val art = runCatching { MusicLibrary.artFor(track) }.getOrNull()
            if (art != null) main.post {
                if (token == artToken && currentId == track.id) {
                    session?.setMetadata(builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art).build())
                }
            }
        }
    }

    private fun publishState(state: Int, position: Long = positionMs) {
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, position, 1f)
                .build(),
        )
    }

    private fun notifyChange() {
        val s = state
        onChange?.invoke(s)
        onBarChange?.invoke(s)
    }

    // --- remembering where we were, so a restart of the unit picks up there ---

    private fun save() {
        if (!::app.isInitialized) return
        val id = currentId
        if (id < 0) return
        prefs.edit()
            .putString("source", source.key())
            .putLong("track", id)
            .putLong("pos", if (prepared) positionMs else lastPositionMs)
            .apply()
    }

    private val saveTick = object : Runnable {
        override fun run() {
            if (!playing) return
            save()
            main.postDelayed(this, 15_000)
        }
    }

    private fun scheduleSave() {
        main.removeCallbacks(saveTick)
        main.postDelayed(saveTick, 15_000)
    }

    // --- audio focus ---

    private var focusRequest: AudioFocusRequest? = null
    private val audio get() = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> { resumeOnReturn = false; pause() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
            // Down to Settings > Navigatie > Muziek tijdens stem while the voice speaks.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> runCatching {
                val level = Apps(app).navDuckLevel.coerceIn(0, 100) / 100f
                player?.setVolume(level, level)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                runCatching { player?.setVolume(1f, 1f) }
                if (!playing && prepared) play()
            }
        }
    }

    private fun requestFocus(): Boolean {
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                // Not that it pauses: this keeps Android from ducking by itself, so the duck
                // arrives here and uses the level from Settings.
                .setWillPauseWhenDucked(true)
                .build()
            focusRequest = req
            audio.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audio.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audio.abandonAudioFocus(focusListener)
            }
        }
    }
}

/**
 * Serves a file to the MediaPlayer from this process, for when the media server may not open files
 * on the stick itself. Reads stop with an error (not a hang of the screen) once the stick is gone.
 */
@android.annotation.TargetApi(Build.VERSION_CODES.M)
private class FileSource(path: String) : android.media.MediaDataSource() {
    private val file = java.io.RandomAccessFile(path, "r")

    override fun getSize(): Long = runCatching { file.length() }.getOrDefault(-1L)

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = try {
        if (position >= file.length()) {
            -1
        } else {
            file.seek(position)
            file.read(buffer, offset, size)
        }
    } catch (e: java.io.IOException) {
        -1
    }

    override fun close() {
        runCatching { file.close() }
    }
}
