package com.yaleem.ai.ui

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yaleem.ai.core.CommandRouter
import com.yaleem.ai.core.Network
import com.yaleem.ai.core.RouteKind
import com.yaleem.ai.data.Inbound
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.Note
import com.yaleem.ai.data.Plan
import com.yaleem.ai.data.SettingsStore
import com.yaleem.ai.data.Turn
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
    private val main = Handler(Looper.getMainLooper())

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

    private var nextId = 1L
    private val unregisterNetwork: () -> Unit

    init {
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
        unregisterNetwork()
        super.onCleared()
    }

    // -------------------------------------------------------------------- chat

    fun send(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || busy) return

        addUser(text)
        busy = true

        viewModelScope.launch {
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
            busy = false
            refreshMemory()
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
