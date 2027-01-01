package com.yaleem.ai.core

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Yaleem's mouth. Reads every assistant reply aloud through Android's TextToSpeech unless
 * the user has muted it, and owns the mute state (persisted, so "don't talk" survives a
 * restart).
 *
 * The mute/unmute phrases are matched on the whole message, not as a substring, so
 * "wait for the build" still goes to the router while a bare "wait" silences the voice.
 */
class VoiceController(private val context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var tts: TextToSpeech? = null

    @Volatile
    private var ready: Boolean = false

    var muted: Boolean
        get() = prefs.getBoolean(KEY_MUTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MUTED, value).apply()
            if (value) stop()
        }

    fun start() {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (!ready) {
                Log.w(TAG, "TextToSpeech init failed with status $status")
                return@TextToSpeech
            }
            val engine = tts
            val language = engine?.setLanguage(Locale.getDefault())
            if (language == TextToSpeech.LANG_MISSING_DATA ||
                language == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine?.language = Locale.US
            }
            engine?.setSpeechRate(1.05f)
        }
    }

    fun speak(text: String) {
        if (muted) return
        val engine = tts ?: run {
            start()
            return
        }
        if (!ready) return
        val clean = sanitize(text)
        if (clean.isEmpty()) return
        runCatching {
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        }
    }

    fun stop() {
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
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
        private const val UTTERANCE_ID = "yaleem_reply"

        private val MUTE_PHRASES = setOf(
            "don't talk", "dont talk", "do not talk", "wait", "keep quiet",
            "stop talking", "be quiet", "quiet", "silence", "shut up"
        )

        private val UNMUTE_PHRASES = setOf(
            "talk again", "unmute voice", "unmute", "you can talk", "talk to me",
            "speak again", "voice on", "start talking"
        )

        private fun normalize(text: String): String = text.trim()
            .lowercase(Locale.US)
            .replace(Regex("[!.,?…]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

        fun isMutePhrase(text: String): Boolean = MUTE_PHRASES.contains(normalize(text))

        fun isUnmutePhrase(text: String): Boolean = UNMUTE_PHRASES.contains(normalize(text))
    }
}
