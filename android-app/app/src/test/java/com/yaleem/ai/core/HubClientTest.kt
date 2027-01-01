package com.yaleem.ai.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** B5 — the hub base URL is derived from the saved webhook without guessing. */
class HubClientTest {

    @Test
    fun `inbound webhook is reduced to its base`() {
        assertEquals("http://192.168.1.20:8787", HubClient.baseUrl("http://192.168.1.20:8787/inbound"))
        assertEquals("http://192.168.1.20:8787", HubClient.baseUrl("http://192.168.1.20:8787/inbound/"))
        assertEquals("https://hub.example.com:443", HubClient.baseUrl("https://hub.example.com:443/inbound"))
    }

    @Test
    fun `blank or bare host stays sane`() {
        assertEquals("", HubClient.baseUrl(""))
        assertEquals("", HubClient.baseUrl("   "))
        assertEquals("http://10.0.0.5:8787", HubClient.baseUrl("http://10.0.0.5:8787"))
    }
}
