package com.yaleem.ai.core

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale

/**
 * Yaleem's mouth. Reads every assistant reply aloud through Android's TextToSpeech unless
 * the user has muted it, and owns the mute state (persisted, so "don't talk" survives a
 * restart).
 *
 * Two presets, persisted:
 *  - "robot" (default): a thick, clipped machine voice — pitch 0.68, rate 0.92, and a male
 *    English engine voice when the engine exposes one in `tts.voices`.
 *  - "default": the engine's own voice at pitch/rate 1.0.
 *
 * The mute/unmute phrases are matched on the whole message, not as a substring, so
 * "wait for the build" still goes to the router while a bare "wait" silences the voice.
 * A leading/trailing "Yaleem" is stripped first, so "wait yaleem" and "Yaleem, quiet" hit
 * the same list as "wait" and "quiet".
 *
 * [speak] queues one line while the engine is still booting instead of dropping it on the
 * floor — the first reply after a cold start used to be swallowed by the async init.
 */
class VoiceController(private val context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    /** Text that arrived before the engine was ready; spoken the moment it is. */
    @Volatile
    private var queued: String? = null

    var muted: Boolean
        get() = prefs.getBoolean(KEY_MUTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MUTED, value).apply()
            if (value) {
                stop()
                // Whoever owns the live engine (ViewModel or the wake service) goes quiet too.
                stopAll()
            }
        }

    /** [PRESET_ROBOT] (thick male machine) or [PRESET_DEFAULT]. */
    var preset: String
        get() = prefs.getString(KEY_PRESET, PRESET_ROBOT) ?: PRESET_ROBOT
        set(value) {
            prefs.edit().putString(KEY_PRESET, value).apply()
            applyPreset()
        }

    fun start() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (!ready) {
                Log.w(TAG, "TextToSpeech init failed with status $status")
                return@TextToSpeech
            }
            val engine = tts ?: return@TextToSpeech
            val language = runCatching { engine.setLanguage(Locale.getDefault()) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (language == TextToSpeech.LANG_MISSING_DATA ||
                language == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                runCatching { engine.language = Locale.US }
            }
            applyPreset()
            activeEngine = tts
            val pending = queued
            queued = null
            if (pending != null) speak(pending)
        }
    }

    /** Flips between the two presets and re-applies them to the live engine. */
    fun togglePreset(): String {
        preset = if (preset == PRESET_ROBOT) PRESET_DEFAULT else PRESET_ROBOT
        return preset
    }

    fun speak(text: String) {
        if (muted) return
        val clean = sanitize(text)
        if (clean.isEmpty()) return

        val engine = tts
        if (engine == null) {
            queued = text
            start()
            return
        }
        if (!ready) {
            queued = text
            return
        }

        runCatching {
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        }.onFailure { Log.w(TAG, "speak failed", it) }
    }

    /** Cuts the voice mid-sentence — used by Stop and by wake-word barge-in. */
    fun stop() {
        queued = null
        runCatching { tts?.stop() }
    }

    /** True while the engine is actually making noise (used to decide on barge-in). */
    fun isSpeaking(): Boolean = runCatching { tts?.isSpeaking == true }.getOrDefault(false)

    fun shutdown() {
        queued = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    // ------------------------------------------------------------------- presets

    /**
     * Voice + pitch + rate for the selected preset. Every engine call is wrapped: a ROM that
     * rejects a voice or a rate must cost a nicer voice, never a crash.
     */
    private fun applyPreset() {
        val engine = tts ?: return
        if (!ready) return
        val robot = preset != PRESET_DEFAULT
        runCatching {
            val voices = runCatching { engine.voices }.getOrNull().orEmpty()
            val pick = pickMaleEnglishVoice(voices)
            if (robot && pick != null) engine.voice = pick
            val pitch = if (robot) ROBOT_PITCH else DEFAULT_PITCH
            val rate = if (robot) ROBOT_RATE else DEFAULT_RATE
            engine.setPitch(pitch.coerceIn(MIN_PITCH, MAX_PITCH))
            engine.setSpeechRate(rate.coerceIn(MIN_RATE, MAX_RATE))
        }.onFailure { Log.w(TAG, "applyPreset failed", it) }
    }

    /**
     * Best-effort male English voice. Android's Voice API carries no gender flag, so this
     * leans on the names engines actually use ("*male*", "...-tpd-...", "en-us-x-iob-local",
     * vendor names like David/Daniel/George) and refuses anything tagged female. Returns
     * null when nothing looks male — the engine voice then stays exactly as it was.
     */
    private fun pickMaleEnglishVoice(voices: Set<Voice>): Voice? {
        if (voices.isEmpty()) return null
        val english = voices.filter { it.locale.language.equals("en", ignoreCase = true) }
        if (english.isEmpty()) return null

        val maleTagged = english.filter { voice ->
            val n = voice.name.lowercase(Locale.US)
            if (n.contains("female") || n.contains("woman")) return@filter false
            MALE_HINTS.any { hint -> n.contains(hint) }
        }
        if (maleTagged.isEmpty()) return null

        // Offline voices first (no data needed), then the least latent one.
        return maleTagged.sortedWith(
            compareBy<Voice> { it.isNetworkConnectionRequired }.thenBy { it.latency }
        ).firstOrNull()
    }

    /** Strips the ⚡/🌐 badges, emoji and newlines so the voice reads like a sentence. */
    private fun sanitize(text: String): String = text
        .replace(Regex("[\\p{So}\\p{Cn}\\p{Sk}]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    companion object {
        private const val TAG = "YaleemVoice"
        private const val PREFS = "yaleem_voice"
        private const val KEY_MUTED = "muted"
        private const val KEY_PRESET = "preset"
        private const val UTTERANCE_ID = "yaleem_reply"

        const val PRESET_ROBOT = "robot"
        const val PRESET_DEFAULT = "default"

        /** Thick and slightly slow — the "robot male" preset. */
        const val ROBOT_PITCH = 0.68f
        const val ROBOT_RATE = 0.92f
        private const val DEFAULT_PITCH = 1.0f
        private const val DEFAULT_RATE = 1.0f

        /** TextToSpeech throws on nonsense values; clamp before handing them over. */
        private const val MIN_PITCH = 0.5f
        private const val MAX_PITCH = 2.0f
        private const val MIN_RATE = 0.5f
        private const val MAX_RATE = 2.0f

        private val MALE_HINTS = listOf(
            "male", "-m-", "_m_", "man", "david", "daniel", "alex", "fred", "george",
            "james", "john", "mark", "rishi", "guy", "bass", "iob", "iol", "tpd", "tpf"
        )

        /** The engine wired to the speaker right now, whichever controller started it. */
        @Volatile
        private var activeEngine: TextToSpeech? = null

        /** Cuts speech from anywhere — the router's mute phrase, wake-word barge-in. */
        fun stopAll() {
            runCatching { activeEngine?.stop() }
        }

        fun labelFor(id: String): String = if (id == PRESET_DEFAULT) "Default" else "Robot Male"

        private val MUTE_PHRASES = setOf(
            "don't talk", "dont talk", "do not talk", "wait", "keep quiet", "quiet",
            "stop talking", "be quiet", "silence", "shut up", "shutup", "shush", "hush",
            "hold on", "enough", "stop it", "don't speak", "dont speak", "mute",
            "mute voice", "be quiet now"
        )

        private val UNMUTE_PHRASES = setOf(
            "talk again", "unmute voice", "unmute", "unmute yourself", "you can talk",
            "you can talk now", "talk to me", "talk to me again", "speak again",
            "voice on", "start talking", "speak"
        )

        /** "hey Yaleem, wait" → "wait" so one list covers every way the wake word is spoken. */
        private val LEAD_WAKE = Regex("^(?:(?:hey|hi|ok|okay)\\s+)?yaleem[,\\s]+")
        private val TRAIL_WAKE = Regex("\\s+yaleem$")
        private val TRAILING_JUNK = Regex("[!.,?…\\s]+$")

        private fun normalize(text: String): String = text.trim()
            .lowercase(Locale.US)
            .replace(LEAD_WAKE, "")
            .replace(TRAILING_JUNK, "")
            .replace(TRAIL_WAKE, "")
            .replace(TRAILING_JUNK, "")
            .replace(Regex("\\s+"), " ")
            .trim()

        fun isMutePhrase(text: String): Boolean = MUTE_PHRASES.contains(normalize(text))

        fun isUnmutePhrase(text: String): Boolean = UNMUTE_PHRASES.contains(normalize(text))
    }
}
