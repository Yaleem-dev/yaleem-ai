package com.yaleem.ai.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.core.YaleemNotifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The ears, opt-in. A foreground service that keeps Android's own SpeechRecognizer
 * listening and looks for the wake phrase "Yaleem <command>" — then routes the command
 * through exactly the same [CommandRouter] the chat box uses, so "Yaleem set a timer for
 * 10 minutes" does what typing it would, and "Yaleem open WhatsApp Business" really
 * launches it (or really says "No installed app matches …").
 *
 * A bare "Yaleem" answers "Yes boss, what would you like me to do?" and then keeps
 * listening for [FOLLOW_UP_MS] so the command does not need the wake word twice.
 *
 * Mute comes first, always: "shut up" / "wait yaleem" / "keep quiet" is matched before the
 * router or any model sees a single word, cuts the voice and persists the mute.
 *
 * SpeechRecognizer (not a bundled wake-word model) is deliberate: it is on-device, needs
 * no extra dependency, and the pipeline is real. It is never started automatically — the
 * switch in the Keys tab starts it, the notification's Stop ends it, and the service
 * refuses to run without RECORD_AUDIO.
 */
class WakeWordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var speaker: VoiceController? = null

    @Volatile
    private var busyWithCommand: Boolean = false

    @Volatile
    private var running: Boolean = false

    /** Uptime until which a sentence without the wake word still counts as the command. */
    @Volatile
    private var followUpUntil: Long = 0L

    /** When the current listening pass began — the window where audio is Yaleem's own echo. */
    @Volatile
    private var listenStartedAt: Long = 0L

    /** The last line Yaleem spoke, so the mic hearing it back is not treated as the user. */
    @Volatile
    private var lastSpoken: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        YaleemNotifier.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(
            YaleemNotifier.ID_LISTENING,
            YaleemNotifier.listeningNotification(this, "Say \"Yaleem <command>\"…")
        )

        if (!hasMicPermission()) {
            YaleemNotifier.postResult(
                this,
                "Microphone permission is off — grant it in Yaleem to wake me by voice."
            )
            stopSelf()
            return START_NOT_STICKY
        }

        running = true
        isRunning = true
        startListening()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        main.removeCallbacksAndMessages(null)
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { speaker?.stop() }
        runCatching { speaker?.shutdown() }
        speaker = null
        scope.cancel()
        super.onDestroy()
    }

    // --------------------------------------------------------------- recognizer

    private fun startListening() {
        if (recognizer != null || !running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            YaleemNotifier.postResult(this, "This phone has no speech recognition service installed.")
            stopSelf()
            return
        }

        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(recognitionListener)
        }
        ensureVoice()
        listenOnce()
    }

    private fun listenOnce() {
        if (!running) return
        listenStartedAt = SystemClock.uptimeMillis()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            // Partials matter: they are how "Yaleem …" cuts Yaleem off mid-sentence.
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        runCatching { recognizer?.startListening(intent) }
            .onFailure { Log.w(TAG, "startListening failed", it) }
    }

    private fun listenAgain(delayMs: Long = 600L) {
        if (!running) return
        main.postDelayed({ listenOnce() }, delayMs)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = updateNotification("Listening…")

        override fun onBeginningOfSpeech() {
            // Someone is talking. If that is the user interrupting Yaleem, cut the voice.
            // Within [ECHO_GUARD_MS] of opening the mic it is the speaker feeding back into
            // the microphone — cutting there would make Yaleem interrupt itself.
            if (SystemClock.uptimeMillis() - listenStartedAt < ECHO_GUARD_MS) return
            bargeIn()
        }

        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            // ERROR_NO_MATCH / SPEECH_TIMEOUT are the common "nothing said" cases — just
            // listen again. Only a hard error costs us the wait.
            listenAgain(ERROR_DELAY_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (partial.isNotBlank() && hasWakePrefix(partial)) bargeIn()
        }

        override fun onResults(results: Bundle?) {
            if (busyWithCommand) {
                listenAgain()
                return
            }

            val candidates = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (candidates.isEmpty() || candidates.none { !isEcho(it) }) {
                listenAgain()
                return
            }

            // Mute before anything else: "shut up" never reaches the router or a model.
            if (candidates.any { VoiceController.isMutePhrase(it) }) {
                muteByVoice()
                return
            }
            if (candidates.any { VoiceController.isUnmutePhrase(it) }) {
                unmuteByVoice()
                return
            }

            val command = candidates.firstNotNullOfOrNull { extractCommand(it) }
            if (command != null) {
                handleCommand(command)
                return
            }

            // "Yaleem" on its own: answer, and keep listening so the command comes next.
            if (candidates.any { isBareWake(it) }) {
                greet()
                return
            }

            // We just said "Yes boss…" — the next sentence is the command, no wake word.
            if (SystemClock.uptimeMillis() < followUpUntil) {
                handleCommand(candidates.first())
                return
            }

            listenAgain()
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    // ------------------------------------------------------------------ routing

    private fun greet() {
        followUpUntil = SystemClock.uptimeMillis() + FOLLOW_UP_MS
        YaleemNotifier.postResult(this, GREETING)
        say(GREETING)
        updateNotification("Yes boss?")
        // Mic reopens quickly and stays open: talking over the greeting cuts it (barge-in).
        listenAgain(300L)
    }

    private fun handleCommand(command: String) {
        if (busyWithCommand) return
        busyWithCommand = true
        followUpUntil = 0L

        // Stop listening while we think, so the reply isn't fed back into the mic.
        runCatching { recognizer?.cancel() }
        updateNotification("Heard: $command")

        scope.launch(Dispatchers.IO) {
            val outcome = try {
                CommandRouter(applicationContext).execute(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.w(TAG, "command failed", e)
                null
            }
            val reply = outcome?.text?.trim().orEmpty().ifEmpty { "I couldn't run that." }
            YaleemNotifier.postResult(applicationContext, reply)
            say(reply)
            busyWithCommand = false
            updateNotification("Say \"Yaleem <command>\"…")
            main.post { listenAgain(REPLY_DELAY_MS) }
        }
    }

    /** "shut up" / "wait yaleem" / "keep quiet": mute first, talk later. No model call. */
    private fun muteByVoice() {
        VoiceController(applicationContext).muted = true
        stopVoice()
        YaleemNotifier.postResult(this, "Voice muted.")
        updateNotification("Voice muted — say \"talk again\" to unmute")
        listenAgain(250L)
    }

    private fun unmuteByVoice() {
        val talk = ensureVoice() ?: return
        talk.muted = false
        say("Voice is on again.")
        updateNotification("Say \"Yaleem <command>\"…")
        listenAgain(250L)
    }

    // -------------------------------------------------------------------- voice

    private fun ensureVoice(): VoiceController? {
        val existing = speaker
        if (existing != null) return existing
        val created = VoiceController(applicationContext).also { it.start() }
        speaker = created
        return created
    }

    private fun say(text: String) {
        val talk = ensureVoice() ?: return
        if (talk.muted) return
        lastSpoken = text
        talk.stop()
        talk.speak(text)
    }

    /** Cuts whatever is being said, wherever it is being said from. */
    private fun stopVoice() {
        speaker?.stop()
        VoiceController.stopAll()
    }

    /** Barge-in: the user spoke over Yaleem, so Yaleem shuts up and listens. */
    private fun bargeIn() {
        followUpUntil = 0L
        stopVoice()
    }

    /** True when a transcript is just Yaleem's own voice coming back through the mic. */
    private fun isEcho(text: String): Boolean {
        val s = normalizeForCompare(lastSpoken)
        val t = normalizeForCompare(text)
        if (s.length < 6 || t.length < 3) return false
        return s.contains(t) || t.contains(s)
    }

    private fun normalizeForCompare(text: String): String =
        text.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "")

    private fun updateNotification(text: String) {
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(YaleemNotifier.ID_LISTENING, YaleemNotifier.listeningNotification(this, text))
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "YaleemWake"
        private const val ERROR_DELAY_MS = 900L
        private const val REPLY_DELAY_MS = 1_400L

        /** How long "Yes boss?" waits for the command before the wake word is needed again. */
        private const val FOLLOW_UP_MS = 12_000L

        /** Audio inside this window of opening the mic is feedback, not an interruption. */
        private const val ECHO_GUARD_MS = 600L

        const val ACTION_STOP = "com.yaleem.ai.action.STOP_WAKE"
        const val ACTION_START = "com.yaleem.ai.action.START_WAKE"
        const val GREETING = "Yes boss, what would you like me to do?"

        /** Wake phrases, longest first so "hey yaleem" wins over "yaleem". */
        private val WAKE_PREFIXES = listOf(
            "hey yaleem,", "hey yaleem", "hi yaleem,", "hi yaleem",
            "ok yaleem", "okay yaleem", "yaleem,", "yaleem"
        )

        /** The wake word with nothing after it. */
        private val BARE_WAKE = setOf(
            "yaleem", "hey yaleem", "hi yaleem", "ok yaleem", "okay yaleem"
        )

        @Volatile
        var isRunning: Boolean = false
            private set

        /** "Yaleem set a timer for 10 minutes" → "set a timer for 10 minutes"; otherwise null. */
        fun extractCommand(transcript: String): String? {
            val lower = transcript.trim().lowercase(Locale.US)
            for (prefix in WAKE_PREFIXES) {
                if (lower.startsWith(prefix)) {
                    val rest = transcript.trim().substring(prefix.length).trim()
                        .trim(',', '.', '!', '?')
                    return rest.ifBlank { null }
                }
            }
            return null
        }

        fun hasWakePrefix(transcript: String): Boolean =
            extractCommandPrefix(transcript) != null

        private fun extractCommandPrefix(transcript: String): String? {
            val lower = transcript.trim().lowercase(Locale.US)
            return WAKE_PREFIXES.firstOrNull { lower.startsWith(it) }
        }

        /** "Yaleem" / "Hey Yaleem" with nothing else → the greeting trigger. */
        fun isBareWake(transcript: String): Boolean {
            val lower = transcript.trim().lowercase(Locale.US)
                .replace(Regex("[\\s,.!?…]+$"), "")
                .trim()
            return BARE_WAKE.contains(lower)
        }

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }
}
