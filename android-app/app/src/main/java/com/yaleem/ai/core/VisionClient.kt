package com.yaleem.ai.core

import android.util.Base64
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
 * Screen understanding: one PNG plus a question, answered by Gemini's free multimodal tier.
 *
 * The image never leaves the phone unless the screen passed the blocklist check — that check
 * lives in [com.yaleem.ai.service.YaleemAccessibilityService.captureScreenshot] and runs
 * before a single pixel is captured, so a banking or wallet app is refused at the source.
 *
 * Uses the same key the chat uses ([SettingsStore.geminiApiKey]); Groq has no vision tier on
 * the free plan, so there is no silent fallback to text-only — the failure is reported.
 */
object VisionClient {

    private const val GEMINI_VISION_MODEL = "gemini-3.8-flash"
    private const val GEMINI_VISION_FALLBACK = "gemini-3.5-flash-lite"
    private const val READ_TIMEOUT_SEC = 40L

    private const val VISION_RULE =
        "You are looking at a screenshot from the user's Android phone. Answer the question " +
            "about what is on screen in one or two sentences. If the question is a quiz or " +
            "exam question, give the answer and one line of reasoning."

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    suspend fun describe(settings: SettingsStore, question: String, png: ByteArray): String =
        withContext(Dispatchers.IO) {
            val key = settings.geminiApiKey
            if (key.isBlank()) {
                return@withContext "Screen vision needs a Gemini key — add GEMINI_API_KEY in the Keys tab."
            }
            val prompt = question.ifBlank { "What is on my screen? Summarise it." }

            try {
                call(key, GEMINI_VISION_MODEL, prompt, png)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // 503 on the big model: the lite one still has vision.
                if (e.message?.contains("503") == true || e.message?.contains("HTTP 503") == true) {
                    try {
                        call(key, GEMINI_VISION_FALLBACK, prompt, png)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (fallback: Exception) {
                        "Screen vision failed: ${fallback.message ?: fallback::class.java.simpleName}"
                    }
                } else {
                    "Screen vision failed: ${e.message ?: e::class.java.simpleName}"
                }
            }
        }

    private fun call(key: String, model: String, prompt: String, png: ByteArray): String {
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", VISION_RULE)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "image/png")
                                        .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                                )
                            )
                            .put(JSONObject().put("text", prompt))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.4).put("maxOutputTokens", 400)
            )

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody(JSON))
            .build()

        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: ${text.take(200)}")
            val answer = JSONObject(text)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                .orEmpty()
                .trim()
            return answer.ifEmpty { "Gemini returned no description of the screen." }
        }
    }
}
