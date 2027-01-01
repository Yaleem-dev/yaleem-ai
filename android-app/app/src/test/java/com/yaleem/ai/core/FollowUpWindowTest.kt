package com.yaleem.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B2 — the window opens for 8–10s, closes on expiry, and never stays hot. */
class FollowUpWindowTest {

    @Test
    fun `window length is clamped to 8-10 seconds`() {
        assertEquals(8_000L, FollowUpWindow.windowMs(1))
        assertEquals(10_000L, FollowUpWindow.windowMs(99))
        assertEquals(9_000L, FollowUpWindow.windowMs(FollowUpWindow.DEFAULT_SECONDS))
    }

    @Test
    fun `open then expired`() {
        val until = FollowUpWindow.open(nowMs = 1_000L, seconds = 9)
        assertEquals(10_000L, until)
        assertTrue(FollowUpWindow.isOpen(1_000L, until))
        assertTrue(FollowUpWindow.isOpen(9_999L, until))
        assertFalse(FollowUpWindow.isOpen(10_000L, until))
        assertFalse(FollowUpWindow.isOpen(20_000L, until))
    }

    @Test
    fun `a closed window is never open`() {
        val until = FollowUpWindow.close()
        assertEquals(0L, until)
        assertFalse(FollowUpWindow.isOpen(0L, until))
        assertFalse(FollowUpWindow.isOpen(999_999L, until))
    }

    @Test
    fun `remaining time never goes negative`() {
        assertEquals(5_000L, FollowUpWindow.remainingMs(5_000L, 10_000L))
        assertEquals(0L, FollowUpWindow.remainingMs(30_000L, 10_000L))
    }
}
