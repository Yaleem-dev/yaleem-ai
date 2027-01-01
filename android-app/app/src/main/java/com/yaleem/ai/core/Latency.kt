package com.yaleem.ai.core

/**
 * The wake → reply stopwatch (B3f).
 *
 * Six marks, in the order the blueprint names them:
 * wake_detected → greeting_played → stt_done → llm_first_token → tts_start → tts_end.
 *
 * [mark] stores the offset from the first mark of the turn in milliseconds, and [timeline]
 * renders it as one log line, so a single `logcat -s YaleemLatency` shows every stage.
 * Pure Kotlin (no android.util.Log), so the ordering and reset rules are unit-tested.
 */
object Latency {

    /** The canonical order — anything else is appended after these. */
    val EVENTS: List<String> = listOf(
        "wake_detected", "greeting_played", "stt_done",
        "llm_first_token", "tts_start", "tts_end"
    )

    private val marks = LinkedHashMap<String, Long>()
    private var origin: Long = 0L

    /** Optional sink: the service installs android.util.Log here, tests leave it null. */
    @Volatile
    var sink: ((String) -> Unit)? = null

    @Synchronized
    fun reset() {
        marks.clear()
        origin = System.nanoTime()
    }

    /** Records [event] and returns its offset in ms from the start of this turn. */
    @Synchronized
    fun mark(event: String): Long {
        if (origin == 0L) origin = System.nanoTime()
        val offset = (System.nanoTime() - origin) / 1_000_000L
        marks[event] = offset
        return offset
    }

    /** Marks only the first time — "llm_first_token" must not be overwritten by a later chunk. */
    @Synchronized
    fun markOnce(event: String): Long {
        if (marks.containsKey(event)) return marks[event] ?: 0L
        return mark(event)
    }

    @Synchronized
    fun has(event: String): Boolean = marks.containsKey(event)

    @Synchronized
    fun snapshot(): Map<String, Long> = LinkedHashMap(marks)

    /** "wake_detected=+0ms | greeting_played=+41ms | …" in canonical order. */
    @Synchronized
    fun timeline(): String {
        if (marks.isEmpty()) return "no marks"
        val ordered = ArrayList<String>(marks.size)
        for (name in EVENTS) if (marks.containsKey(name)) ordered.add(name)
        for (name in marks.keys) if (!EVENTS.contains(name)) ordered.add(name)
        return ordered.joinToString(" | ") { "$it=+${marks[it]}ms" }
    }

    /** Writes the timeline through [sink] and returns it. */
    @Synchronized
    fun report(tag: String = "YaleemLatency"): String {
        val line = timeline()
        sink?.invoke("$tag $line")
        return line
    }
}
