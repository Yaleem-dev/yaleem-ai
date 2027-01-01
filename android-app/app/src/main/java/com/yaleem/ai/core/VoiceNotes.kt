package com.yaleem.ai.core

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.yaleem.ai.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Voice-note capture (B4): record to a local m4a, then transcribe it.
 *
 * Recording is only ever started from the visible app while it is in the foreground — the
 * same rule the wake service follows — and the microphone is released the moment [stop] is
 * called. The audio file stays on this phone under files/voice_notes/; only the file bytes
 * are sent for transcription, and only to Groq's free Whisper endpoint when the user has
 * pasted a GROQ_API_KEY.
 *
 * The banking/wallet rule is kept: recording is refused while a blocked package is the
 * active window, so a voice note cannot be taken of a bank app's screen narration.
 */
class VoiceNotes(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var startedAt: Long = 0L

    var currentFile: File? = null
        private set

    val isRecording: Boolean get() = recorder != null

    /** Null on success, or the exact reason it refused. */
    fun start(): String? {
        if (recorder != null) return "Already recording."

        // The banking/wallet rule holds here too: no voice note while a blocked app is up.
        val activePackage = runCatching {
            com.yaleem.ai.service.YaleemAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString().orEmpty()
        }.getOrDefault("")
        if (PrivacyBlocklist.isBlockedPackage(activePackage)) {
            return "Voice notes are blocked while $activePackage is open — that's on Yaleem's " +
                "banking/wallet blocklist."
        }

        return try {
            val dir = File(context.filesDir, "voice_notes").also { it.mkdirs() }
            val file = File(dir, "note_${System.currentTimeMillis()}.m4a")

            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(64_000)
            r.setAudioSamplingRate(16_000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()

            recorder = r
            currentFile = file
            startedAt = System.currentTimeMillis()
            null
        } catch (e: Exception) {
            runCatching { recorder?.release() }
            recorder = null
            "Could not start recording: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /** Peak level 0..1 while recording — drives the level meter in the Compose UI. */
    fun amplitude(): Float {
        val peak = runCatching { recorder?.maxAmplitude }.getOrNull() ?: 0
        return (peak / 32_767f).coerceIn(0f, 1f)
    }

    /** Stops and releases the microphone. Returns the file and how long it ran. */
    fun stop(): Pair<File?, Long> {
        val r = recorder ?: return null to 0L
        val file = currentFile
        val durationMs = System.currentTimeMillis() - startedAt
        recorder = null
        try {
            r.stop()
        } catch (e: Exception) {
            // A stop() inside the first fraction of a second has no frame to write.
            Log.w(TAG, "MediaRecorder.stop failed", e)
            runCatching { file?.delete() }
            runCatching { r.release() }
            return null to durationMs
        }
        runCatching { r.release() }
        return (file?.takeIf { it.exists() && it.length() > 0L }) to durationMs
    }

    /** Aborts without keeping anything. */
    fun discard() {
        val r = recorder ?: return
        recorder = null
        runCatching { r.stop() }
        runCatching { r.release() }
        runCatching { currentFile?.delete() }
        currentFile = null
    }

    /**
     * Transcribes with Groq's free Whisper endpoint. Every failure is returned as the exact
     * sentence shown in the chat — there is no silent fallback to a fake transcript.
     */
    suspend fun transcribe(file: File, settings: SettingsStore): String = withContext(Dispatchers.IO) {
        val key = settings.groqApiKey
        if (key.isBlank()) {
            return@withContext "Transcription needs a Groq key (free Whisper tier) — " +
                "paste GROQ_API_KEY in the Keys tab. The audio is saved: ${file.name}"
        }

        try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", WHISPER_MODEL)
                .addFormDataPart("response_format", "json")
                .addFormDataPart(
                    "file",
                    file.name,
                    file.asRequestBody("audio/mp4".toMediaType())
                )
                .build()

            val request = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .header("Authorization", "Bearer $key")
                .post(body)
                .build()

            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    "Transcription failed: HTTP ${response.code}: ${text.take(200)}"
                } else {
                    val transcript = JSONObject(text).optString("text").trim()
                    transcript.ifEmpty { "Transcription failed: Groq sent an empty transcript." }
                }
            }
        } catch (e: Exception) {
            "Transcription failed: ${e.message ?: e::class.java.simpleName}"
        }
    }

    private companion object {
        const val TAG = "YaleemVoiceNotes"
        const val WHISPER_MODEL = "whisper-large-v3-turbo"

        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
