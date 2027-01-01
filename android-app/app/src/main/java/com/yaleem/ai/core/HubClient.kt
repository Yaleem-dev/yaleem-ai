package com.yaleem.ai.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Talks to the optional Node hub (B5).
 *
 * The phone already calls the hub for `.ai`-style commands; this adds the missing half —
 * asking the hub whether WhatsApp is actually paired and connected, so "is WhatsApp
 * connected?" has an answer instead of a guess.
 *
 * Blocking: call from Dispatchers.IO.
 */
object HubClient {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** "http://192.168.1.20:8787/inbound" → "http://192.168.1.20:8787" */
    internal fun baseUrl(webhook: String): String {
        val trimmed = webhook.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val cut = trimmed.lastIndexOf('/')
        return if (cut > 8) trimmed.substring(0, cut) else trimmed
    }

    /** One sentence, always true: what the hub said, or exactly why it could not be asked. */
    fun status(webhookUrl: String): String {
        val base = baseUrl(webhookUrl)
        if (base.isBlank()) {
            return "No hub URL yet — put your hub address (e.g. http://192.168.1.20:8787/inbound) " +
                "in the Keys tab."
        }
        return try {
            val request = Request.Builder().url("$base/health").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    "Hub answered HTTP ${response.code} at $base/health."
                } else {
                    val json = JSONObject(response.body?.string().orEmpty())
                    val connected = json.optBoolean("connected", false)
                    val threshold = json.optInt("threshold", 5)
                    if (connected) {
                        "Hub is up at $base and WhatsApp is connected (unread alert at $threshold)."
                    } else {
                        "Hub is up at $base but WhatsApp is not paired yet — run the hub, then " +
                            "enter the pairing code it prints (WhatsApp → Linked devices → Link with phone number)."
                    }
                }
            }
        } catch (e: Exception) {
            "Couldn't reach the hub at $base: ${e.message ?: e::class.java.simpleName}"
        }
    }
}
