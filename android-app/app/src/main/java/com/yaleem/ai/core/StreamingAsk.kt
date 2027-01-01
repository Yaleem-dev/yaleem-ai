package com.yaleem.ai.core

import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Token streaming for the voice path (B3d).
 *
 * Waiting for a whole answer before the first syllable is what made wake → reply feel slow.
 * Gemini's SSE endpoint hands back one candidate chunk at a time; [askStreaming] accumulates
 * the text and calls [onSentence] the moment a sentence (or ~120 chars) is complete, so TTS
 * starts speaking while the rest is still generating.
 *
 * Falls back to the plain non-streaming call when the key is missing, the request fails, or
 * nothing was streamed — the caller then behaves exactly as before. Every failure is reported
 * verbatim; nothing here invents an answer.
 */
object StreamingAsk {

    private const val MODEL = "gemini-3.8-flash"
    private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
    private const val SENTENCE_FLUSH_CHARS = 120
    private const val READ_TIMEOUT_SEC = 35L

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Streams the answer, calling [onSentence] for each completed sentence, and returns the
     * full text. Returns the plain [AiClient] answer when streaming is not possible.
     */
    suspend fun askStreaming(
        settings: SettingsStore,
        prompt: String,
        onSentence: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val key = settings.geminiApiKey
        if (key.isBlank()) return@withContext AiClient.ask(settings, prompt)

        val streamed = try {
            stream(key, MODEL, prompt, onSentence)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // 503 on the big model: try the lite one once, with the same streaming path.
            val status = e.message.orEmpty()
            if (status.contains("503")) {
                try {
                    stream(key, FALLBACK_MODEL, prompt, onSentence)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (fallback: Exception) {
                    null
                }
            } else {
                null
            }
        }

        if (!streamed.isNullOrBlank()) return@withContext streamed
        // Streaming produced nothing — the non-streaming path is the safety net.
        AiClient.ask(settings, prompt)
    }

    private fun stream(
        key: String,
        model: String,
        prompt: String,
        onSentence: (String) -> Unit
    ): String? {
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", AiClient.SYSTEM_INSTRUCTION))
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
                JSONObject().put("temperature", 0.7).put("maxOutputTokens", 320)
            )

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(JSON))
            .build()

        val full = StringBuilder()
        val pending = StringBuilder()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${response.body?.string()?.take(200).orEmpty()}")
            }
            val source = response.body?.source() ?: return null
            while (!source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue

                val chunk = runCatching {
                    JSONObject(payload)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                }.getOrDefault("")
                if (chunk.isEmpty()) continue

                full.append(chunk)
                pending.append(chunk)

                // Speak as soon as a sentence lands, so the user hears something immediately.
                while (true) {
                    val text = pending.toString()
                    val end = text.indexOfFirst { it == '.' || it == '!' || it == '?' || it == '\n' }
                    if (end >= 0 && end + 1 <= text.length) {
                        val sentence = text.substring(0, end + 1).trim()
                        if (sentence.isNotEmpty()) onSentence(sentence)
                        pending.setLength(0)
                        pending.append(text.substring(end + 1))
                    } else if (text.length >= SENTENCE_FLUSH_CHARS) {
                        if (text.isNotBlank()) onSentence(text)
                        pending.setLength(0)
                    } else {
                        break
                    }
                }
            }
            // Whatever is left over (usually the final short sentence).
            val tail = pending.toString().trim()
            if (tail.isNotEmpty()) onSentence(tail)
        }

        return full.toString().trim().ifEmpty { null }
    }
}
