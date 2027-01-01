package com.yaleem.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The router's network contract, checked without an Android device: every offline verb the
 * blueprint lists must be requiresNetwork=false, and only the four socket verbs true.
 */
class CommandsTest {

    @Test
    fun `blueprint offline verbs are all present and local`() {
        val expected = listOf(
            "flash", "volume", "battery", "open", "timer", "alarm",
            "note", "notes", "plan", "plans", "ui", "screen", "help"
        )
        expected.forEach { name ->
            val spec = Commands.byName(name)
            assertNotNull("missing command $name", spec)
            assertFalse("$name must not need data", spec!!.requiresNetwork)
        }
    }

    @Test
    fun `online verbs need a connection`() {
        listOf("ai", "hub", "vision", "news", "quiz").forEach { name ->
            val spec = Commands.byName(name)
            assertNotNull("missing command $name", spec)
            assertTrue("$name must need data", spec!!.requiresNetwork)
        }
    }

    @Test
    fun `aliases resolve to canonical commands`() {
        assertEquals("flash", Commands.canonical("torch"))
        assertEquals("screen", Commands.canonical("screenshot"))
        assertEquals("ai", Commands.canonical("ask"))
        assertEquals("data", Commands.canonical("mobile"))
        assertEquals("nothing-here", Commands.canonical("nothing-here"))
    }

    @Test
    fun `every alias points at a real command`() {
        Commands.ALIASES.values.forEach { target ->
            assertNotNull("alias target $target has no spec", Commands.byName(target))
        }
    }
}
