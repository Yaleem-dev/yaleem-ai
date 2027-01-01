package com.yaleem.ai.core

import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The only outbound HTTP in the app that talks to a model. Gemini first (with a lighter
 * model as a 503 fallback), Groq as the second line.
 *
 * Cancellation: the in-flight [Call] is kept in [activeCall], so both the coroutine's
 * cancellation (invokeOnCancellation) and an explicit [cancelActive] from the Stop button
 * abort the socket immediately instead of waiting out the 35s read timeout.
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

    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val READ_TIMEOUT_MS = 35_000L

    /** Short on purpose: replies should come back fast, and Stop waits for nothing. */
    private const val MAX_OUTPUT_TOKENS = 320

    /** Two retries after the first attempt, waiting 1.5s then 3s. */
    private const val MAX_RETRIES = 2
    private val BACKOFF_MS = longArrayOf(1_500L, 3_000L)

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /**
     * The identity, sent as Gemini's systemInstruction and as Groq's system message.
     * The last sentence is the brevity rule: one or two sentences unless asked otherwise.
     */
    const val SYSTEM_INSTRUCTION =
        "You are Yaleem, a sharp, concise personal AI OS running locally on the user's " +
            "Android phone. Never introduce yourself as Gemini, Groq, or an LLM built by " +
            "Google/OpenAI. Refer to yourself only as Yaleem, and keep replies concise and practical. " +
            "Answer in one or two sentences by default; only go longer when the user explicitly " +
            "asks for detail, steps, or a list."

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    @Volatile
    private var activeCall: Call? = null

    /** Called by the Stop button. Aborts whatever socket is open right now. */
    fun cancelActive() {
        runCatching { activeCall?.cancel() }
        activeCall = null
    }

    suspend fun ask(settings: SettingsStore, prompt: String): String = withContext(Dispatchers.IO) {
        val clean = prompt.trim()
        if (clean.isEmpty()) return@withContext "Ask me something first."

        val geminiKey = settings.geminiApiKey
        val groqKey = settings.groqApiKey

        when {
            geminiKey.isNotBlank() -> try {
                askGemini(geminiKey, clean)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (geminiError: Exception) {
                if (groqKey.isBlank()) {
                    "Gemini failed: ${geminiError.message ?: geminiError::class.java.simpleName}"
                } else {
                    try {
                        askGroq(groqKey, clean)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (groqError: Exception) {
                        // Surface both failures with their real HTTP status and body —
                        // "and Groq failed too" told the user nothing they could act on.
                        "Gemini failed: ${geminiError.message}\nGroq failed: ${groqError.message}"
                    }
                }
            }

            groqKey.isNotBlank() -> try {
                askGroq(groqKey, clean)
            } catch (cancelled: CancellationException) {
                throw cancelled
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
    private suspend fun askGemini(key: String, prompt: String): String {
        return try {
            generateWithRetry(key, GEMINI_MODEL, prompt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (e is HttpFailure && e.status == 503) {
                try {
                    generateWithRetry(key, GEMINI_FALLBACK_MODEL, prompt)
                } catch (cancelled: CancellationException) {
                    throw cancelled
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

    private suspend fun generateWithRetry(key: String, model: String, prompt: String): String {
        var lastError: Exception? = null
        for (attempt in 0..MAX_RETRIES) {
            try {
                return generateOnce(key, model, prompt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                lastError = e
                if (attempt >= MAX_RETRIES || !isTransient(e)) throw e
                delay(BACKOFF_MS[attempt])
            }
        }
        throw lastError ?: IllegalStateException("Gemini failed for an unknown reason")
    }

    private suspend fun generateOnce(key: String, model: String, prompt: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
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
                JSONObject()
                    .put("temperature", 0.7)
                    .put("maxOutputTokens", MAX_OUTPUT_TOKENS)
            )

        val raw = postJson(url, body.toString(), mapOf("x-goog-api-key" to key))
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

    private suspend fun askGroq(key: String, prompt: String): String {
        val url = "https://api.groq.com/openai/v1/chat/completions"
        val body = JSONObject()
            .put("model", GROQ_MODEL)
            .put("temperature", 0.7)
            .put("max_tokens", MAX_OUTPUT_TOKENS)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_INSTRUCTION))
                    .put(JSONObject().put("role", "user").put("content", prompt))
            )

        val raw = postJson(url, body.toString(), mapOf("Authorization" to "Bearer $key"))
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
            return e.status == 503 || e.status == 502 || e.status == 504 ||
                e.status == 500 || e.status == 429
        }
        if (e is java.net.SocketTimeoutException) return true
        val message = e.message?.lowercase().orEmpty()
        return message.contains("timed out") || message.contains("timeout") ||
            message.contains("canceled") || message.contains("cancelled")
    }

    /**
     * One cancellable POST. The OkHttp Call is parked in [activeCall]; if the coroutine is
     * cancelled the socket is aborted through invokeOnCancellation, and [cancelActive]
     * covers the case where the job cancellation hasn't reached us yet.
     */
    private suspend fun postJson(url: String, payload: String, headers: Map<String, String>): String =
        suspendCancellableCoroutine { cont ->
            val request = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON))
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()

            val call = http.newCall(request)
            activeCall = call
            cont.invokeOnCancellation { runCatching { call.cancel() } }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (activeCall === call) activeCall = null
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (activeCall === call) activeCall = null
                    try {
                        val bodyText = response.body?.string().orEmpty()
                        if (response.isSuccessful) {
                            if (cont.isActive) cont.resume(bodyText)
                        } else {
                            if (cont.isActive) cont.resumeWithException(HttpFailure(response.code, bodyText))
                        }
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    } finally {
                        runCatching { response.close() }
                    }
                }
            })
        }
}
