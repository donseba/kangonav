package com.donseba.kangonav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Speaks turn-by-turn announcements with the device's own TextToSpeech engine (e.g. Google
 * Spraak). Works offline once a voice is installed; no network and no Mapbox voice API. The engine
 * and the installed voices are the phone's, so the user can pick one in Settings.
 *
 * Each announcement plays as navigation guidance and asks for transient, duckable audio focus, so
 * music turns down while it speaks and comes back after the last one.
 *
 * The engine runs in its own process and stays alive while it's bound, so callers create this only
 * while it's needed and [shutdown] it afterwards.
 */
class VoiceGuidance(context: Context, private val onReady: (() -> Unit)? = null) {

    // The launcher's language (Settings > Algemeen > Taal), not the unit's.
    private val language: Locale = AppLanguage.current(context).locale
    private val apps = Apps(context.applicationContext)

    // Above 100% the voice plays in its own audio session with a LoudnessEnhancer on it.
    private var boost: LoudnessEnhancer? = null
    private var boostSession = 0
    private var boostGain = Int.MIN_VALUE

    private var tts: TextToSpeech? = null
    private var ready = false
    private var settled = false
    private var wantedVoice: String? = null
    private var appliedVoice: String? = null
    private var cachedVoices: List<Voice>? = null

    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val speechAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }
    private val focusRequest: AudioFocusRequest? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAttributes)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
        } else {
            null
        }

    // Utterance ids, so focus is only given back when the latest announcement ends (one cut off by
    // a newer one, QUEUE_FLUSH, also reports "stopped").
    private var utterance = 0
    @Volatile private var latestUtterance: String? = null

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) = finished(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId)
        override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finished(utteranceId)
    }

    /** True once the engine has answered, whether it started or not ([onReady] fires then too). */
    val isSettled: Boolean get() = settled

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            settled = true
            if (status == TextToSpeech.SUCCESS) {
                ready = true
                tts?.let { t ->
                    runCatching { t.language = language }
                    t.setAudioAttributes(speechAttributes)
                    t.setOnUtteranceProgressListener(progress)
                }
                applyVoice()
            }
            onReady?.invoke()
        }
    }

    /** Pick a voice by its [Voice.getName]; null keeps the engine default. */
    fun selectVoice(name: String?) {
        wantedVoice = name
        if (ready) applyVoice()
    }

    private fun applyVoice() {
        val name = wantedVoice ?: return
        if (name == appliedVoice) return
        val t = tts ?: return
        val voice = runCatching { t.voices?.firstOrNull { it.name == name } }.getOrNull() ?: return
        if (runCatching { t.voice = voice }.isSuccess) appliedVoice = name
    }

    fun speak(text: String) {
        val t = tts ?: return
        if (!ready || text.isBlank()) return
        // Logged so a diagnostics export shows what was said (e.g. a sentence left in English).
        android.util.Log.i("VoiceGuidance", "Say: $text")
        val id = "nav-${++utterance}"
        latestUtterance = id
        requestFocus()
        // Settings > Navigatie > Volume stem: up to 100% a share of the media volume, above it a boost.
        val volume = apps.navVoiceVolume
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0, 100) / 100f)
            if (volume > 100) boostedSession(volume)?.let { putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, it) }
        }
        val result = runCatching { t.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) abandonFocus()
    }

    /** An audio session with a LoudnessEnhancer raising the voice to [volume]% (200% = +6 dB). */
    private fun boostedSession(volume: Int): Int? {
        val am = audio ?: return null
        return try {
            val enhancer = boost ?: run {
                boostSession = am.generateAudioSessionId()
                LoudnessEnhancer(boostSession).also { boost = it }
            }
            val millibel = (2000 * log10(volume / 100.0)).roundToInt()
            if (millibel != boostGain) {
                enhancer.setTargetGain(millibel)
                boostGain = millibel
            }
            enhancer.enabled = true
            boostSession
        } catch (t: Throwable) {
            android.util.Log.w("VoiceGuidance", "No voice boost on this device", t)
            boost = null
            null
        }
    }

    private fun finished(utteranceId: String?) {
        if (utteranceId == latestUtterance) abandonFocus()
    }

    private fun requestFocus() {
        val am = audio ?: return
        runCatching {
            if (focusRequest != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.requestAudioFocus(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    private fun abandonFocus() {
        val am = audio ?: return
        runCatching {
            if (focusRequest != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                am.abandonAudioFocusRequest(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        }
    }

    /** The installed voices, the launcher's language first, usable for a picker. Empty until the engine is ready. */
    fun voices(): List<Voice> {
        cachedVoices?.let { return it }
        if (!ready) return emptyList()
        val list = runCatching {
            tts?.voices
                ?.filterNot { it.isNetworkConnectionRequired || it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                ?.sortedWith(compareByDescending<Voice> { it.locale.language == language.language }.thenBy { it.name })
        }.getOrNull().orEmpty()
        cachedVoices = list
        return list
    }

    fun shutdown() {
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        ready = false
        latestUtterance = null
        abandonFocus()
        boost?.let { runCatching { it.release() } }
        boost = null
    }
}
