package com.donseba.kangonav

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The Bellen screen. The dial-pad builds a number and the contacts / recent lists dial on a tap;
 * calls go through [PhoneController]. Call state is read from [AudioManager] (the unit reports a
 * hands-free call as IN_CALL / IN_COMMUNICATION), and the number is matched to a contact name for
 * the call card. Contacts come from [ContactsContract], recent from [CallLog]; both need runtime
 * permission on the standard flavour (auto-granted on the system unit).
 */
class PhoneScreen(private val root: View, private val activity: Activity, private val controller: PhoneController) {

    private data class Entry(val name: String?, val number: String, val type: Int, val date: Long)

    private enum class Tab { CALL, KEYPAD, RECENT }

    private val ctx = root.context
    private val density = ctx.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val accent = TypedValue().let { tv ->
        activity.theme.resolveAttribute(R.attr.accentColor, tv, true); tv.data
    }
    private val avatarColors = intArrayOf(
        0xFF2F6FD0.toInt(), 0xFF1E9E57.toInt(), 0xFFE07B1A.toInt(),
        0xFFD64545.toInt(), 0xFF7C53D6.toInt(), 0xFF119AAE.toInt(),
    )

    // Call card
    private val avatarLetter = root.findViewById<TextView>(R.id.phoneAvatarLetter)
    private val avatarIcon = root.findViewById<ImageView>(R.id.phoneAvatarIcon)
    private val nameView = root.findViewById<TextView>(R.id.phoneName)
    private val statusView = root.findViewById<TextView>(R.id.phoneStatus)
    private val timerView = root.findViewById<TextView>(R.id.phoneTimer)
    private val muteBtn = root.findViewById<ImageView>(R.id.phoneMute)
    private val speakerBtn = root.findViewById<ImageView>(R.id.phoneSpeaker)
    private val hangupBtn = root.findViewById<ImageView>(R.id.phoneHangup)

    // Dial-pad
    private val numberView = root.findViewById<TextView>(R.id.phoneNumber)
    private val keys = root.findViewById<LinearLayout>(R.id.phoneKeys)
    private val callBtn = root.findViewById<TextView>(R.id.phoneCall)

    // Switchable main-card bodies
    private val callView = root.findViewById<View>(R.id.phoneCallView)
    private val keypadView = root.findViewById<View>(R.id.phoneKeypadView)
    private val recentView = root.findViewById<View>(R.id.phoneRecentView)
    private val recentList = root.findViewById<LinearLayout>(R.id.phoneRecentList)
    private val keypadBtn = root.findViewById<ImageView>(R.id.phoneKeypadBtn)

    // Lists
    private val tabCall = root.findViewById<TextView>(R.id.phoneTabCall)
    private val tabKeypad = root.findViewById<TextView>(R.id.phoneTabKeypad)
    private val tabRecent = root.findViewById<TextView>(R.id.phoneTabRecent)
    private val search = root.findViewById<EditText>(R.id.phoneSearch)
    private val list = root.findViewById<LinearLayout>(R.id.phoneList)

    private var tab = Tab.KEYPAD
    private var wasActive = false

    /** Pushed to the shared bottom bar so a call can be answered / ended while navigating. */
    var onCall: ((CallInfo?) -> Unit)? = null
    private var lastHadCall = false
    private var incomingNumber: String? = null
    private var typed = StringBuilder()
    private var dialing = false
    private var activeNumber: String? = null
    private var activeName: String? = null
    private var callStart = 0L
    private var muted = false
    private var speaker = false

    private var contacts: List<Entry> = emptyList()
    private var recent: List<Entry> = emptyList()

