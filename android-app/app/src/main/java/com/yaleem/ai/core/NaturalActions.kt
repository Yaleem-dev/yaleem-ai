package com.yaleem.ai.core

import android.content.Context
import java.util.Locale

/**
 * Plain English → real DeviceController calls.
 *
 * The point is honesty: when the user types "open Spotify" the app must actually launch
 * Spotify, not let a model reply "Opening Spotify." and do nothing. Anything this class
 * recognises is executed on the phone BEFORE the model is consulted, and its real result
 * (including "No installed app matches X") is what gets shown.
 *
 * Returns null when the sentence is not an action, in which case the router falls through
 * to /ai.
 */
object NaturalActions {

    /** Kotlin forbids const on RegexOption — a Set<RegexOption> val is what Regex takes. */
    private val FLAGS = setOf(RegexOption.IGNORE_CASE)

    private val SCREENSHOT = Regex(
        "^(?:please\\s+)?(?:take\\s+|grab\\s+|capture\\s+)?(?:a\\s+)?(?:screenshot|screen shot|screen capture|screen)$",
        FLAGS
    )

    private val PLAY = Regex(
        "^(?:play|put on)\\s+(?:the\\s+)?(?:song\\s+|music\\s+|track\\s+|tune\\s+)?(.{1,80})$",
        FLAGS
    )

    private val SWITCH_TO = Regex(
        "^switch(?:\\s+(?:the\\s+)?(?:song|music|track|tune))?\\s+to\\s+(.{1,80})$",
        FLAGS
    )

    private val ADD_EVENT = Regex(
        "^(?:add|create|schedule|new)\\s+(?:an?\\s+)?event\\s+(.{2,60})$",
        FLAGS
    )

    private val CALENDAR_TODAY = Regex(
        "^(?:what(?:'s| is)?\\s+(?:on\\s+)?(?:my\\s+)?calendar(?:\\s+today)?|calendar\\s+today|(?:my\\s+)?agenda\\s+today|whats on my calendar today)$",
        FLAGS
    )

    private val OPEN = Regex(
        "^(?:open|launch|start|run)\\s+(.{2,60})$",
        FLAGS
    )

    private val DURATION = Regex(
        "(\\d+)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b",
        FLAGS
    )

    private val CLOCK = Regex(
        "(\\d{1,2})[:.](\\d{2})\\s*(am|pm)?",
        FLAGS
    )

    private val LABEL_PREFIX = Regex(
        "^(?:set|start|create|put|make|add)?\\s*(?:a|an|the|me)?\\s*(?:timer|alarm|reminder)?\\s*(?:for|at|in|to)?\\s*",
        FLAGS
    )

    suspend fun run(input: String, device: DeviceController, context: Context): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.US)

        if (SCREENSHOT.matches(lower)) {
            return device.screenshot()
        }

        // B8 — calendar, before any model is asked: "what's on my calendar today",
        // "add event Gym at 18:30".
        if (CALENDAR_TODAY.matches(lower)) {
            return CalendarBridge.today(context)
        }
        ADD_EVENT.matchEntire(text)?.let { match ->
            val phrase = match.groupValues[1].trim()
            if (phrase.length >= 2) return CalendarBridge.addEventFromPhrase(context, phrase)
        }

        PLAY.matchEntire(text)?.let { match ->
            val query = match.groupValues[1].trim()
            if (query.length >= 2) return device.playSong(query)
        }

        SWITCH_TO.matchEntire(text)?.let { match ->
            val query = match.groupValues[1].trim()
            if (query.length >= 2) return device.playSong(query)
        }

        if (lower.contains("alarm")) {
            val clock = extractClockTime(text)
                ?: return "Give me a time like 06:30 — try \"set an alarm for 06:30 gym\"."
            return device.setAlarm(clock.first, cleanLabel(clock.second))
        }

        if (lower.contains("timer") || lower.contains("countdown")) {
            val duration = extractDuration(text)
                ?: return "How long? Try \"set a timer for 10 minutes\" or \"/timer 5m\"."
            return device.setTimer(duration.first, cleanLabel(duration.second))
        }

        OPEN.matchEntire(text)?.let { match ->
            val target = match.groupValues[1].trim()
            if (target.length >= 2) return device.openApp(target)
        }

        return null
    }

    // ------------------------------------------------------------------ parsing

    /** "10 minutes" → "10m", "30 sec" → "30s", "2 hours" → "2h"; leftover text is the label. */
    private fun extractDuration(text: String): Pair<String, String>? {
        val match = DURATION.find(text) ?: run {
            // A bare "set a timer for 10" is minutes — the same reading /timer 20 uses.
            if (!text.lowercase(Locale.US).contains("timer")) return null
            val bare = Regex("(?:timer|countdown)\\s*(?:for)?\\s*(\\d+)", FLAGS).find(text) ?: return null
            return "${bare.groupValues[1]}m" to text.removeRange(bare.range)
        }
        val amount = match.groupValues[1]
        val unit = match.groupValues[2].lowercase(Locale.US)
        val token = when {
            unit.startsWith("h") -> "${amount}h"
            unit.startsWith("s") -> "${amount}s"
            else -> "${amount}m"
        }
        return token to text.removeRange(match.range)
    }

    /** "alarm for 6:30 am" → ("06:30", leftover label). */
    private fun extractClockTime(text: String): Pair<String, String>? {
        val match = CLOCK.find(text) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        val suffix = match.groupValues[3].lowercase(Locale.US)
        if (suffix == "pm" && hour < 12) hour += 12
        if (suffix == "am" && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) return null
        val stamp = String.format(Locale.US, "%02d:%02d", hour, minute)
        return stamp to text.removeRange(match.range)
    }

    /** Drops the scaffolding ("set a timer for", "please", stray punctuation) from a label. */
    private fun cleanLabel(raw: String): String {
        var label = raw.replace(Regex("\\s+"), " ").trim()
        label = label.replace(LABEL_PREFIX, " ")
        label = label.replace(Regex("\\bplease\\b", FLAGS), " ")
        label = label.replace(Regex("^to\\s+", FLAGS), "")
        label = label.replace(Regex("\\s+"), " ").trim()
        return label.trim(',', '.', ':', '-', '!', '?').trim()
    }
}
