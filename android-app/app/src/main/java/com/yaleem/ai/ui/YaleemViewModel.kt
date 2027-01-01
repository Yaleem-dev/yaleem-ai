package com.yaleem.ai.ui

import android.app.Application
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
import com.yaleem.ai.core.Network
import com.yaleem.ai.core.RouteKind
import com.yaleem.ai.core.VoiceController
import com.yaleem.ai.data.Inbound
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.Note
import com.yaleem.ai.data.Plan
import com.yaleem.ai.data.SettingsStore
import com.yaleem.ai.data.Turn
import com.yaleem.ai.service.WakeWordService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class ChatMessage(
    val id: Long,
    val role: String,
    val text: String,
    val badge: String = ""
)

private const val ROLE_USER = "user"
private const val ROLE_YALEEM = "yaleem"

class YaleemViewModel(app: Application) : AndroidViewModel(app) {

    private val router = CommandRouter(app)
    private val db = MemoryDb.get(app)
    private val settingsStore = SettingsStore(app)
    private val voice = VoiceController(app)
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

    private var nextId = 1L
    private val unregisterNetwork: () -> Unit

    init {
        voice.start()
        voiceMuted = voice.muted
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
                val badge = when (outcome.kind) {
                    RouteKind.INSTANT -> "⚡ on-device"
                    RouteKind.ANSWERED -> "🌐"
                    RouteKind.NEEDS_NETWORK -> "offline"
                    RouteKind.ERROR -> "!"
                }
                addYaleem(outcome.text, badge)

                pendingRetry = outcome.retry
                if (outcome.kind == RouteKind.NEEDS_NETWORK) {
                    // Re-check: the radio may have come back while the model was thinking.
                    online = Network.isOnline(getApplication())
                }
                // Read the reply aloud unless the user muted the voice.
                voiceMuted = voice.muted
                if (!voice.muted) voice.speak(outcome.text)
            } catch (cancelled: CancellationException) {
                // Stop was pressed. Leave a marker so the transcript isn't a dangling question.
                addYaleem("Stopped.", "cancelled")
            } finally {
                busy = false
                activeJob = null
                refreshMemory()
                main.post { voiceListening = WakeWordService.isRunning }
            }
        }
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
