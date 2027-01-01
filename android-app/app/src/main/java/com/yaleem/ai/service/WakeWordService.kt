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
import com.yaleem.ai.core.FollowUpWindow
import com.yaleem.ai.core.Latency
import com.yaleem.ai.core.StopIntent
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.core.YaleemNotifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/** What the microphone is doing right now — surfaced in the Keys tab (B2). */
enum class ListenState(val label: String) {
    IDLE("idle"),
    LISTENING_WAKE("listening for \\"Yaleem\\""),
    LISTENING_FOLLOWUP("follow-up open"),
    PROCESSING("thinking")
}

/**
 * The ears, opt-in.
 *
 * B1 — STOP is honoured at the top of every path: a bare "shut up" / "stop" / "wait" /
 * "keep quiet" / "cancel" / "silence" cuts the engine, clears the recognizer buffer, closes
 * the follow-up window, drops to [ListenState.IDLE] and says one word — "Okay." — before
 * going quiet. It is checked before the command router, before quiz answers and before the
 * greeting, so it works mid-sentence and mid-briefing, not only between turns.
 *
 * B2 — after a wake-triggered reply the follow-up window stays open (8–10s, configurable)
 * so the next sentence is routed without re-saying "Yaleem". It closes on silence, on a
 * STOP-INTENT, or on an end phrase ("that's all", "thank you") — the mic is never left hot
 * indefinitely.
 *
 * B3 — every stage drops a timestamp into [Latency], so one `logcat -s YaleemLatency` shows
 * wake_detected → greeting_played → stt_done → llm_first_token → tts_start → tts_end.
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

    /** Epoch-ms until which a sentence without the wake word still counts as the command. */
    @Volatile
    private var followUpUntil: Long = 0L

    /** When the current listening pass began — the window where audio is Yaleem's own echo. */
    @Volatile
    private var listenStartedAt: Long = 0L

    /** The last line Yaleem spoke, so the mic hearing it back is not treated as the user. */
    @Volatile
    private var lastSpoken: String = ""

    /** The follow-up window length for this session, read once from the saved setting. */
    private var followUpSeconds: Int = FollowUpWindow.DEFAULT_SECONDS

    /** Closes the follow-up window when the user stays silent. */
    private val closeFollowUp = Runnable {
        if (!busyWithCommand && isFollowUpOpen()) {
            closeWindow(ListenState.LISTENING_WAKE)
            updateNotification("Say \"Yaleem <command>\"…")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        YaleemNotifier.ensureChannels(this)
        Latency.sink = { line -> Log.i("YaleemLatency", line) }
        followUpSeconds = (VoiceController.followUpMs(this) / 1000L).toInt()
            .coerceIn(FollowUpWindow.MIN_SECONDS, FollowUpWindow.MAX_SECONDS)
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
        state = ListenState.LISTENING_WAKE
        startListening()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        state = ListenState.IDLE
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
            // Partials matter: they are how "Yaleem …" cuts Yaleem off mid-sentence, and how
            // a STOP-INTENT lands while a briefing is still playing.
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
        override fun onReadyForSpeech(params: Bundle?) {
            updateNotification(if (isFollowUpOpen()) "Listening — go ahead" else "Listening…")
        }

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
            // "Nothing said" is the normal way the follow-up window ends.
            if (!busyWithCommand && followUpUntil > 0L && SystemClock.uptimeMillis() >= followUpUntil) {
                closeWindow(ListenState.LISTENING_WAKE)
                updateNotification("Say \"Yaleem <command>\"…")
            }
            listenAgain(ERROR_DELAY_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (partial.isBlank()) return

            // B1: a STOP-INTENT in a partial is a stop right now — the user should not have to
            // finish the sentence while Yaleem is still talking over them.
            if (StopIntent.hardStop(partial)) {
                hardStopByVoice()
                return
            }
            if (StopIntent.endsConversation(partial)) {
                endConversation()
                return
            }

            if (hasWakePrefix(partial)) {
                Latency.markOnce("wake_detected")
                bargeIn()
            }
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

            // 1) STOP-INTENT — before the router, before quiz answers, before anything.
            if (candidates.any { StopIntent.hardStop(it) }) {
                hardStopByVoice()
                return
            }
            // 2) "that's all" / "thank you" — close the window politely.
            if (candidates.any { StopIntent.endsConversation(it) }) {
                endConversation()
                return
            }
            if (candidates.any { VoiceController.isUnmutePhrase(it) }) {
                unmuteByVoice()
                return
            }

            // 3) "Yaleem <command>".
            val command = candidates.firstNotNullOfOrNull { extractCommand(it) }
            if (command != null) {
                Latency.markOnce("wake_detected")
                handleCommand(command)
                return
            }

            // 4) "Yaleem" on its own → greet, and open the follow-up window.
            if (candidates.any { isBareWake(it) }) {
                Latency.markOnce("wake_detected")
                greet()
                return
            }

            // 5) B2 — the window is open, so a bare sentence is the command.
            if (isFollowUpOpen()) {
                handleCommand(candidates.first())
                return
            }

            listenAgain()
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    // ------------------------------------------------------------------ routing

    private fun greet() {
        Latency.reset()
        Latency.markOnce("wake_detected")
        state = ListenState.LISTENING_FOLLOWUP
        followUpUntil = FollowUpWindow.open(SystemClock.uptimeMillis(), followUpSeconds)
        main.removeCallbacks(closeFollowUp)
        main.postDelayed(closeFollowUp, FollowUpWindow.windowMs(followUpSeconds))

        YaleemNotifier.postResult(this, GREETING)
        say(GREETING)
        Latency.mark("greeting_played")
        report()
        updateNotification("Yes boss?")
        // Mic reopens quickly and stays open: talking over the greeting cuts it (barge-in).
        listenAgain(300L)
    }

    private fun handleCommand(command: String) {
        if (busyWithCommand) return
        busyWithCommand = true
        followUpUntil = FollowUpWindow.close()
        main.removeCallbacks(closeFollowUp)
        state = ListenState.PROCESSING
        Latency.mark("stt_done")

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
            Latency.markOnce("llm_first_token")
            YaleemNotifier.postResult(applicationContext, reply)

            // An offline verb never waited on a model, so the reply is already in hand here.
            Latency.mark("tts_start")
            say(reply)
            Latency.mark("tts_end")
            report()

            busyWithCommand = false
            openWindowAndListen()
        }
    }

    /** B2: reopen the follow-up window after a reply so the next sentence needs no wake word. */
    private fun openWindowAndListen() {
        state = ListenState.LISTENING_FOLLOWUP
        followUpUntil = FollowUpWindow.open(SystemClock.uptimeMillis(), followUpSeconds)
        updateNotification("Listening — go ahead, or say \\"that's all\\"")
        main.removeCallbacks(closeFollowUp)
        main.postDelayed(closeFollowUp, FollowUpWindow.windowMs(followUpSeconds))
        main.post { listenAgain(REPLY_DELAY_MS) }
    }

    /** B1: the hard stop. Silence, clear the buffer, idle, one word of acknowledgement. */
    private fun hardStopByVoice() {
        Latency.markOnce("wake_detected")
        stopVoice()
        runCatching { recognizer?.cancel() }
        closeWindow(ListenState.IDLE)
        busyWithCommand = false
        updateNotification("Idle — say \\"Yaleem\\" when you need me")
        ValeemAck()
    }

    /** Says one word through a muted engine, then nothing more. */
    private fun ValeemAck() {
        val talk = ensureVoice() ?: return
        talk.muted = true
        runCatching { talk.speakForce(VoiceController.ACK) }
    }

    /** "that's all" / "thank you": close the window without slamming the door. */
    private fun endConversation() {
        stopVoice()
        runCatching { recognizer?.cancel() }
        closeWindow(ListenState.LISTENING_WAKE)
        updateNotification("Say \\"Yaleem <command>\\"…")
        listenAgain(250L)
    }

    private fun closeWindow(next: ListenState) {
        followUpUntil = FollowUpWindow.close()
        main.removeCallbacks(closeFollowUp)
        state = next
    }

    private fun isFollowUpOpen(): Boolean =
        FollowUpWindow.isOpen(SystemClock.uptimeMillis(), followUpUntil)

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
        followUpUntil = FollowUpWindow.close()
        main.removeCallbacks(closeFollowUp)
        stopVoice()
    }

    private fun report() {
        val line = Latency.report()
        Log.i(TAG, "latency $line")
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

        /** Read by the Keys tab to show LISTENING_FOLLOWUP / IDLE (B2). */
        @Volatile
        var state: ListenState = ListenState.IDLE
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

        fun hasWakePrefix(transcript: String): Boolean {
            val lower = transcript.trim().lowercase(Locale.US)
            return WAKE_PREFIXES.firstOrNull { lower.startsWith(it) } != null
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
