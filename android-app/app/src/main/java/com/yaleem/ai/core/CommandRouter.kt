package com.yaleem.ai.core

import android.content.Context
import com.yaleem.ai.data.MemoryDb
import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class RouteKind { INSTANT, ANSWERED, NEEDS_NETWORK, ERROR }

data class RouteOutcome(
    val text: String,
    val kind: RouteKind,
    /** The raw input, so the UI can replay it the moment data comes back on. */
    val retry: String? = null,
    /** Say this one line even while muted — the "Okay." that follows a STOP-INTENT. */
    val speakForce: Boolean = false,
    /** The reply was already spoken sentence by sentence while it streamed. */
    val streamed: Boolean = false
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

    /** Only the muted flag is ever read from here; the UI owns the TTS engine. */
    private val voice = VoiceController(context)

    /** Set by [dispatch] when the answer was already spoken while streaming (B3d). */
    @Volatile
    private var lastStreamed: Boolean = false

    fun requiresNetwork(input: String): Boolean {
        val parsed = parse(input) ?: return false
        return parsed.spec.requiresNetwork
    }

    suspend fun execute(input: String): RouteOutcome {
        val raw = input.trim()
        if (raw.isEmpty()) return RouteOutcome("Say something.", RouteKind.ERROR)

        // B1 — hard STOP-INTENT, before anything else: cut the voice, clear the buffer, go
        // quiet. No model call, no re-prompt, one spoken word of acknowledgement.
        if (StopIntent.hardStop(raw)) {
            VoiceController.stopAll()
            voice.stop()
            val quizWasActive = QuizMode.isActive(context)
            if (quizWasActive) QuizMode.cancel(context)
            db.addTurn("user", raw)
            db.addTurn("assistant", VoiceController.ACK)
            return RouteOutcome(
                if (quizWasActive) "${VoiceController.ACK} Quiz ended." else VoiceController.ACK,
                RouteKind.INSTANT,
                speakForce = true
            )
        }
        if (StopIntent.endsConversation(raw)) {
            VoiceController.stopAll()
            val quizWasActive = QuizMode.isActive(context)
            if (quizWasActive) QuizMode.cancel(context)
            db.addTurn("user", raw)
            db.addTurn("assistant", "Okay.")
            return RouteOutcome(
                if (quizWasActive) "Okay. Quiz ended." else "Okay.",
                RouteKind.INSTANT,
                speakForce = true
            )
        }

        // Voice on/off: "don't talk" mutes until "talk again" — a different ask from "stop".
        if (VoiceController.isMutePhrase(raw)) {
            voice.muted = true
            db.addTurn("user", raw)
            db.addTurn("assistant", "Going quiet.")
            return RouteOutcome(
                "Going quiet — I'll stop reading replies aloud. Say \"talk again\" to turn the voice back on.",
                RouteKind.INSTANT
            )
        }
        if (VoiceController.isUnmutePhrase(raw)) {
            voice.muted = false
            db.addTurn("user", raw)
            db.addTurn("assistant", "Talking again.")
            return RouteOutcome("Voice is back on.", RouteKind.INSTANT)
        }

        // A running quiz takes plain answers: no slash, no routing decision, no model call
        // until the last answer is in and it is time to grade.
        if (QuizMode.isActive(context) &&
            !raw.startsWith("/") && !raw.startsWith(".yaleem ", ignoreCase = true)
        ) {
            db.addTurn("user", raw)
            val graded = QuizMode.submit(context, settings, raw)
            db.addTurn("assistant", graded)
            return RouteOutcome(graded, RouteKind.ANSWERED)
        }

        // Plain English that maps to a real action runs on the phone BEFORE any model call,
        // so the reply is the actual result ("No installed app matches \"X\"") rather than
        // a model inventing "Opening X."
        val looksLikeCommand = raw.startsWith("/") || raw.startsWith(".yaleem ", ignoreCase = true)
        if (!looksLikeCommand) {
            val action = try {
                NaturalActions.run(raw, device, context)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                "Action failed: ${e.message ?: e::class.java.simpleName}"
            }
            if (action != null) {
                db.addTurn("user", raw)
                db.addTurn("assistant", action)
                return RouteOutcome(action, RouteKind.INSTANT)
            }
        }

        val parsed = parse(raw) ?: return RouteOutcome(
            "I don't know that command. Type /help for the list.",
            RouteKind.ERROR
        )

        val spec = parsed.spec
        if (spec.requiresNetwork && !Network.isOnline(context)) {
            db.addTurn("user", raw)
            db.addTurn("assistant", "[offline: /${spec.name} parked]")
            return RouteOutcome(
                "Boss, you're offline — /${spec.name} needs data. Should I switch mobile data on?",
                RouteKind.NEEDS_NETWORK,
                retry = raw
            )
        }

        db.addTurn("user", raw)

        return try {
            lastStreamed = false
            val text = dispatch(parsed, raw)
            db.addTurn("assistant", text)
            if (spec.requiresNetwork) Latency.markOnce("llm_first_token")
            RouteOutcome(
                text,
                if (spec.requiresNetwork) RouteKind.ANSWERED else RouteKind.INSTANT,
                streamed = lastStreamed
            )
        } catch (cancelled: CancellationException) {
            // Stop was pressed. CancellationException extends IllegalStateException, so a
            // bare catch(Exception) used to turn Stop into "That failed: StandaloneCoroutine
            // was cancelled" — a red error bubble for a button the user just pressed.
            throw cancelled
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
            Commands.PLAN.name -> {
                val raw = args.trim()
                // "/plan add <text>" and "/plan <text>" both write; "add " is only
                // stripped when a space follows, so "address the leak" keeps its word.
                val text = if (raw.length > 4 && raw.substring(0, 4).equals("add ", ignoreCase = true)) {
                    raw.substring(4).trim()
                } else {
                    raw
                }
                if (text.isEmpty()) {
                    "What's the plan? /plan <text> — or /plans to see what's stored."
                } else {
                    val id = db.addPlanText(text)
                    val saved = db.recentPlans(1).firstOrNull()
                    if (id <= 0 || saved == null) {
                        "Could not save that plan."
                    } else {
                        // Also register the plan with the proactive loop: plans.json gets
                        // topic + deadline + status + last_checked and arms the check-in.
                        runCatching { PlanStore.put(context, id, saved.title.ifBlank { text }) }
                        buildString {
                            append("Plan saved: ")
                            append(saved.title)
                            if (saved.body.isNotBlank()) append("\n").append(saved.body)
                            append("\n").append(db.recentPlans(50).size).append(" plan(s) stored.")
                        }
                    }
                }
            }
            Commands.PLANS.name -> {
                val plans = db.recentPlans(50)
                if (plans.isEmpty()) {
                    "No plans stored yet."
                } else {
                    "You have ${plans.size} plan(s):\n\n" + plans.joinToString("\n\n") { plan ->
                        "[${plan.status}] ${plan.title}" +
                            if (plan.body.isNotBlank()) "\n${plan.body}" else ""
                    }
                }
            }
            Commands.UI.name -> device.uiAction(args)
            Commands.SCREEN.name -> device.screenshot()
            Commands.HELP.name -> helpText()
            Commands.HUB.name -> withContext(Dispatchers.IO) { HubClient.status(settings.hubWebhookUrl) }
            Commands.CALENDAR.name -> CalendarBridge.today(context)
            Commands.EVENT.name -> {
                val phrase = args.trim()
                if (phrase.isEmpty()) {
                    "What's the event? Try: /event Gym at 18:30"
                } else {
                    val result = CalendarBridge.addEventFromPhrase(context, phrase)
                    if (result.startsWith("Event saved")) {
                        // Stored in plans/SQLite as well, so memory can recall it.
                        val id = db.addPlanText("Event: $phrase")
                        if (id > 0) runCatching { PlanStore.put(context, id, "Event: $phrase") }
                    }
                    result
                }
            }
            Commands.RECORD.name -> "Tap the mic button next to the chat box to record a voice note, " +
                "then tap it again to stop and transcribe."
            Commands.DATA.name -> {
                val outcome = withContext(Dispatchers.IO) { MobileData.enable(context) }
                if (outcome.enabled) outcome.message else "Couldn't turn data on: ${outcome.message}"
            }
            Commands.VISION.name -> device.visionScreen(args.trim())
            Commands.NEWS.name -> {
                val topic = args.trim()
                val titles = try {
                    withContext(Dispatchers.IO) { News.fetchTitles(topic.ifBlank { null }) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    null
                }
                if (titles == null) {
                    "Couldn't reach Google News — check the connection and try /news again."
                } else if (titles.isEmpty()) {
                    "Google News sent no headlines" + if (topic.isBlank()) "." else " for \"$topic\"."
                } else {
                    val briefing = AiClient.ask(settings, newsPrompt(topic, titles))
                    // No key, or a model failure, still leaves the headlines themselves useful.
                    if (AiClient.isFailure(briefing)) {
                        "Top headlines:\n" + titles.joinToString("\n") { "• $it" }
                    } else {
                        briefing
                    }
                }
            }
            Commands.QUIZ.name -> QuizMode.start(context, settings, args.trim())
            Commands.AI.name -> {
                val prompt = buildContext(args.ifBlank { raw })
                // B3d — speak the first sentence while the rest is still generating.
                var spokenAny = false
                val full = StreamingAsk.askStreaming(settings, prompt) { sentence ->
                    if (VoiceController.speakStream(sentence)) spokenAny = true
                }
                lastStreamed = spokenAny
                full
            }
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

    private fun newsPrompt(topic: String, titles: List<String>): String = buildString {
        append("Summarise today's news")
        if (topic.isNotBlank()) append(" about \"$topic\"")
        append(" for a spoken briefing. Headlines:\n")
        titles.forEach { append("- ").append(it).append("\n") }
        append("Three sentences maximum, plain language, no URLs.")
    }

    private suspend fun buildContext(prompt: String): String {
        val recent = db.recentTurns(12).filter { it.role == "assistant" || it.role == "user" }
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
