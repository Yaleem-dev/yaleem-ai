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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.core.YaleemNotifier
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
 * 10 minutes" does what typing it would.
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
    private var voice: VoiceController? = null

    @Volatile
    private var busyWithCommand: Boolean = false

    @Volatile
    private var running: Boolean = false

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
        runCatching { voice?.shutdown() }
        voice = null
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
        speakQuietly("Listening for Yaleem")
        listenOnce()
    }

    private fun listenOnce() {
        if (!running) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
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
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            // ERROR_NO_MATCH / SPEECH_TIMEOUT are the common "nothing said" cases — just
            // listen again. Only a hard error costs us the wait.
            listenAgain(ERROR_DELAY_MS)
        }

        override fun onResults(results: Bundle?) {
            val candidates = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()

            val command = candidates.firstNotNullOfOrNull { extractCommand(it) }
            if (command == null) {
                listenAgain()
                return
            }
            handleCommand(command)
        }

        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    // ------------------------------------------------------------------ routing

    private fun handleCommand(command: String) {
        if (busyWithCommand) return
        busyWithCommand = true

        // Stop listening while we think, so the reply isn't fed back into the mic.
        runCatching { recognizer?.stopListening() }
        updateNotification("Heard: $command")

        scope.launch(Dispatchers.IO) {
            val outcome = try {
                CommandRouter(applicationContext).execute(command)
            } catch (e: Exception) {
                null
            }
            val reply = outcome?.text ?: "I couldn't run that."
            YaleemNotifier.postResult(applicationContext, reply)
            val speaker = voice
            if (speaker != null && !speaker.muted) speaker.speak(reply)
            busyWithCommand = false
            updateNotification("Say \"Yaleem <command>\"…")
            listenAgain(REPLY_DELAY_MS)
        }
    }

    private fun speakQuietly(@Suppress("UNUSED_PARAMETER") text: String) {
        if (voice == null) {
            voice = VoiceController(applicationContext).also { it.start() }
        }
    }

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

        const val ACTION_STOP = "com.yaleem.ai.action.STOP_WAKE"

        /** Wake phrases, longest first so "hey yaleem" wins over "yaleem". */
        private val WAKE_PREFIXES = listOf(
            "hey yaleem,", "hey yaleem", "hi yaleem,", "hi yaleem",
            "ok yaleem", "okay yaleem", "yaleem,", "yaleem"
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
