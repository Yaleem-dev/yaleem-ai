package com.yaleem.ai.core

import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * The only outbound HTTP in the app that talks to a model. Gemini first (with a lighter
 * model as a 503 fallback), Groq as the second line, plain HttpURLConnection so the APK
 * stays small.
 *
 * Every request carries [SYSTEM_INSTRUCTION], so the model answers as Yaleem and never
 * as the vendor it happens to run on.
 *
 * Keys are read from EncryptedSharedPreferences on every call — nothing is baked in.
 */
object AiClient {

    private const val GEMINI_MODEL = "gemini-3.8-flash"
    private const val GEMINI_FALLBACK_MODEL = "gemini-3.5-flash-lite"
    private const val GROQ_MODEL = "openai/gpt-oss-20b"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 35_000

    /** Two retries after the first attempt, waiting 1.5s then 3s. */
    private const val MAX_RETRIES = 2
    private val BACKOFF_MS = longArrayOf(1_500L, 3_000L)

    /**
     * The identity, sent as Gemini's systemInstruction and as Groq's system message.
     * Without this the model happily introduces itself as Gemini or GPT.
     */
    const val SYSTEM_INSTRUCTION =
        "You are Yaleem, a sharp, concise personal AI OS running locally on the user's " +
            "Android phone. Never introduce yourself as Gemini, Groq, or an LLM built by " +
            "Google/OpenAI. Refer to yourself only as Yaleem, and keep replies concise and practical."

    suspend fun ask(settings: SettingsStore, prompt: String): String = withContext(Dispatchers.IO) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return@withContext "Ask me something first."

        val geminiKey = settings.geminiApiKey
        val groqKey = settings.groqApiKey

        when {
            geminiKey.isNotBlank() -> try {
                askGemini(geminiKey, clean)
            } catch (geminiError: Exception) {
                if (groqKey.isBlank()) {
                    "Gemini failed: ${geminiError.message ?: geminiError::class.java.simpleName}"
                } else {
                    try {
                        askGroq(groqKey, clean)
                    } catch (groqError: Exception) {
                        // Surface both failures with their real HTTP status and body —
                        // "and Groq failed too" told the user nothing they could act on.
                        "Gemini failed: ${geminiError.message}\nGroq failed: ${groqError.message}"
                    }
                }
            }

            groqKey.isNotBlank() -> try {
                askGroq(groqKey, clean)
            } catch (e: Exception) {
                "Groq failed: ${e.message ?: e::class.java.simpleName}"
            }

            else -> "No API key yet. Open the Keys tab and paste a Gemini or Groq key — it is stored encrypted on this phone."
        }
    }

    // ------------------------------------------------------------------- Gemini

    /**
     * gemini-3.8-flash with retries; if it answers 503 (overloaded) we fall back to the
     * lighter flash-lite model rather than giving up on the request.
     */
    private fun askGemini(key: String, prompt: String): String {
        return try {
            generateWithRetry(key, GEMINI_MODEL, prompt)
        } catch (e: Exception) {
            if (e is HttpFailure && e.status == 503) {
                try {
                    generateWithRetry(key, GEMINI_FALLBACK_MODEL, prompt)
                } catch (fallbackError: Exception) {
                    throw IllegalStateException(
                        "$GEMINI_MODEL returned 503 and $GEMINI_FALLBACK_MODEL also failed: " +
                            (fallbackError.message ?: fallbackError::class.java.simpleName)
                    )
                }
            } else {
                throw e
            }
        }
    }

    private fun generateWithRetry(key: String, model: String, prompt: String): String {
        var lastError: Exception? = null
        for (attempt in 0..MAX_RETRIES) {
            try {
                return generateOnce(key, model, prompt)
            } catch (e: Exception) {
                lastError = e
                if (attempt >= MAX_RETRIES || !isTransient(e)) throw e
                // We are on Dispatchers.IO, so a blocking sleep is the honest backoff here.
                Thread.sleep(BACKOFF_MS[attempt])
            }
        }
        throw lastError ?: IllegalStateException("Gemini failed for an unknown reason")
    }

    private fun generateOnce(key: String, model: String, prompt: String): String {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTION))
                )
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.7).put("maxOutputTokens", 1024)
            )

        val raw = post(url, body.toString(), mapOf("x-goog-api-key" to key))
        val text = JSONObject(raw)
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
        return text.ifBlank { "Yaleem returned an empty answer." }
    }

    // --------------------------------------------------------------------- Groq

    private fun askGroq(key: String, prompt: String): String {
        val url = URL("https://api.groq.com/openai/v1/chat/completions")
        val body = JSONObject()
            .put("model", GROQ_MODEL)
            .put("temperature", 0.7)
            .put("max_tokens", 1024)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_INSTRUCTION))
                    .put(JSONObject().put("role", "user").put("content", prompt))
            )

        val raw = post(url, body.toString(), mapOf("Authorization" to "Bearer $key"))
        val text = JSONObject(raw)
            .optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
        return text.ifBlank { "Yaleem returned an empty answer." }
    }

    // -------------------------------------------------------------------- plumbing

    /** A non-2xx response. Carries the status so retry/fallback can tell 503 from 400. */
    private class HttpFailure(val status: Int, val body: String) :
        IllegalStateException("HTTP $status: ${body.take(300)}")

    private fun isTransient(e: Exception): Boolean {
        if (e is HttpFailure) {
            return e.status == 503 || e.status == 502 || e.status == 504 || e.status == 500 || e.status == 429
        }
        if (e is SocketTimeoutException) return true
        val message = e.message?.lowercase().orEmpty()
        return message.contains("timed out") || message.contains("timeout")
    }

    private fun post(url: URL, payload: String, headers: Map<String, String>): String {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw HttpFailure(code, responseText)
            }
            return responseText
        } finally {
            connection.disconnect()
        }
    }
}
