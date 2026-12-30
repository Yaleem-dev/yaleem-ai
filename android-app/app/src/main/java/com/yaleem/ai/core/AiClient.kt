package com.yaleem.ai.core

import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The only outbound HTTP in the app that talks to a model. Gemini first, Groq as the
 * fallback, plain HttpURLConnection so the APK stays small.
 *
 * Keys are read from EncryptedSharedPreferences on every call — nothing is baked in.
 */
object AiClient {

    private const val GEMINI_MODEL = "gemini-2.0-flash"
    private const val GROQ_MODEL = "llama-3.3-70b-versatile"
    private const val TIMEOUT_MS = 45_000

    suspend fun ask(settings: SettingsStore, prompt: String): String = withContext(Dispatchers.IO) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return@withContext "Ask me something first."

        val geminiKey = settings.geminiApiKey
        val groqKey = settings.groqApiKey

        when {
            geminiKey.isNotBlank() -> try {
                askGemini(geminiKey, clean)
            } catch (e: Exception) {
                if (groqKey.isNotBlank()) {
                    runCatching { askGroq(groqKey, clean) }
                        .getOrElse { "Gemini failed (${e.message}) and Groq failed too." }
                } else {
                    "Gemini call failed: ${e.message}"
                }
            }

            groqKey.isNotBlank() -> try {
                askGroq(groqKey, clean)
            } catch (e: Exception) {
                "Groq call failed: ${e.message}"
            }

            else -> "No API key yet. Open the Keys tab and paste a Gemini or Groq key — it is stored encrypted on this phone."
        }
    }

    // ------------------------------------------------------------------- Gemini

    private fun askGemini(key: String, prompt: String): String {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent")
        val body = JSONObject()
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
        val json = JSONObject(raw)
        val text = json
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
        return text.ifBlank { "Gemini returned an empty answer." }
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
                JSONArray().put(JSONObject().put("role", "user").put("content", prompt))
            )

        val raw = post(url, body.toString(), mapOf("Authorization" to "Bearer $key"))
        val json = JSONObject(raw)
        val text = json
            .optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
        return text.ifBlank { "Groq returned an empty answer." }
    }

    // -------------------------------------------------------------------- plumbing

    private fun post(url: URL, payload: String, headers: Map<String, String>): String {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: ${responseText.take(220)}")
            }
            return responseText
        } finally {
            connection.disconnect()
        }
    }
}
