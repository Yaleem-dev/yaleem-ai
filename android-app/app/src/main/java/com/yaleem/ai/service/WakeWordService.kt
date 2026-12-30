package com.yaleem.ai.service

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yaleem.ai.core.WakeWordDetector
import com.yaleem.ai.core.YaleemNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The ears. A typed foreground service that holds AudioRecord open and feeds 16kHz mono
 * buffers to [WakeWordDetector]. The stock detector ships without an acoustic model, so
 * this build proves the pipeline (permission → mic → buffers → energy gate) and leaves
 * the model swap to one function.
 *
 * It is never started automatically: the BOOT_COMPLETED receiver posts a notification
 * ("Tap to wake Yaleem's ears") and the user decides.
 */
class WakeWordService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var listeningJob: Job? = null

    @Volatile
    private var speechSeen: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        YaleemNotifier.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(
            YaleemNotifier.ID_LISTENING,
            YaleemNotifier.listeningNotification(this, "Opening the microphone…")
        )

        if (listeningJob?.isActive != true) {
            listeningJob = scope.launch { listen() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        listeningJob = null
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ the loop

    private suspend fun listen() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            YaleemNotifier.postResult(
                this,
                "Microphone permission is off — grant it in Yaleem to wake me by voice."
            )
            stopSelf()
            return
        }

        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) {
            YaleemNotifier.postResult(this, "This device refused a recording buffer.")
            stopSelf()
            return
        }

        val audioRecord = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                minBuffer * 2
            )
        }.getOrNull()

        if (audioRecord == null || audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord?.release()
            YaleemNotifier.postResult(this, "Could not open the microphone — another app may be using it.")
            stopSelf()
            return
        }

        try {
            audioRecord.startRecording()
            updateNotification("Listening for your wake word…")

            val buffer = ShortArray(BUFFER_SAMPLES)
            while (scope.isActive && audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read > 0) {
                    if (WakeWordDetector.isSpeech(buffer.copyOf(read)) && !speechSeen) {
                        speechSeen = true
                        updateNotification("Someone is talking — wake word model is not bundled yet.")
                    }
                    if (WakeWordDetector.detect(buffer.copyOf(read))) {
                        updateNotification("Heard you.")
                        speechSeen = false
                    }
                }
                // 20ms of audio per pass — yield so the coroutine scheduler can cancel us.
                delay(LOOP_DELAY_MS)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "mic permission revoked mid-stream", e)
            YaleemNotifier.postResult(this, "Microphone access was revoked — listening stopped.")
        } finally {
            runCatching { audioRecord.stop() }
            audioRecord.release()
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(YaleemNotifier.ID_LISTENING, YaleemNotifier.listeningNotification(this, text))
        }
    }

    companion object {
        private const val TAG = "YaleemWake"
        private const val SAMPLE_RATE = 16_000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BUFFER_SAMPLES = 1_600 // 100ms at 16kHz
        private const val LOOP_DELAY_MS = 20L

        const val ACTION_STOP = "com.yaleem.ai.action.STOP_WAKE"

        fun start(context: Context) {
            val intent = Intent(context, WakeWordService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }
}
