package com.yaleem.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutTest {

    @Test
    fun `marker is stripped and the command returned`() {
        assertEquals("flash", Shortcut.strip(".yaleem flash"))
        assertEquals("what's on my calendar", Shortcut.strip(".yaleem what's on my calendar"))
        assertEquals("notes", Shortcut.strip("  .yaleem: notes  "))
        assertEquals("timer 5m", Shortcut.strip("/yaleem timer 5m"))
        assertEquals("battery", Shortcut.strip("yaleem battery"))
    }

    @Test
    fun `prose without a marker is not a shortcut`() {
        assertNull(Shortcut.strip("yaleem is a nice name"))
        assertNull(Shortcut.strip("hello there"))
        assertNull(Shortcut.strip(".yaleem "))
        assertNull(Shortcut.strip(""))
        assertFalse(Shortcut.has("just chatting"))
    }

    @Test
    fun `has agrees with strip`() {
        assertTrue(Shortcut.has(".yaleem battery"))
        assertTrue(Shortcut.has("yaleem, notes tax"))
    }
}
