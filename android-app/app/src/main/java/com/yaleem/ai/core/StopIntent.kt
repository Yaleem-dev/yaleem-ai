package com.yaleem.ai.core

import java.util.Locale

/**
 * The hard STOP-INTENT, shared by the wake service, the TTS path and the router (B1).
 *
 * Two grades, because "stop talking" and "we're finished" are different asks:
 *
 *  - [hardStop]  — shut up right now: silence the engine, drop the listen buffer, go IDLE.
 *  - [endsConversation] — close the follow-up window without pretending the user shouted.
 *
 * Matching is on the *whole* utterance after normalisation, never a substring, so
 * "stop the timer" is still a command the router handles while a bare "stop" is a stop.
 * Pure Kotlin — no Android imports — so the phrase table is unit-tested on the JVM.
 */
object StopIntent {

    /** Silence now. Includes every form the user asked for plus the common short variants. */
    private val HARD_STOP: Set<String> = setOf(
        "stop", "stop it", "stop talking", "stop listening", "stop now",
        "shut up", "shutup", "shut it", "shush", "hush",
        "keep quiet", "quiet", "be quiet", "be quiet now", "quiet please", "ssh",
        "wait", "wait a minute", "wait a second", "hold on", "hold on a second",
        "cancel", "cancel that", "silence", "silent", "enough", "that's enough",
        "mute", "mute voice", "mute yourself", "never mind", "nevermind", "no more",
        "cut it", "cut it out", "stop please"
    )

    /** We are done talking — close the window, do not re-prompt. */
    private val END_CONVERSATION: Set<String> = setOf(
        "that's all", "thats all", "that's it", "thats it", "that will be all",
        "thank you", "thanks", "thanks a lot", "thank you yaleem", "no thanks",
        "nothing else", "nothing more", "i'm done", "im done", "done", "we're done",
        "were done", "bye", "goodbye", "good bye", "see you"
    )

    /** "hey Yaleem, wait" → "wait", so one table covers every way the wake word is spoken. */
    private val LEAD_WAKE = Regex("^(?:(?:hey|hi|ok|okay)\\s+)?yaleem[,\\s]+")
    private val TRAIL_WAKE = Regex("\\s+yaleem$")
    private val TRAILING_JUNK = Regex("[!.,?…\\s]+$")
    private val SPACES = Regex("\\s+")

    fun normalize(text: String): String = text.trim()
        .lowercase(Locale.US)
        .replace(LEAD_WAKE, "")
        .replace(TRAILING_JUNK, "")
        .replace(TRAIL_WAKE, "")
        .replace(TRAILING_JUNK, "")
        .replace(SPACES, " ")
        .trim()

    /** "shut up" / "stop" / "keep quiet" — cut the audio and go idle. */
    fun hardStop(text: String): Boolean {
        val n = normalize(text)
        return n.isNotEmpty() && HARD_STOP.contains(n)
    }

    /** "that's all" / "thank you" — end the conversation politely. */
    fun endsConversation(text: String): Boolean {
        val n = normalize(text)
        return n.isNotEmpty() && END_CONVERSATION.contains(n)
    }

    /** Either grade: anything that should not reach a model at all. */
    fun matches(text: String): Boolean = hardStop(text) || endsConversation(text)
}