    init {
        controller.bind()
        ensurePermissions()
        listenForIncoming()
        buildKeys()

        root.findViewById<View>(R.id.phoneBackspace).setOnClickListener { backspace() }
        callBtn.setOnClickListener { placeCall(typed.toString()) }
        muteBtn.setOnClickListener { toggleMute() }
        speakerBtn.setOnClickListener { toggleSpeaker() }
        hangupBtn.setOnClickListener { hangup() }
        // The in-call "Toetsen" button opens the keypad on the same surface (for DTMF), like a phone.
        keypadBtn.setOnClickListener { selectTab(Tab.KEYPAD) }

        tabCall.setOnClickListener { selectTab(Tab.CALL) }
        tabKeypad.setOnClickListener { selectTab(Tab.KEYPAD) }
        tabRecent.setOnClickListener { selectTab(Tab.RECENT) }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { buildContacts() }
        })

        selectTab(Tab.KEYPAD)
        renderNumber()
        renderCall(false)
        reload()
        startTicker()
    }

    /** Re-reads contacts and the call log (e.g. after the screen is shown again or access granted). */
    fun reload() {
        loadContacts()
        loadRecent()
    }

    // --- tabs ---

    private fun selectTab(which: Tab) {
        tab = which
        callView.visibility = if (which == Tab.CALL) View.VISIBLE else View.GONE
        keypadView.visibility = if (which == Tab.KEYPAD) View.VISIBLE else View.GONE
        recentView.visibility = if (which == Tab.RECENT) View.VISIBLE else View.GONE
        tabCall.isSelected = which == Tab.CALL
        tabKeypad.isSelected = which == Tab.KEYPAD
        tabRecent.isSelected = which == Tab.RECENT
        tabCall.setTextColor(tabColor(which == Tab.CALL))
        tabKeypad.setTextColor(tabColor(which == Tab.KEYPAD))
        tabRecent.setTextColor(tabColor(which == Tab.RECENT))
        tint(tabCall, which == Tab.CALL)
        tint(tabKeypad, which == Tab.KEYPAD)
        tint(tabRecent, which == Tab.RECENT)
        if (which == Tab.RECENT) buildRecent()
    }

    // --- dial-pad ---

    private fun buildKeys() {
        keys.removeAllViews()
        val rows = listOf(
            listOf("1" to "", "2" to "ABC", "3" to "DEF"),
            listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
            listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
            listOf("*" to "", "0" to "+", "#" to ""),
        )
        rows.forEach { row ->
            val line = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
                )
            }
            row.forEachIndexed { i, (digit, letters) ->
                line.addView(key(digit, letters, i < 2))
            }
            keys.addView(line)
        }
    }

    private fun key(digit: String, letters: String, marginRight: Boolean): View {
        val k = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ctx.getDrawable(R.drawable.bg_key)
            isClickable = true
            setOnClickListener { press(digit) }
            if (digit == "0") setOnLongClickListener { press("+"); true }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                if (marginRight) rightMargin = (8 * density).toInt()
                topMargin = (4 * density).toInt()
                bottomMargin = (4 * density).toInt()
            }
        }
        k.addView(
            TextView(ctx).apply {
                text = digit
                setTextColor(color(R.color.text))
                textSize = 26f
                gravity = Gravity.CENTER
            },
        )
        if (letters.isNotEmpty()) {
            k.addView(
                TextView(ctx).apply {
                    text = letters
                    setTextColor(color(R.color.text_secondary))
                    textSize = 11f
                    letterSpacing = 0.1f
                    gravity = Gravity.CENTER
                },
            )
        }
        return k
    }

    private fun press(ch: String) {
        if (dialing || callActive()) {
            controller.sendDtmf(ch.first())
        }
        typed.append(ch)
        renderNumber()
    }

    private fun backspace() {
        if (typed.isNotEmpty()) typed.deleteCharAt(typed.length - 1)
        renderNumber()
    }

    private fun renderNumber() {
        numberView.text = typed.toString()
    }

    // --- call ---

    private fun placeCall(number: String) {
        val n = number.ifEmpty { activeNumber ?: recent.firstOrNull()?.number ?: return }
        activeNumber = n
        activeName = nameFor(n)
        dialing = true
        selectTab(Tab.CALL)
        controller.dial(n)
        renderCall(callActive())
    }

    private fun hangup() {
        controller.hangup()
        dialing = false
        activeNumber = null
        activeName = null
        callStart = 0L
        renderCall(false)
    }

    private fun toggleMute() {
        muted = !muted
        runCatching { audio.isMicrophoneMute = muted }
        tintCircle(muteBtn, muted)
    }

    @Suppress("DEPRECATION")
    private fun toggleSpeaker() {
        speaker = !speaker
        runCatching { audio.isSpeakerphoneOn = speaker }
        controller.switchAudio()
        speakerBtn.setBackgroundResource(if (speaker) R.drawable.bg_circle_accent else R.drawable.bg_circle_dim)
        speakerBtn.setColorFilter(if (speaker) 0xFFFFFFFF.toInt() else color(R.color.icon))
    }

    private fun callActive(): Boolean {
        val m = audio.mode
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun renderCall(active: Boolean) {
        when {
            active -> {
                if (callStart == 0L) callStart = System.currentTimeMillis()
                setAvatar(activeName, activeNumber)
                nameView.text = activeName ?: activeNumber ?: ctx.getString(R.string.call_active)
                statusView.text = ctx.getString(R.string.call_active)
                timerView.visibility = View.VISIBLE
            }
            dialing -> {
                setAvatar(activeName, activeNumber)
                nameView.text = activeName ?: activeNumber ?: ""
                statusView.text = ctx.getString(R.string.call_dialing)
                timerView.visibility = View.GONE
            }
            else -> {
                setAvatar(null, null)
                nameView.text = ctx.getString(R.string.call_none)
                statusView.text = if (controller.available) "" else ctx.getString(R.string.call_no_phone)
                timerView.visibility = View.GONE
                callStart = 0L
            }
        }
    }

    private fun startTicker() {
        main.post(object : Runnable {
            override fun run() {
                val active = callActive()
                // When a call starts (dialled here or incoming), bring the call view to the front.
                if (active && !wasActive) selectTab(Tab.CALL)
                wasActive = active
                renderCall(active)
                if (active && callStart > 0) {
                    timerView.text = clock((System.currentTimeMillis() - callStart) / 1000)
                }
                pushCallToBar()
                main.postDelayed(this, 500)
            }
        })
    }

    /** The call phase as the bottom bar sees it: ringing, in a call, or nothing. */
    private fun callPhase(): CallPhase? = when (audio.mode) {
        AudioManager.MODE_RINGTONE -> CallPhase.RINGING
        AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> CallPhase.ACTIVE
        else -> if (dialing) CallPhase.ACTIVE else null
    }

    /** Captures the caller's number while ringing (platform telephony / SIM units and the emulator;
     *  on the head unit a Bluetooth call's number comes from the HFP service instead). */
    @Suppress("DEPRECATION")
    private fun listenForIncoming() {
        runCatching {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            tm.listen(
                object : android.telephony.PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        when (state) {
                            android.telephony.TelephonyManager.CALL_STATE_RINGING ->
                                if (!phoneNumber.isNullOrBlank()) incomingNumber = phoneNumber
                            android.telephony.TelephonyManager.CALL_STATE_IDLE -> incomingNumber = null
                        }
                    }
                },
                android.telephony.PhoneStateListener.LISTEN_CALL_STATE,
            )
        }
    }

    private fun pushCallToBar() {
        val phase = callPhase()
        val info = phase?.let {
            val number = activeNumber ?: incomingNumber ?: controller.lastCall()
            val name = activeName ?: number?.let { n -> nameFor(n) }
            CallInfo(it, name, number, callStart)
        }
        // Fire every tick while there is a call (so the timer ticks), and once when it ends.
        if (info != null || lastHadCall) onCall?.invoke(info)
        lastHadCall = info != null
    }

    /** Answer an incoming call (from the bottom bar). */
    fun answer() {
        controller.accept()
        selectTab(Tab.CALL)
    }

    /** End / reject the current call (from the bottom bar). */
    fun end() = hangup()

    // --- lists ---

    private fun loadContacts() {
        if (!granted(Manifest.permission.READ_CONTACTS)) { contacts = emptyList(); buildContacts(); return }
        io.execute {
            val out = LinkedHashMap<Long, Entry>()
            runCatching {
                ctx.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ),
                    null, null,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC",
                )?.use { c ->
                    val idI = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                    val nameI = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numI = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    while (c.moveToNext()) {
                        val id = c.getLong(idI)
                        if (!out.containsKey(id)) {
                            out[id] = Entry(c.getString(nameI), c.getString(numI) ?: "", 0, 0)
                        }
                    }
                }
            }
            val listed = out.values.toList()
            main.post { contacts = listed; buildContacts() }
        }
    }

    private fun loadRecent() {
        if (!granted(Manifest.permission.READ_CALL_LOG)) { recent = emptyList(); return }
        io.execute {
            val out = ArrayList<Entry>()
            runCatching {
                ctx.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                    null, null,
                    "${CallLog.Calls.DATE} DESC",
                )?.use { c ->
                    val nameI = c.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                    val numI = c.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                    val typeI = c.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                    val dateI = c.getColumnIndexOrThrow(CallLog.Calls.DATE)
                    while (c.moveToNext() && out.size < 60) {
                        out += Entry(c.getString(nameI), c.getString(numI) ?: "", c.getInt(typeI), c.getLong(dateI))
                    }
                }
            }
            main.post { recent = out; if (tab == Tab.RECENT) buildRecent() }
        }
    }

    /** The contacts list on the right, filtered by the search box. */
    private fun buildContacts() {
        list.removeAllViews()
        val query = search.text?.toString()?.trim()?.lowercase().orEmpty()
        val rows = contacts.filter {
            query.isEmpty() || (it.name?.lowercase()?.contains(query) == true) || it.number.contains(query)
        }
        if (rows.isEmpty()) {
            list.addView(hint(ctx.getString(R.string.contacts_empty)))
            return
        }
        rows.forEach { list.addView(contactRow(it, recentTab = false)) }
    }

    /** The recent-calls list shown under the Recent tab. */
    private fun buildRecent() {
        recentList.removeAllViews()
        if (recent.isEmpty()) {
            recentList.addView(hint(ctx.getString(R.string.recent_empty)))
            return
        }
        recent.forEach { recentList.addView(contactRow(it, recentTab = true)) }
    }

    private fun contactRow(e: Entry, recentTab: Boolean): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ctx.getDrawable(R.drawable.bg_plain_ripple)
            setPadding((8 * density).toInt(), (9 * density).toInt(), (10 * density).toInt(), (9 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (2 * density).toInt() }
            setOnClickListener { placeCall(e.number) }
        }
        row.addView(avatarBadge(e.name, e.number, 40))
        val title = e.name?.takeIf { it.isNotBlank() } ?: e.number
        val sub = if (recentTab) "${callType(e.type)} · ${ago(e.date)}" else e.number
        row.addView(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = (12 * density).toInt()
                }
                addView(
                    TextView(ctx).apply {
                        text = title
                        setTextColor(color(R.color.text))
                        textSize = 17f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    },
                )
                if (!recentTab || e.name != null) {
                    addView(
                        TextView(ctx).apply {
                            text = sub
                            setTextColor(color(R.color.text_secondary))
                            textSize = 13f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        },
                    )
                }
            },
        )
        row.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_phone)
                setColorFilter(accent)
                layoutParams = LinearLayout.LayoutParams((24 * density).toInt(), (24 * density).toInt()).apply {
                    leftMargin = (8 * density).toInt()
                }
            },
        )
        return row
    }

    // --- avatars ---

    private fun setAvatar(name: String?, number: String?) {
        val initial = initialFor(name ?: number)
        if (initial == null) {
            avatarIcon.visibility = View.VISIBLE
            avatarLetter.visibility = View.GONE
        } else {
            avatarIcon.visibility = View.GONE
            avatarLetter.visibility = View.VISIBLE
            avatarLetter.text = initial.toString()
            avatarLetter.background = circle(colorFor(name ?: number ?: ""))
        }
    }

    private fun avatarBadge(name: String?, number: String?, sizeDp: Int): View {
        val frame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams((sizeDp * density).toInt(), (sizeDp * density).toInt())
        }
        val initial = initialFor(name ?: number)
        frame.background = circle(if (initial == null) 0x33808A96 else colorFor(name ?: number ?: ""))
        frame.addView(
            TextView(ctx).apply {
                text = initial?.toString() ?: ""
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 17f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                )
            },
        )
        return frame
    }

    private fun initialFor(text: String?): Char? =
        text?.trim()?.firstOrNull { it.isLetter() }?.uppercaseChar()

    private fun colorFor(key: String): Int =
        avatarColors[(key.hashCode() and 0x7FFFFFFF) % avatarColors.size]

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun nameFor(number: String): String? {
        contacts.firstOrNull { sameNumber(it.number, number) }?.name?.let { return it }
        controller.lastCall()
        return null
    }

    private fun sameNumber(a: String, b: String): Boolean {
        val x = a.filter { it.isDigit() }.takeLast(9)
        val y = b.filter { it.isDigit() }.takeLast(9)
        return x.isNotEmpty() && x == y
    }

    // --- permissions ---

    private fun ensurePermissions() {
        val need = listOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
        ).filterNot { granted(it) }
        if (need.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { activity.requestPermissions(need.toTypedArray(), 42) }
        }
    }

    private fun granted(p: String): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            activity.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    // --- helpers ---

    private fun callType(type: Int): String = ctx.getString(
        when (type) {
            CallLog.Calls.INCOMING_TYPE -> R.string.call_in
            CallLog.Calls.OUTGOING_TYPE -> R.string.call_out
            CallLog.Calls.MISSED_TYPE -> R.string.call_missed
            else -> R.string.call_tab_recent
        },
    )

    private fun ago(date: Long): String {
        if (date <= 0) return ""
        val mins = (System.currentTimeMillis() - date) / 60000
        return when {
            mins < 1 -> "nu"
            mins < 60 -> "${mins}m"
            mins < 1440 -> "${mins / 60}u"
            else -> "${mins / 1440}d"
        }
    }

    private fun clock(totalSec: Long): String =
        String.format(Locale.US, "%02d:%02d", totalSec / 60, totalSec % 60)

    private fun tabColor(selected: Boolean) = if (selected) 0xFFFFFFFF.toInt() else color(R.color.text)

    private fun tint(tab: TextView, selected: Boolean) {
        val c = if (selected) 0xFFFFFFFF.toInt() else color(R.color.icon)
        tab.compoundDrawables.firstOrNull()?.setTint(c)
    }

    private fun tintCircle(btn: ImageView, on: Boolean) {
        btn.setBackgroundResource(if (on) R.drawable.bg_circle_accent else R.drawable.bg_circle_dim)
        btn.setColorFilter(if (on) 0xFFFFFFFF.toInt() else color(R.color.icon))
    }

    @Suppress("DEPRECATION")
    private fun color(res: Int) = ctx.resources.getColor(res)

    private fun hint(text: String) = TextView(ctx).apply {
        this.text = text
        setTextColor(color(R.color.text_secondary))
        textSize = 16f
        gravity = Gravity.CENTER
        setPadding(0, (40 * density).toInt(), 0, 0)
    }
}

/** What a call is doing, for the shared bottom bar. */
enum class CallPhase { RINGING, ACTIVE }

/** A call as the bottom bar shows it. [startedAt] is when it became active (0 while ringing). */
data class CallInfo(val phase: CallPhase, val name: String?, val number: String?, val startedAt: Long)
