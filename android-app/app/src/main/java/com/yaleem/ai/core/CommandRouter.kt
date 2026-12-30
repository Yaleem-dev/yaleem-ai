package com.yaleem.ai.core

import android.content.Context
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.SettingsStore

enum class RouteKind { INSTANT, ANSWERED, NEEDS_NETWORK, ERROR }

data class RouteOutcome(
    val text: String,
    val kind: RouteKind,
    /** The raw input, so the UI can replay it the moment data comes back on. */
    val retry: String? = null
)

/**
 * The 0ms router.
 *
 * Offline commands never leave this class — they hit the CameraManager, AudioManager,
 * AlarmManager and the local SQLite memory and answer immediately. Online commands
 * are checked against ConnectivityManager *before* a socket is opened: if the radio is
 * off the router parks the command and the UI offers to turn mobile data on, instead of
 * failing with a timeout.
 */
class CommandRouter(private val context: Context) {

    private val db = MemoryDb.get(context)
    private val settings = SettingsStore(context)
    private val device = DeviceController(context)

    fun requiresNetwork(input: String): Boolean {
        val parsed = parse(input) ?: return false
        return parsed.spec.requiresNetwork
    }

    suspend fun execute(input: String): RouteOutcome {
        val raw = input.trim()
        if (raw.isEmpty()) return RouteOutcome("Say something.", RouteKind.ERROR)

        val parsed = parse(raw) ?: return RouteOutcome(
            "I don't know that command. Type /help for the list.",
            RouteKind.ERROR
        )

        val spec = parsed.spec
        if (spec.requiresNetwork && !Network.isOnline(context)) {
            db.addTurn("user", raw)
            db.addTurn("assistant", "[offline: /${spec.name} parked]")
            return RouteOutcome(
                "I need a connection for /${spec.name}. Data is off — turn on mobile data and I'll run it right away.",
                RouteKind.NEEDS_NETWORK,
                retry = raw
            )
        }

        db.addTurn("user", raw)

        return try {
            val text = dispatch(parsed, raw)
            db.addTurn("assistant", text)
            RouteOutcome(text, if (spec.requiresNetwork) RouteKind.ANSWERED else RouteKind.INSTANT)
        } catch (e: Exception) {
            val text = "That failed: ${e.message ?: e::class.java.simpleName}"
            db.addTurn("assistant", text)
            RouteOutcome(text, RouteKind.ERROR)
        }
    }

    // ------------------------------------------------------------------ dispatch

    private suspend fun dispatch(parsed: Parsed, raw: String): String {
        val args = parsed.args
        return when (parsed.spec.name) {
            Commands.FLASH.name -> device.toggleTorch()
            Commands.VOLUME.name -> device.volume(args)
            Commands.BATTERY.name -> device.battery()
            Commands.OPEN.name -> device.openApp(args)
            Commands.TIMER.name -> {
                val (minutes, label) = splitFirst(args)
                device.setTimer(minutes, label)
            }
            Commands.ALARM.name -> {
                val (time, label) = splitFirst(args)
                device.setAlarm(time, label)
            }
            Commands.NOTE.name -> {
                val text = args.trim()
                if (text.isEmpty()) "What should I remember?" else {
                    db.addNote(text)
                    "Noted."
                }
            }
            Commands.NOTES.name -> {
                val q = args.trim()
                if (q.isEmpty()) {
                    val notes = db.recentNotes(10)
                    if (notes.isEmpty()) "No notes yet. /note <text> to add one."
                    else notes.joinToString("\n") { "• ${it.text}" }
                } else {
                    val hits = db.searchNotes(q)
                    if (hits.isEmpty()) "Nothing in your notes matches \"$q\"."
                    else hits.joinToString("\n") { "• ${it.text}" }
                }
            }
            Commands.PLANS.name -> {
                val plans = db.recentPlans(10)
                if (plans.isEmpty()) "No plans stored yet."
                else plans.joinToString("\n\n") { "[${it.status}] ${it.title}\n${it.body}" }
            }
            Commands.UI.name -> device.uiAction(args)
            Commands.SCREEN.name -> device.screenshot()
            Commands.HELP.name -> helpText()
            Commands.HUB.name -> "The hub is a separate service — /ai is what this phone can send."
            Commands.AI.name -> AiClient.ask(settings, buildContext(args.ifBlank { raw }))
            else -> "Unhandled command."
        }
    }

    // -------------------------------------------------------------------- parsing

    private data class Parsed(val spec: CommandSpec, val args: String)

    private fun parse(input: String): Parsed? {
        val cleaned = input.trim()
            .removePrefix(".yaleem ")
            .removePrefix("/")
        if (cleaned.isEmpty()) return null

        val tokens = cleaned.split(Regex("\\s+"), limit = 2)
        val head = tokens[0].lowercase()
        val args = tokens.getOrElse(1) { "" }

        val canonical = Commands.canonical(head)
        val spec = Commands.byName(canonical)
        if (spec != null) return Parsed(spec, args)

        // An unknown "/word" is a typo, not a prompt — say so instead of burning a model call.
        if (input.trimStart().startsWith("/") || input.trimStart().startsWith(".yaleem ")) return null

        // Anything else is natural language: route it to the model.
        return Parsed(Commands.AI, cleaned)
    }

    private suspend fun buildContext(prompt: String): String {
        val recent = db.recentTurns(6).filter { it.role == "assistant" || it.role == "user" }
        if (recent.isEmpty()) return prompt
        val history = recent.joinToString("\n") { "${it.role}: ${it.content.take(300)}" }
        return "Recent conversation (for context):\n$history\n\nUser: $prompt"
    }

    private fun splitFirst(args: String): Pair<String, String> {
        val trimmed = args.trim()
        val idx = trimmed.indexOf(' ')
        return if (idx < 0) trimmed to "" else trimmed.substring(0, idx) to trimmed.substring(idx + 1)
    }

    private fun helpText(): String = buildString {
        appendLine("Yaleem commands — ⚡ = on-device, 🌐 = needs data")
        Commands.ALL.forEach { spec ->
            val badge = if (spec.requiresNetwork) "🌐" else "⚡"
            appendLine("$badge ${spec.usage}")
        }
        append("Anything you type without a slash goes to /ai, and /ai uses your Gemini key (Groq as fallback).")
    }
}
