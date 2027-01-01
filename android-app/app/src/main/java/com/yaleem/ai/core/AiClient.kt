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
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The only outbound HTTP in the app that talks to a model. Gemini first (with a lighter
 * model as a 503 fallback), Groq as the second line.
 *
 * Empty answers: a candidate with no text is not an answer. [attempt] retries the same
 * provider once, and only then does the other provider get a turn — "Yaleem returned an
 * empty answer." is the last resort, never the first thing the user sees.
 *
 * Length: replies are short by default (320 tokens). A prompt that asks for a letter, an
 * essay or a long note gets 1600 tokens and a line in the system instruction telling the
 * model it may use them.
 *
 * Cancellation: the in-flight [Call] is kept in [activeCall], so both the coroutine's
 * cancellation (invokeOnCancellation) and an explicit [cancelActive] from the Stop button
 * abort the socket immediately instead of waiting out the 35s read timeout. A cancelled
 * request is surfaced as a plain CancellationException, never as an error string.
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

    /** Short on purpose — replies land fast and Stop waits for nothing. */
    private const val MAX_OUTPUT_TOKENS = 320

    /** Room for a real letter / essay when the user asks for one. */
    private const val MAX_OUTPUT_TOKENS_LONG = 1600

    /** Two retries after the first attempt, waiting 1.5s then 3s. */
    private const val MAX_RETRIES = 2
    private val BACKOFF_MS = longArrayOf(1_500L, 3_000L)

    const val EMPTY_ANSWER = "Yaleem returned an empty answer."
    const val NO_KEY = "No API key yet. Open the Keys tab and paste a Gemini or Groq key — " +
        "it is stored encrypted on this phone."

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

    /** Appended only for long-form asks, so the model knows the extra room is intentional. */
    private const val LONG_FORM_RULE =
        " The user asked for a long-form piece (a letter, essay, article, story or long note): " +
            "write it in full from beginning to end, in the final wording they could send as-is, " +
            "and do not summarize, shorten or truncate it."

    /** Words that mean "this is not a one-liner". */
    private val LONG_FORM_CUES = listOf(
        "letter", "essay", "article", "blog post", "story", "poem", "speech", "monologue",
        "cover letter", "proposal", "long note", "in detail", "detailed", "explain fully",
        "step by step", "step-by-step", "write me a", "write a long", "write a full", "draft a",
        "compose", "paragraphs", "several paragraphs", "chapter", "report on", "notes on",
        "summary of", "outline for", "email to", "message to"
    )

    private val WORD_COUNT = Regex("\\b\\d{3,}\\s*(?:words?|characters?)\\b", setOf(RegexOption.IGNORE_CASE))

    private val FAILURE_PREFIXES = listOf(
        "Gemini failed:", "Groq failed:", "No API key yet",
        "Gemini returned an empty answer", "Groq returned an empty answer",
        "Gemini refused", "$GEMINI_MODEL", "$GEMINI_FALLBACK_MODEL"
    )

    /** A completed answer, or the honest reason there isn't one. */
    data class AiReply(val text: String, val isError: Boolean = false)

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

    /** True when [text] is one of our own failure notices rather than an answer. */
    fun isFailure(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t == EMPTY_ANSWER) return true
        return FAILURE_PREFIXES.any { prefix -> t.startsWith(prefix) || t.contains("\n$prefix") }
    }

    /** Used by the chat router, which only wants the string. */
    suspend fun ask(settings: SettingsStore, prompt: String): String = askReply(settings, prompt).text

    /**
     * Gemini → (retry once on empty) → Groq → (retry once on empty) → the real failure text.
     * Nothing in here swallows a message: whatever the provider said is what comes back.
     */
    suspend fun askReply(settings: SettingsStore, prompt: String): AiReply =
        withContext(Dispatchers.IO) {
            val clean = prompt.trim()
            if (clean.isEmpty()) return@withContext AiReply("Ask me something first.")

            val geminiKey = settings.geminiApiKey
            val groqKey = settings.groqApiKey
            if (geminiKey.isBlank() && groqKey.isBlank()) {
                return@withContext AiReply(NO_KEY, isError = true)
            }

            // Long-form is judged from what the user actually typed, not from the history
            // block the router prepends (a past mention of "letter" must not inflate replies).
            val question = lastUserTurn(clean)
            val tokens = maxTokensFor(question)
            val system = systemInstructionFor(question)

            val failures = mutableListOf<String>()

            if (geminiKey.isNotBlank()) {
                val text = attempt(failures, "Gemini") { askGemini(geminiKey, clean, tokens, system) }
                if (text != null) return@withContext AiReply(text)
            }

            if (groqKey.isNotBlank()) {
                val text = attempt(failures, "Groq") { askGroq(groqKey, clean, tokens, system) }
                if (text != null) return@withContext AiReply(text)
            }

            // Both providers came back empty (no errors): that is the only time we say so.
            val onlyEmpty = failures.isNotEmpty() && failures.all { it.endsWith("returned an empty answer") }
            val detail = failures.joinToString("\n")
            AiReply(
                text = if (onlyEmpty || detail.isBlank()) EMPTY_ANSWER else detail,
                isError = true
            )
        }

    /**
     * Calls [call]; a blank answer is retried once before giving up on this provider.
     * Errors are recorded verbatim so the next provider — or the user — sees the real cause.
     */
    private suspend fun attempt(
        failures: MutableList<String>,
        label: String,
        call: suspend () -> String
    ): String? {
        try {
            val first = call()
            if (first.isNotBlank()) return first
            val second = call()
            if (second.isNotBlank()) return second
            failures += "$label returned an empty answer"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (isCancellationLike(e)) throw CancellationException("Stopped")
            failures += "$label failed: ${e.message ?: e::class.java.simpleName}"
        }
        return null
    }

    // ------------------------------------------------------------------- Gemini

    /**
     * gemini-3.8-flash with retries; if it answers 503 (overloaded) we fall back to the
     * lighter flash-lite model rather than giving up on the request.
     */
    private suspend fun askGemini(
        key: String,
        prompt: String,
        tokens: Int,
        system: String
    ): String {
        return try {
            generateWithRetry(key, GEMINI_MODEL, prompt, tokens, system)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (isCancellationLike(e)) throw CancellationException("Stopped")
            if (e is HttpFailure && e.status == 503) {
                try {
                    generateWithRetry(key, GEMINI_FALLBACK_MODEL, prompt, tokens, system)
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

    private suspend fun generateWithRetry(
        key: String,
        model: String,
        prompt: String,
        tokens: Int,
        system: String
    ): String {
        var lastError: Exception? = null
        for (attempt in 0..MAX_RETRIES) {
            try {
                return generateOnce(key, model, prompt, tokens, system)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (isCancellationLike(e)) throw CancellationException("Stopped")
                lastError = e
                if (attempt >= MAX_RETRIES || !isTransient(e)) throw e
                delay(BACKOFF_MS[attempt])
            }
        }
        throw lastError ?: IllegalStateException("Gemini failed for an unknown reason")
    }

    /** Returns the model's text, which may be empty — the caller decides what an empty one means. */
    private suspend fun generateOnce(
        key: String,
        model: String,
        prompt: String,
        tokens: Int,
        system: String
    ): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", system))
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
                    .put("maxOutputTokens", tokens)
            )

        val raw = postJson(url, body.toString(), mapOf("x-goog-api-key" to key))
        val root = JSONObject(raw)
        val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")

        val text = buildString {
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    append(parts.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
        }.trim()

        if (text.isEmpty()) {
            // An empty candidate with a block reason is a refusal, not a silent failure.
            val block = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            val finish = candidate?.optString("finishReason").orEmpty()
            val reason = when {
                block.isNotBlank() -> block
                finish.isNotBlank() && finish != "STOP" -> finish
                else -> ""
            }
            if (reason.isNotBlank()) throw IllegalStateException("refused by Gemini ($reason)")
        }
        return text
    }

    // --------------------------------------------------------------------- Groq

    private suspend fun askGroq(key: String, prompt: String, tokens: Int, system: String): String {
        val url = "https://api.groq.com/openai/v1/chat/completions"
        val body = JSONObject()
            .put("model", GROQ_MODEL)
            .put("temperature", 0.7)
            .put("max_tokens", tokens)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", prompt))
            )

        val raw = postJson(url, body.toString(), mapOf("Authorization" to "Bearer $key"))
        return JSONObject(raw)
            .optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
            .trim()
    }

    // --------------------------------------------------------- length + identity

    /** The bare question, stripped of the "Recent conversation" block the router prepends. */
    private fun lastUserTurn(prompt: String): String {
        val marker = "\nUser: "
        val at = prompt.lastIndexOf(marker)
        return if (at >= 0) prompt.substring(at + marker.length).trim() else prompt
    }

    /** 1600 tokens for a letter/essay/long note, 320 for everything else. */
    internal fun maxTokensFor(prompt: String): Int {
        val p = prompt.lowercase(Locale.US)
        if (WORD_COUNT.containsMatchIn(p)) return MAX_OUTPUT_TOKENS_LONG
        return if (LONG_FORM_CUES.any { p.contains(it) }) MAX_OUTPUT_TOKENS_LONG else MAX_OUTPUT_TOKENS
    }

    internal fun isLongForm(prompt: String): Boolean = maxTokensFor(prompt) == MAX_OUTPUT_TOKENS_LONG

    internal fun systemInstructionFor(prompt: String): String =
        if (isLongForm(prompt)) SYSTEM_INSTRUCTION + LONG_FORM_RULE else SYSTEM_INSTRUCTION

    // -------------------------------------------------------------------- plumbing

    /** A non-2xx response. Carries the status so retry/fallback can tell 503 from 400. */
    private class HttpFailure(val status: Int, val body: String) :
        IllegalStateException("HTTP $status: ${body.take(300)}")

    /** OkHttp says "Canceled" when the Stop button (or the job) aborted the socket. */
    private fun isCancellationLike(e: Exception): Boolean {
        val message = e.message?.lowercase(Locale.US).orEmpty()
        if (e is CancellationException) return true
        return message.contains("canceled") || message.contains("cancelled") ||
            message.contains("socket closed")
    }

    private fun isTransient(e: Exception): Boolean {
        if (e is HttpFailure) {
            return e.status == 503 || e.status == 502 || e.status == 504 ||
                e.status == 500 || e.status == 429
        }
        if (e is java.net.SocketTimeoutException) return true
        val message = e.message?.lowercase(Locale.US).orEmpty()
        return message.contains("timed out") || message.contains("timeout")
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
