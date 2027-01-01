package com.yaleem.ai.core

/**
 * The continuous-conversation window (B2).
 *
 * After a wake-triggered reply the mic stays open for one more sentence without the wake
 * word. The window is deliberately short and always closes — on silence, on a STOP-INTENT,
 * on an end phrase — so the microphone is never hot indefinitely.
 *
 * Pure arithmetic on purpose: the boundary conditions are unit-tested, and the service
 * holds no timing logic of its own.
 */
object FollowUpWindow {

    /** Configurable, but clamped to the 8–10s the user asked for. */
    const val MIN_SECONDS = 8
    const val MAX_SECONDS = 10
    const val DEFAULT_SECONDS = 9

    fun windowMs(seconds: Int): Long = seconds.coerceIn(MIN_SECONDS, MAX_SECONDS) * 1000L

    /** Epoch-ms until which a bare utterance still counts as the command. */
    fun open(nowMs: Long, seconds: Int = DEFAULT_SECONDS): Long = nowMs + windowMs(seconds)

    fun close(): Long = 0L

    fun isOpen(nowMs: Long, untilMs: Long): Boolean = untilMs > 0L && nowMs < untilMs

    fun remainingMs(nowMs: Long, untilMs: Long): Long = (untilMs - nowMs).coerceAtLeast(0L)
}
