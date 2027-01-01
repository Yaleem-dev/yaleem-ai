package com.yaleem.ai.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B1 — every phrase the report names must be a hard stop, and it must not be a substring match. */
class StopIntentTest {

    @Test
    fun `the reported phrases are hard stops`() {
        listOf("shut up", "keep quiet", "wait", "stop", "be quiet", "cancel", "silence").forEach {
            assertTrue("expected hardStop for \"$it\"", StopIntent.hardStop(it))
        }
    }

    @Test
    fun `wake word prefix is stripped before matching`() {
        assertTrue(StopIntent.hardStop("Yaleem, stop"))
        assertTrue(StopIntent.hardStop("hey yaleem shut up"))
        assertTrue(StopIntent.hardStop("keep quiet yaleem"))
        assertTrue(StopIntent.hardStop("STOP!!"))
    }

    @Test
    fun `a command that merely contains the word is not a stop`() {
        assertFalse(StopIntent.hardStop("stop the timer"))
        assertFalse(StopIntent.hardStop("set a timer for 5 minutes"))
        assertFalse(StopIntent.hardStop(""))
    }

    @Test
    fun `end phrases close the conversation`() {
        assertTrue(StopIntent.endsConversation("that's all"))
        assertTrue(StopIntent.endsConversation("thank you"))
        assertTrue(StopIntent.endsConversation("thanks yaleem"))
        assertFalse(StopIntent.endsConversation("stop"))
    }

    @Test
    fun `matches covers both grades`() {
        assertTrue(StopIntent.matches("stop"))
        assertTrue(StopIntent.matches("thank you"))
        assertFalse(StopIntent.matches("what's the weather"))
    }
}
