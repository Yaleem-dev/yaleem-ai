package com.yaleem.ai.ui

import android.media.MediaPlayer
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yaleem.ai.core.AiClient
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.Latency
import com.yaleem.ai.core.Network
import com.yaleem.ai.core.QuizMode
import com.yaleem.ai.core.RouteKind
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.data.Inbound
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.Note
import com.yaleem.ai.data.Plan
import com.yaleem.ai.data.Turn
import com.yaleem.ai.service.WakeWordService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import android.app.Application
import com.yaleem.ai.core.MobileData
import com.yaleem.ai.core.VoiceNotes
import com.yaleem.ai.data.SettingsStore

data class ChatMessage(
    val id: Long,
    val role: String,
    val text: String,
    val badge: String = ""
)

private const val ROLE_USER = "user"
private const val ROLE_YALEEM = "yaleem"

/** The neutral marker a Stop leaves behind — deliberately not the "!" error badge. */
private const val BADGE_STOPPED = "stopped"

class YaleemViewModel(app: Application) : AndroidViewModel(app) {

    private val router = CommandRouter(app)
    private val db = MemoryDb.get(app)
    private val settingsStore = SettingsStore(app)
    private val voice = VoiceController(app)
    private val voiceNotes = VoiceNotes(app)
    private var player: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())

    /** The in-flight request, so Stop can cancel it instead of waiting out the timeout. */
    private var activeJob: Job? = null

    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    var online by mutableStateOf(Network.isOnline(app))
        private set
    var pendingRetry by mutableStateOf<String?>(null)
        private set

    var turns by mutableStateOf<List<Turn>>(emptyList())
        private set
    var notes by mutableStateOf<List<Note>>(emptyList())
        private set
    var plans by mutableStateOf<List<Plan>>(emptyList())
        private set
    var inbound by mutableStateOf<List<Inbound>>(emptyList())
        private set

    var geminiKey by mutableStateOf("")
        private set
    var groqKey by mutableStateOf("")
        private set
    var hubUrl by mutableStateOf("")
        private set

    var voiceMuted by mutableStateOf(false)
        private set
    var voiceListening by mutableStateOf(false)
        private set
    var voicePreset by mutableStateOf(VoiceController.PRESET_ROBOT)
        private set

    /** True while the data prompt is running and a task is parked behind it. */
    var dataPromptBusy by mutableStateOf(false)
        private set

    // ------------------------------------------------------------- voice notes (B4)
    var recording by mutableStateOf(false)
        private set
    var recordSeconds by mutableStateOf(0L)
        private set
    var recordLevel by mutableStateOf(0f)
        private set
    var voiceNotePath by mutableStateOf<String?>(null)
        private set

    private var recordStartedAt = 0L

    /** Ticks the recording timer and the level meter while a voice note is captured. */
    private val recordTick = object : Runnable {
        override fun run() {
            if (!recording) return
            recordSeconds = (System.currentTimeMillis() - recordStartedAt) / 1000L
            recordLevel = voiceNotes.amplitude()
            main.postDelayed(this, 200L)
        }
    }

    private var nextId = 1L
    private val unregisterNetwork: () -> Unit

    /** Clears a parked task if the user does nothing — the 15s timeout in the blueprint. */
    private val parkTimeout = Runnable {
        if (!dataPromptBusy) pendingRetry = null
    }

    init {
        voice.start()
        voiceMuted = voice.muted
        voicePreset = voice.preset
        voiceListening = WakeWordService.isRunning
        loadKeys()
        refreshMemory()
        addYaleem(
            "Yaleem is awake. Type /help for the command list — ⚡ commands run on this phone with the radio off, 🌐 ones need data.",
            "boot"
        )
        unregisterNetwork = Network.observeOnline(app) {
            main.post {
                online = true
                val parked = pendingRetry
                if (parked != null) {
                    pendingRetry = null
                    send(parked)
                }
            }
        }

        // A check-in that was answered "Yes" while the app was closed: pick the quiz up now.
        val pendingQuiz = QuizMode.pendingTopic(app)
        if (pendingQuiz != null) {
            QuizMode.clearPending(app)
            startQuiz(pendingQuiz)
        }
    }

    private fun startQuiz(topic: String) {
        viewModelScope.launch {
            busy = true
            val text = try {
                QuizMode.start(getApplication(), settingsStore, topic)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                "Quiz mode couldn't start: ${e.message ?: e::class.java.simpleName}"
            }
            addYaleem(text, "quiz")
            if (!voice.muted) voice.speak(text)
            busy = false
        }
    }

    override fun onCleared() {
        activeJob?.cancel()
        AiClient.cancelActive()
        voice.shutdown()
        unregisterNetwork()
        super.onCleared()
    }

    // -------------------------------------------------------------------- chat

    fun send(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || busy) return

        addUser(text)
        busy = true

        activeJob = viewModelScope.launch {
            try {
                val outcome = router.execute(text)
                // A cancelled request is a clean stop, never an error bubble. Anything that
                // smells like a coroutine cancellation is dropped and the turn becomes "Stopped."
                val answer = scrubCancellation(outcome.text)
                if (answer == null) {
                    markStopped()
                    return@launch
                }
                val badge = when (outcome.kind) {
                    RouteKind.INSTANT -> "⚡ on-device"
                    RouteKind.ANSWERED -> "🌐"
                    RouteKind.NEEDS_NETWORK -> "offline"
                    RouteKind.ERROR -> "!"
                }
                addYaleem(answer, badge)

                pendingRetry = outcome.retry
                if (outcome.kind == RouteKind.NEEDS_NETWORK) {
                    // Re-check: the radio may have come back while the model was thinking.
                    online = Network.isOnline(getApplication())
                    // The offer stands for 15s, then the parked task is dropped.
                    main.removeCallbacks(parkTimeout)
                    main.postDelayed(parkTimeout, PARK_TIMEOUT_MS)
                }
                // Read the reply aloud unless the user muted the voice.
                voiceMuted = voice.muted
                if (!voice.muted && !AiClient.isFailure(answer)) voice.speak(answer)
            } catch (cancelled: CancellationException) {
                // Stop was pressed. That is a clean state: one muted "Stopped." marker so the
                // transcript isn't a dangling question, and no red failure text ever.
                markStopped()
            } finally {
                busy = false
                activeJob = null
                refreshMemory()
                main.post { voiceListening = WakeWordService.isRunning }
            }
        }
    }

    /**
     * Writes the single "Stopped." marker for a cancelled request. Idempotent, so a Stop that
     * reaches both the coroutine's catch and the router's rethrow still leaves one line.
     */
    private fun markStopped() {
        val last = messages.lastOrNull()
        if (last != null && last.role == ROLE_YALEEM && last.badge == BADGE_STOPPED) return
        voice.stop()
        addYaleem("Stopped.", BADGE_STOPPED)
    }

    /**
     * Returns null when [text] is coroutine-cancellation noise ("StandaloneCoroutine was
     * cancelled", "Job was cancelled") so it can never be rendered as an answer or an error.
     */
    private fun scrubCancellation(text: String): String? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val lower = clean.lowercase(Locale.US)
        if (lower.contains("standalonecoroutine") ||
            lower.contains("was cancelled") || lower.contains("was canceled") ||
            lower.contains("job was cancelled") || lower.contains("job was canceled")
        ) return null
        return clean
    }

    // ------------------------------------------------------- voice notes (B4)

    /**
     * Tap to record, tap again to stop. The microphone is held only while [recording] is
     * true and released in the same call that ends it; the file is transcribed by Groq's
     * free Whisper tier and both the transcript and the audio path land in SQLite.
     */
    fun toggleVoiceNote() {
        if (!recording) {
            voice.stop()
            val error = voiceNotes.start()
            if (error != null) {
                addYaleem(error, "!")
                return
            }
            recording = true
            recordSeconds = 0L
            recordLevel = 0f
            recordStartedAt = System.currentTimeMillis()
            main.post(recordTick)
            return
        }

        recording = false
        main.removeCallbacks(recordTick)
        recordLevel = 0f
        val (file, durationMs) = voiceNotes.stop()
        if (file == null) {
            addYaleem("Recording was too short or the microphone failed — nothing saved.", "!")
            return
        }
        voiceNotePath = file.absolutePath
        addYaleem("Voice note saved (${durationMs / 1000}s). Transcribing…", "🎙 voice note")

        viewModelScope.launch {
            val transcript = voiceNotes.transcribe(file, settingsStore)
            val ok = !transcript.startsWith("Transcription failed") &&
                !transcript.startsWith("Transcription needs")
            val stored = if (ok) transcript else "(no transcript)"
            db.addVoiceNote(file.absolutePath, stored, durationMs)
            if (ok) db.addNote(transcript.take(500))
            addYaleem(transcript, if (ok) "🎙 transcript" else "!")
            if (ok && !voice.muted) voice.speak(transcript)
            refreshMemory()
        }
    }

    /** Plays the most recent voice note back through the phone's speaker. */
    fun playVoiceNote() {
        val path = voiceNotePath ?: return
        runCatching {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener { runCatching { it.release() } ; player = null }
                prepare()
                start()
            }
        }.onFailure { addYaleem("Couldn't play the note: ${it.message ?: it::class.java.simpleName}", "!") }
    }

    fun stopPlayback() {
        runCatching { player?.release() }
        player = null
    }

    /** Flips the spoken voice between "Robot Male" and the engine default, live. */
    fun toggleVoicePreset() {
        voicePreset = voice.togglePreset()
        val label = VoiceController.labelFor(voicePreset)
        addYaleem("Voice preset: $label.", "voice")
        if (voicePreset == VoiceController.PRESET_ROBOT) voice.speak("Robot male voice on.")
    }

    /** The Stop button: cancel the coroutine, abort the socket, cut the voice. */
    fun stop() {
        val job = activeJob
        AiClient.cancelActive()
        voice.stop()
        job?.cancel()
        busy = false
        activeJob = null
    }

    /** The "Cancel" button: drop the parked task and stop offering the data prompt. */
    fun clearParked() {
        main.removeCallbacks(parkTimeout)
        pendingRetry = null
    }

    /**
     * The "Turn on data" button: svc data enable first, the Quick Settings tile as the
     * fallback, then the parked command runs by itself once a real connection is up. Every
     * refusal is reported verbatim — nothing here claims data came on when it did not.
     */
    fun enableDataAndRetry() {
        val parked = pendingRetry ?: return
        if (dataPromptBusy) return
        dataPromptBusy = true
        main.removeCallbacks(parkTimeout)

        viewModelScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) { MobileData.enable(getApplication()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                MobileData.Outcome(false, e.message ?: e::class.java.simpleName)
            }
            dataPromptBusy = false
            if (outcome.enabled) {
                pendingRetry = null
                online = true
                addYaleem(outcome.message, "📶 data on")
                send(parked)
            } else {
                val last = messages.lastOrNull()
                if (last == null || last.text != outcome.message) {
                    addYaleem(outcome.message, "!")
                }
            }
        }
    }

    /** Runs the command that was parked because the phone had no data. */
    fun retryParked() {
        val parked = pendingRetry ?: return
        pendingRetry = null
        send(parked)
    }

    private fun addUser(text: String) {
        messages = messages + ChatMessage(nextId++, ROLE_USER, text)
    }

    private fun addYaleem(text: String, badge: String) {
        messages = messages + ChatMessage(nextId++, ROLE_YALEEM, text, badge)
    }

    private companion object {
        const val PARK_TIMEOUT_MS = 15_000L
    }

    // ------------------------------------------------------------------- voice

    fun toggleVoiceMuted() {
        voice.muted = !voice.muted
        voiceMuted = voice.muted
        if (voiceMuted) voice.stop()
    }

    /**
     * Starts or stops the background "Yaleem <command>" listener. The permission prompt is
     * the Activity's job (see YaleemRoot); this only flips the service.
     */
    fun toggleVoiceListener(context: Context) {
        if (WakeWordService.isRunning) {
            WakeWordService.stop(context)
            voiceListening = false
        } else {
            WakeWordService.start(context)
            voiceListening = true
        }
        main.postDelayed({ voiceListening = WakeWordService.isRunning }, 800)
    }

    // ------------------------------------------------------------------ memory

    fun refreshMemory() {
        turns = db.recentTurns(60)
        notes = db.recentNotes(40)
        plans = db.recentPlans(20)
        inbound = db.recentInbound(40)
    }

    fun clearMemory() {
        db.clearMemory()
        messages = emptyList()
        refreshMemory()
        addYaleem("Memory cleared — chat turns, notes, plans and captured notifications are gone.", "reset")
    }

    // -------------------------------------------------------------------- keys

    fun loadKeys() {
        geminiKey = settingsStore.geminiApiKey
        groqKey = settingsStore.groqApiKey
        hubUrl = settingsStore.hubWebhookUrl
    }

    fun saveKeys(gemini: String, groq: String, hub: String) {
        settingsStore.geminiApiKey = gemini
        settingsStore.groqApiKey = groq
        settingsStore.hubWebhookUrl = hub
        loadKeys()
        addYaleem(
            "Keys saved to encrypted storage on this phone. " +
                if (settingsStore.hasAnyAiKey) "/ai is ready." else "Add a Gemini or Groq key to use /ai.",
            "saved"
        )
    }
}
