package com.yaleem.ai.core

import org.junit.Assert.assertTrue
import org.junit.Test

/** B3f — the six marks appear in canonical order and markOnce does not overwrite. */
class LatencyTest {

    @Test
    fun `timeline lists every mark in canonical order`() {
        Latency.reset()
        Latency.mark("tts_end")
        Latency.mark("wake_detected")
        Latency.mark("greeting_played")
        Latency.mark("stt_done")
        Latency.mark("tts_start")

        val line = Latency.timeline()
        val order = listOf("wake_detected", "greeting_played", "stt_done", "tts_start", "tts_end")
        var cursor = -1
        for (name in order) {
            val at = line.indexOf(name)
            assertTrue("$name missing from \"$line\"", at > cursor)
            cursor = at
        }
        assertTrue(line.contains("ms"))
    }

    @Test
    fun `markOnce does not overwrite the first token time`() {
        Latency.reset()
        Latency.mark("wake_detected")
        val first = Latency.markOnce("llm_first_token")
        val second = Latency.markOnce("llm_first_token")
        assertTrue("markOnce must keep the earliest value", second == first)
        assertTrue(Latency.has("llm_first_token"))
    }

    @Test
    fun `reset clears the previous turn`() {
        Latency.reset()
        Latency.mark("wake_detected")
        Latency.reset()
        assertTrue(Latency.timeline() == "no marks")
    }
}
