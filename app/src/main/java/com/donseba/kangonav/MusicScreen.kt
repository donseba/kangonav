package com.donseba.kangonav

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The Muziek screen: the launcher's own USB player UI, bound to [MusicPlayer] and [MusicLibrary].
 *
 * The right-hand list never touches the stick: the queue and the folders come from the music
 * database, and the list is a recycling [ListView] that only builds the rows on screen and reads
 * their tracks a page at a time, so a folder of hundreds of songs opens at once. Under
 * "USB-mappen" a folder opens into its tracks (tap one to play the folder from there), with the
 * favourites on top and "Opnieuw scannen" to look at the sticks again.
 *
 * On the emulator with no music at all it shows a set of demo tracks, so the screen is complete to
 * look at — tapping then no-ops, like the radio without a tuner.
 */
class MusicScreen(private val root: View, private val activity: Activity) {

    private enum class Mode { PLAYLIST, FOLDERS, FOLDER }

    private val ctx = root.context
    private val density = ctx.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "music-screen") }
    private val accent = TypedValue().let { tv ->
        activity.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }

    private val title = root.findViewById<TextView>(R.id.musicTitle)
    private val artist = root.findViewById<TextView>(R.id.musicArtist)
    private val album = root.findViewById<TextView>(R.id.musicAlbum)
    private val art = root.findViewById<ImageView>(R.id.musicArt)
    private val artNote = root.findViewById<ImageView>(R.id.musicArtNote)
    private val seek = root.findViewById<SeekBar>(R.id.musicSeek)
    private val elapsed = root.findViewById<TextView>(R.id.musicElapsed)
    private val total = root.findViewById<TextView>(R.id.musicTotal)
    private val playPause = root.findViewById<ImageButton>(R.id.musicPlayPause)
    private val repeatBtn = root.findViewById<ImageView>(R.id.musicRepeat)
    private val shuffleBtn = root.findViewById<ImageView>(R.id.musicShuffle)
    private val listCard = root.findViewById<View>(R.id.musicListCard)
    private val tabPlaylist = root.findViewById<TextView>(R.id.musicTabPlaylist)
    private val tabFolders = root.findViewById<TextView>(R.id.musicTabFolders)
    private val list = root.findViewById<ListView>(R.id.musicList)
    private val listEmpty = root.findViewById<TextView>(R.id.musicListEmpty)
    private val listBack = root.findViewById<ImageView>(R.id.musicListBack)
    private val listTitle = root.findViewById<TextView>(R.id.musicListTitle)
    private val listAction = root.findViewById<TextView>(R.id.musicListAction)

    private val demoTracks = listOf(
        Track(-1, "", "Kangoo Blues", "Demo Band", "Road Stories", 245_000),
        Track(-2, "", "Summer Drive", "The Travellers", null, 207_000),
        Track(-3, "", "Coastline", "Blue Horizon", null, 258_000),
        Track(-4, "", "Open Road", "Road Stories", null, 232_000),
        Track(-5, "", "Sunset Avenue", "The Navigators", null, 261_000),
    )

    private var mode = Mode.PLAYLIST
    private var openSource: QueueSource? = null  // the folder (or favourites) open under USB-mappen
    private var foldersScroll = 0
    private var userSeeking = false
    private var artToken = 0
    private var artKey = ""
    private var lastQueueVersion = -1
    private var lastIndex = -2
    private var lastGoneVersion = -1
    private var lastHide = false
    private var lastListTouch = 0L
    private var destroyed = false

    // Rows are read from the database a page at a time and kept in a small cache.
    private val cache = LruCache<Long, Track>(300)
    private val loadingIds = HashSet<Long>()
    private var cacheGeneration = 0

    private val tracks = TrackAdapter()
    private val folders = FolderAdapter()

    private val demoMode get() =
        Device.isEmulator && !MusicPlayer.isReady && MusicLibrary.status.scannedOnce && MusicLibrary.status.present == 0

    private val libraryListener = MusicLibrary.Listener { event, _ ->
        if (destroyed) return@Listener
        when (event) {
            MusicLibrary.Event.CHANGED -> {
                invalidateRows()
                reloadList()
            }
            MusicLibrary.Event.STATUS, MusicLibrary.Event.SCANNED -> {
                renderBar()
                if (mode == Mode.FOLDERS) reloadList()
                if (demoMode != (lastQueueVersion == DEMO)) render(MusicPlayer.state)
            }
            MusicLibrary.Event.VOLUME_GONE -> Unit // CHANGED follows once the tracks are flagged
        }
    }

    private val playerListener: (MusicPlayer.State) -> Unit = { s -> root.post { render(s) } }

    // Settings > Weergave > Muziek, changed while the launcher runs.
    private val settings = Apps(activity)
    private val hideMissing get() = settings.musicHideMissing
    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (destroyed) return@OnSharedPreferenceChangeListener
        when (key) {
            Apps.KEY_MUSIC_HIDE_MISSING -> { invalidateRows(); show(mode) }
            Apps.KEY_MUSIC_COVERS -> { artKey = ""; render(MusicPlayer.state) }
        }
    }

    init {
        MusicPlayer.attach(activity)

        root.findViewById<View>(R.id.musicPrev).setOnClickListener { if (!demoMode) MusicPlayer.prev() }
        root.findViewById<View>(R.id.musicNext).setOnClickListener { if (!demoMode) MusicPlayer.next(user = true) }
        playPause.setOnClickListener {
            when {
                demoMode -> Unit
                MusicPlayer.isReady -> MusicPlayer.playPause()
                else -> MusicService.start(activity)
            }
        }
        repeatBtn.setOnClickListener { if (!demoMode) MusicPlayer.cycleRepeat() }
        shuffleBtn.setOnClickListener { if (!demoMode) MusicPlayer.toggleShuffle() }
        root.findViewById<View>(R.id.musicQueueToggle).setOnClickListener {
            listCard.visibility = if (listCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        tabPlaylist.setOnClickListener { show(Mode.PLAYLIST) }
        tabFolders.setOnClickListener {
            // Tapping the folders tab again goes back up from an open folder.
            show(if (mode == Mode.PLAYLIST && openSource != null) Mode.FOLDER else Mode.FOLDERS)
        }
        listBack.setOnClickListener { show(Mode.FOLDERS) }
        listAction.setOnClickListener { onListAction() }

        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) {
                if (state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) lastListTouch = SystemClock.elapsedRealtime()
            }
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
        })

        // Colours come from the custom seek_track / seek_thumb drawables (which follow the accent).
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) elapsed.text = time(progress * 1000L)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                if (!demoMode) MusicPlayer.seekTo(sb.progress * 1000L)
            }
        })

        MusicPlayer.onChange = playerListener
        MusicLibrary.addListener(libraryListener)
        settings.listen(settingsListener)
        MusicLibrary.ensureScanned()
        MusicPlayer.prepareQueue()

        show(Mode.PLAYLIST)
        render(MusicPlayer.state)
        startTicker()
    }

    /** The activity is going away (theme change, restart): stop listening, so it is not kept alive. */
    fun destroy() {
        destroyed = true
        MusicLibrary.removeListener(libraryListener)
        settings.unlisten(settingsListener)
        if (MusicPlayer.onChange === playerListener) MusicPlayer.onChange = null
        main.removeCallbacksAndMessages(null)
        io.shutdown()
    }

    /** Runs [block] on this screen's background thread, unless the screen is gone. */
    private fun bg(block: () -> Unit) {
        if (destroyed) return
        runCatching { io.execute(block) }
    }

    // ===== Modes: queue, folder list, one folder =====

    private fun show(which: Mode) {
        if (mode == Mode.FOLDERS && which != Mode.FOLDERS) foldersScroll = list.firstVisiblePosition
        mode = which
        val playlist = which == Mode.PLAYLIST
        tabPlaylist.isSelected = playlist
        tabFolders.isSelected = !playlist
        tabPlaylist.setTextColor(onToggle(playlist))
        tabFolders.setTextColor(onToggle(!playlist))
        when (which) {
            Mode.PLAYLIST -> {
                list.adapter = tracks
                lastQueueVersion = -1
                syncQueue(scrollToCurrent = true)
            }
            Mode.FOLDERS -> {
                list.adapter = folders
                reloadList()
                list.setSelection(foldersScroll)
            }
            Mode.FOLDER -> {
                list.adapter = tracks
                tracks.ids = LongArray(0)
                tracks.positions = null
                tracks.notifyDataSetChanged()
                reloadList(scrollToCurrent = true)
            }
        }
        renderBar()
        renderEmpty()
    }

    /** Re-reads what the current mode lists (off the main thread), keeping the scroll position. */
    private fun reloadList(scrollToCurrent: Boolean = false) {
        when (mode) {
            Mode.PLAYLIST -> {
                if (demoMode) syncQueue(false) else tracks.notifyDataSetChanged()
            }
            Mode.FOLDERS -> {
                val gen = ++folders.generation
                val hide = hideMissing
                bg {
                    val rows = runCatching { MusicLibrary.db.folders() }.getOrDefault(emptyList())
                        .let { all -> if (hide) all.filter { it.present > 0 } else all }
                    val favs = runCatching { MusicLibrary.db.favouriteCount(presentOnly = hide) }.getOrDefault(0)
                    main.post {
                        if (destroyed || gen != folders.generation) return@post
                        folders.rows = rows
                        folders.favourites = favs
                        folders.notifyDataSetChanged()
                        renderEmpty()
                    }
                }
            }
            Mode.FOLDER -> {
                val src = openSource ?: return
                val hide = hideMissing
                bg {
                    // Removed tracks are listed too (greyed), so a pulled stick still shows what was
                    // on it — unless Settings says to hide them.
                    val ids = runCatching { MusicLibrary.db.ids(src, presentOnly = hide) }.getOrDefault(LongArray(0))
                    main.post {
                        if (destroyed || mode != Mode.FOLDER || openSource != src) return@post
                        if (!ids.contentEquals(tracks.ids)) {
                            tracks.ids = ids
                        }
                        tracks.notifyDataSetChanged()
                        if (scrollToCurrent) {
                            val i = ids.indexOf(MusicPlayer.currentId)
                            list.setSelection(if (i > 2) i - 2 else 0)
                        }
                        renderBar()
                        renderEmpty()
                    }
                }
            }
        }
    }

    /** The playlist shows the player's queue; follow it when it changes. */
    private fun syncQueue(scrollToCurrent: Boolean) {
        if (mode != Mode.PLAYLIST) return
        if (demoMode) {
            demoTracks.forEach { cache.put(it.id, it) }
            tracks.ids = demoTracks.map { it.id }.toLongArray()
            tracks.positions = null
            lastQueueVersion = DEMO
            tracks.notifyDataSetChanged()
            renderEmpty()
            return
        }
        val s = MusicPlayer.state
        val hide = hideMissing
        if (MusicPlayer.queueVersion != lastQueueVersion || hide != lastHide ||
            (hide && MusicPlayer.goneVersion != lastGoneVersion)
        ) {
            lastQueueVersion = MusicPlayer.queueVersion
            lastGoneVersion = MusicPlayer.goneVersion
            lastHide = hide
            val queue = MusicPlayer.queueIds()
            if (hide) {
                // Only what is there; each row remembers its place in the queue.
                val positions = queue.indices.filter { !MusicPlayer.isGone(queue[it]) }.toIntArray()
                tracks.positions = positions
                tracks.ids = LongArray(positions.size) { queue[positions[it]] }
            } else {
                tracks.positions = null
                tracks.ids = queue
            }
            tracks.notifyDataSetChanged()
            renderBar()
            renderEmpty()
            val row = rowOf(s.index)
            if (row >= 0) list.setSelection(if (row > 2) row - 2 else 0)
            lastIndex = s.index
            return
        }
        val row = rowOf(s.index)
        if (s.index != lastIndex) {
            lastIndex = s.index
            tracks.notifyDataSetChanged()
            // Keep the playing track in view, unless the driver is scrolling the list.
            val recentlyTouched = SystemClock.elapsedRealtime() - lastListTouch < 8000
            if (row >= 0 && (scrollToCurrent || !recentlyTouched)) {
                val first = list.firstVisiblePosition
                val last = list.lastVisiblePosition
                if (row < first || row > last) list.setSelection(if (row > 2) row - 2 else 0)
            }
        } else if (scrollToCurrent && row >= 0) {
            list.setSelection(if (row > 2) row - 2 else 0)
        }
    }

    /** The list row showing queue position [queuePos] (rows skip hidden tracks), or -1. */
    private fun rowOf(queuePos: Int): Int {
        if (queuePos < 0) return -1
        return tracks.positions?.indexOf(queuePos) ?: queuePos
    }

    /** The queue position behind list row [row]. */
    private fun queuePosOf(row: Int): Int = tracks.positions?.getOrNull(row) ?: row

    private fun onListAction() {
        when (mode) {
            Mode.FOLDERS -> {
                if (!MusicLibrary.hasAccess()) {
                    val perm = if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_AUDIO" else Manifest.permission.READ_EXTERNAL_STORAGE
                    runCatching { activity.requestPermissions(arrayOf(perm), REQ_STORAGE) }
                    return
                }
                MusicLibrary.rescan()
                renderBar()
            }
            Mode.FOLDER -> openSource?.let { MusicPlayer.playSource(it) }
            Mode.PLAYLIST -> Unit
        }
    }

    private fun renderBar() {
        val status = MusicLibrary.status
        when (mode) {
            Mode.PLAYLIST -> {
                listBack.visibility = View.GONE
                listAction.visibility = View.GONE
                val name = when (val src = MusicPlayer.source) {
                    QueueSource.All -> ctx.getString(R.string.music_all)
                    QueueSource.Favourites -> ctx.getString(R.string.music_favourites)
                    is QueueSource.Folder -> folderName(src.path)
                }
                listTitle.text = if (demoMode) ctx.getString(R.string.music_all) else "$name · ${count(tracks.ids.size)}"
            }
            Mode.FOLDERS -> {
                listBack.visibility = View.GONE
                listAction.visibility = View.VISIBLE
                listAction.setText(if (status.scanning) R.string.music_scanning else R.string.music_rescan)
                listAction.isEnabled = !status.scanning
                listAction.alpha = if (status.scanning) 0.6f else 1f
                listTitle.text = statusLine(status)
            }
            Mode.FOLDER -> {
                listBack.visibility = View.VISIBLE
                listAction.visibility = View.VISIBLE
                listAction.setText(R.string.music_play_folder)
                listAction.isEnabled = true
                listAction.alpha = 1f
                val name = when (val src = openSource) {
                    is QueueSource.Folder -> folderName(src.path)
                    else -> ctx.getString(R.string.music_favourites)
                }
                listTitle.text = "$name · ${count(tracks.ids.size)}"
            }
        }
    }

    private fun statusLine(s: MusicLibrary.Status): String {
        if (s.noAccess) return ctx.getString(R.string.music_no_access)
        if (s.scanning) return ctx.getString(R.string.music_status_scanning, s.present)
        val parts = arrayListOf(ctx.getString(R.string.music_status, s.present))
        // Right after the very first scan everything is "new"; only say so for later scans.
        if (s.added in 1 until s.present) parts += ctx.getString(R.string.music_status_new, s.added)
        if (s.returned > 0) parts += ctx.getString(R.string.music_status_back, s.returned)
        if (s.removed > 0) parts += ctx.getString(R.string.music_status_missing, s.removed)
        return parts.joinToString(" · ")
    }

    private fun renderEmpty() {
        val empty = when (mode) {
            Mode.PLAYLIST, Mode.FOLDER -> tracks.ids.isEmpty() && (mode == Mode.PLAYLIST || openSource != null)
            Mode.FOLDERS -> folders.count == 0
        }
        listEmpty.visibility = if (empty && !MusicLibrary.status.scanning) View.VISIBLE else View.GONE
    }

    // ===== Now playing =====

    private fun render(s: MusicPlayer.State) {
        if (destroyed) return
        val demo = demoMode
        val repeat = if (demo) MusicPlayer.Repeat.OFF else s.repeat
        val shuffle = !demo && s.shuffle
        repeatBtn.setImageResource(if (repeat == MusicPlayer.Repeat.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        repeatBtn.isSelected = repeat != MusicPlayer.Repeat.OFF
        repeatBtn.setColorFilter(if (repeat != MusicPlayer.Repeat.OFF) onToggle(true) else iconColor())
        shuffleBtn.isSelected = shuffle
        shuffleBtn.setColorFilter(if (shuffle) onToggle(true) else iconColor())

        if (demo) {
            val d = demoTracks.first()
            title.text = d.title
            artist.text = d.artist
            album.text = d.album
            album.setTextColor(secondaryColor())
            playPause.setImageResource(R.drawable.ic_play)
            setArt(null)
            artKey = ""
            seek.max = (d.durationMs / 1000).toInt()
            if (!userSeeking) seek.progress = 102
            elapsed.text = time(102_000)
            total.text = time(d.durationMs)
        } else {
            val track = s.track
            title.text = track?.title ?: ctx.getString(R.string.music)
            artist.text = track?.artist ?: ""
            album.text = s.problem ?: track?.album ?: ""
            album.setTextColor(if (s.problem != null) accent else secondaryColor())
            playPause.setImageResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
            // The MediaPlayer reports no duration until the track is prepared; fall back to the tag.
            val dur = MusicPlayer.durationMs.takeIf { it > 0 } ?: (track?.durationMs ?: 0L)
            seek.max = (dur / 1000).toInt().coerceAtLeast(0)
            total.text = time(dur)
            if (!userSeeking) seek.progress = (MusicPlayer.positionMs / 1000).toInt()
            elapsed.text = time(MusicPlayer.positionMs)
            loadArt(track)
        }

        if (mode == Mode.PLAYLIST) {
            syncQueue(scrollToCurrent = false)
            renderBar()
        } else if (mode == Mode.FOLDER) {
            tracks.notifyDataSetChanged() // the playing row's highlight
        }
    }

    private fun startTicker() {
        main.post(object : Runnable {
            override fun run() {
                if (destroyed) return
                if (!demoMode && !userSeeking && MusicPlayer.state.playing) {
                    val pos = MusicPlayer.positionMs
                    seek.progress = (pos / 1000).toInt()
                    elapsed.text = time(pos)
                }
                main.postDelayed(this, 500)
            }
        })
    }

    private fun loadArt(track: Track?) {
        val key = if (track == null) "" else "${track.id}:${track.cover}:${settings.musicOnlineCovers}"
        if (key == artKey) return
        artKey = key
        if (track == null) { setArt(null); return }
        val token = ++artToken
        bg {
            val bmp = runCatching { MusicLibrary.artFor(track) }.getOrNull()
            main.post { if (!destroyed && token == artToken) setArt(bmp) }
        }
    }

    private fun setArt(bmp: Bitmap?) {
        if (bmp != null) {
            art.setImageBitmap(bmp)
            art.visibility = View.VISIBLE
            artNote.visibility = View.GONE
        } else {
            art.setImageDrawable(null)
            art.visibility = View.GONE
            artNote.visibility = View.VISIBLE
        }
    }

    // ===== Rows, read a page at a time =====

    private fun invalidateRows() {
        cacheGeneration++
        if (lastQueueVersion != DEMO) cache.evictAll()
        loadingIds.clear()
    }

    /** Reads the tracks around [position] that are not cached yet, then redraws. */
    private fun requestPage(ids: LongArray, position: Int) {
        val from = (position - 10).coerceAtLeast(0)
        val to = (position + 30).coerceAtMost(ids.size - 1)
        val want = ArrayList<Long>()
        for (i in from..to) {
            val id = ids[i]
            if (id >= 0 && cache.get(id) == null && loadingIds.add(id)) want += id
        }
        if (want.isEmpty()) return
        val gen = cacheGeneration
        bg {
            val found = runCatching { MusicLibrary.db.tracks(want) }.getOrDefault(emptyMap())
            main.post {
                if (destroyed || gen != cacheGeneration) return@post
                found.values.forEach { cache.put(it.id, it) }
                loadingIds.removeAll(want.toSet())
                tracks.notifyDataSetChanged()
            }
        }
    }

    private fun onTrackClick(position: Int) {
        val ids = tracks.ids
        val id = ids.getOrElse(position) { return }
        if (id < 0) return // demo
        val t = cache.get(id) ?: return
        if (t.removed || (mode == Mode.PLAYLIST && MusicPlayer.isGone(id))) {
            Toast.makeText(ctx, R.string.music_track_absent, Toast.LENGTH_SHORT).show()
            return
        }
        when (mode) {
            Mode.PLAYLIST -> MusicPlayer.playQueuePosition(queuePosOf(position))
            Mode.FOLDER -> openSource?.let { MusicPlayer.playSource(it, id) }
            Mode.FOLDERS -> Unit
        }
    }

    private fun toggleFavourite(id: Long) {
        val t = cache.get(id) ?: return
        val fav = !t.favourite
        cache.put(id, t.copy(favourite = fav))
        tracks.notifyDataSetChanged()
        MusicLibrary.setFavourite(id, fav)
    }

    private inner class TrackAdapter : BaseAdapter() {
        var ids = LongArray(0)

        /** With missing tracks hidden: the queue position of each row (null = row is the position). */
        var positions: IntArray? = null

        override fun getCount() = ids.size
        override fun getItem(position: Int): Any = ids[position]
        override fun getItemId(position: Int) = ids[position]
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val h = convertView?.tag as? TrackRow ?: TrackRow()
            val id = ids[position]
            val t = cache.get(id)
            if (t == null) requestPage(ids, position)
            val active = !demoMode && when (mode) {
                Mode.PLAYLIST -> queuePosOf(position) == MusicPlayer.state.index
                else -> id == MusicPlayer.currentId
            }
            val absent = t != null && (t.removed || (mode == Mode.PLAYLIST && MusicPlayer.isGone(id)))
            h.bind(t, position, active, absent)
            return h.view
        }
    }

    private inner class TrackRow {
        val view = baseRow()
        private val ripple = ripple()
        private val activeBg = activeBg()
        private val boxBg = GradientDrawable().apply { cornerRadius = 9 * density }
        private val icon = ImageView(ctx)
        private val line1 = titleText()
        private val line2 = subtitleText()
        private val duration = TextView(ctx).apply {
            setTextColor(secondaryColor())
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
        }
        private val star = ImageView(ctx).apply {
            val p = (9 * density).toInt()
            setPadding(p, p, p, p)
            background = ripple()
            layoutParams = LinearLayout.LayoutParams((40 * density).toInt(), (40 * density).toInt()).apply {
                leftMargin = (2 * density).toInt()
            }
        }
        private var position = -1
        private var id = 0L

        init {
            view.tag = this
            view.addView(iconBox(boxBg, icon))
            view.addView(column(line1, line2))
            view.addView(duration)
            view.addView(star)
            view.setOnClickListener { onTrackClick(position) }
            star.setOnClickListener { if (id >= 0) toggleFavourite(id) }
        }

        fun bind(t: Track?, position: Int, active: Boolean, absent: Boolean) {
            this.position = position
            this.id = t?.id ?: -1
            view.background = if (active) activeBg else ripple
            view.alpha = if (absent) 0.4f else 1f
            boxBg.setColor(if (active) (0x33 shl 24) or (accent and 0x00FFFFFF) else fillColor())
            icon.setImageResource(if (active) R.drawable.ic_equalizer else R.drawable.ic_music)
            icon.setColorFilter(if (active) accent else secondaryColor())
            line1.text = t?.title ?: ""
            line1.setTextColor(if (active) accent else textColor())
            val sub = t?.artist?.takeIf { it.isNotBlank() }
            line2.text = sub ?: ""
            line2.visibility = if (sub == null) View.GONE else View.VISIBLE
            duration.text = if (t != null && t.durationMs > 0) time(t.durationMs) else ""
            val fav = t?.favourite == true
            star.visibility = if (t == null || t.id < 0) View.INVISIBLE else View.VISIBLE
            star.setImageResource(if (fav) R.drawable.ic_star_on else R.drawable.ic_star)
            star.setColorFilter(if (fav) accent else secondaryColor())
            star.contentDescription = ctx.getString(R.string.music_favourite_on)
        }
    }

    private inner class FolderAdapter : BaseAdapter() {
        var rows: List<FolderRow> = emptyList()
        var favourites = 0
        var generation = 0

        override fun getCount() = rows.size + if (favourites > 0) 1 else 0
        override fun getItem(position: Int): Any = position
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val h = convertView?.tag as? FolderRowView ?: FolderRowView()
            if (favourites > 0 && position == 0) {
                h.bindFavourites(favourites)
            } else {
                h.bind(rows[position - if (favourites > 0) 1 else 0])
            }
            return h.view
        }
    }

    private inner class FolderRowView {
        val view = baseRow().apply { background = ripple() }
        private val boxBg = GradientDrawable().apply { cornerRadius = 9 * density; setColor(fillColor()) }
        private val icon = ImageView(ctx)
        private val line1 = titleText()
        private val line2 = subtitleText()
        private val countText = TextView(ctx).apply {
            setTextColor(secondaryColor())
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * density).toInt(), 0, (4 * density).toInt(), 0)
        }
        private var source: QueueSource? = null

        init {
            view.tag = this
            view.addView(iconBox(boxBg, icon))
            view.addView(column(line1, line2))
            view.addView(countText)
            view.setOnClickListener {
                source?.let { src ->
                    openSource = src
                    show(Mode.FOLDER)
                }
            }
        }

        fun bind(row: FolderRow) {
            source = QueueSource.Folder(row.path)
            icon.setImageResource(R.drawable.ic_folder)
            icon.setColorFilter(secondaryColor())
            line1.text = folderName(row.path)
            val absent = row.present == 0
            line2.text = if (absent) "${place(row.path)} · ${ctx.getString(R.string.music_folder_absent)}" else place(row.path)
            line2.visibility = View.VISIBLE
            countText.text = if (absent) row.total.toString() else row.present.toString()
            view.alpha = if (absent) 0.45f else 1f
        }

        fun bindFavourites(n: Int) {
            source = QueueSource.Favourites
            icon.setImageResource(R.drawable.ic_star_on)
            icon.setColorFilter(accent)
            line1.text = ctx.getString(R.string.music_favourites)
            line2.visibility = View.GONE
            countText.text = n.toString()
            view.alpha = 1f
        }
    }

    /** A folder's name; the top of a stick or of the internal storage gets a word instead of an id. */
    private fun folderName(folder: String): String {
        val parts = folder.split('/').filter { it.isNotEmpty() }
        return when {
            parts.size == 3 && parts[0] == "storage" && parts[1] == "emulated" -> ctx.getString(R.string.music_internal)
            parts.size == 2 && (parts[0] == "storage" || parts[0] == "mnt") -> ctx.getString(R.string.music_stick)
            parts.size == 3 && parts[0] == "mnt" && parts[1] == "media_rw" -> ctx.getString(R.string.music_stick)
            else -> folder.substringAfterLast('/')
        }
    }

    /** Where a folder is, in words: "USB › Muziek", "Intern › Music". */
    private fun place(folder: String): String {
        val parts = folder.split('/').filter { it.isNotEmpty() }
        val (volume, below) = when {
            parts.size >= 3 && parts[0] == "storage" && parts[1] == "emulated" -> "Intern" to parts.drop(3)
            parts.size >= 3 && parts[0] == "mnt" && parts[1] == "media_rw" -> "USB" to parts.drop(3)
            parts.size >= 2 -> "USB" to parts.drop(2)
            else -> "USB" to emptyList()
        }
        return (listOf(volume) + below.dropLast(1).takeLast(2)).joinToString(" › ")
    }

    // ===== Row building blocks =====

    private fun baseRow(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding((10 * density).toInt(), (9 * density).toInt(), (6 * density).toInt(), (9 * density).toInt())
        layoutParams = AbsListView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        minimumHeight = (62 * density).toInt()
    }

    private fun iconBox(bg: GradientDrawable, icon: ImageView): View = FrameLayout(ctx).apply {
        background = bg
        layoutParams = LinearLayout.LayoutParams((40 * density).toInt(), (40 * density).toInt()).apply {
            rightMargin = (12 * density).toInt()
        }
        addView(icon, FrameLayout.LayoutParams((22 * density).toInt(), (22 * density).toInt(), Gravity.CENTER))
    }

    private fun column(line1: TextView, line2: TextView): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(line1)
        addView(line2)
    }

    private fun titleText() = TextView(ctx).apply {
        setTextColor(textColor())
        textSize = 17f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun subtitleText() = TextView(ctx).apply {
        setTextColor(secondaryColor())
        textSize = 14f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun activeBg() = GradientDrawable().apply {
        cornerRadius = 12 * density
        setColor((0x33 shl 24) or (accent and 0x00FFFFFF))
    }

    private fun ripple() = ctx.getDrawable(R.drawable.bg_plain_ripple)

    // --- colours (read straight off the current day/night theme) ---

    @Suppress("DEPRECATION")
    private fun textColor() = ctx.resources.getColor(R.color.text)

    @Suppress("DEPRECATION")
    private fun secondaryColor() = ctx.resources.getColor(R.color.text_secondary)

    @Suppress("DEPRECATION")
    private fun iconColor() = ctx.resources.getColor(R.color.icon)

    @Suppress("DEPRECATION")
    private fun fillColor() = ctx.resources.getColor(R.color.bg)

    private fun onToggle(selected: Boolean) = if (selected) 0xFFFFFFFF.toInt() else textColor()

    private fun count(n: Int) =
        if (n == 1) ctx.getString(R.string.music_one_track) else ctx.getString(R.string.music_tracks_count, n)

    private fun time(ms: Long): String {
        val totalSec = (ms / 1000).toInt().coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }

    companion object {
        const val REQ_STORAGE = 43
        private const val DEMO = -100
    }
}
