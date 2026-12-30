package com.yaleem.ai.core

import kotlin.math.sqrt

/**
 * The seam where a real wake-word engine plugs in.
 *
 * This build ships no acoustic model — it only measures speech energy so the
 * foreground service can tell "microphone is live and hearing speech" from "dead air".
 * Swapping in Porcupine / Vosk / an ONNX model means replacing [detect] and nothing else.
 */
object WakeWordDetector {

    /** 16-bit mono 16kHz: roughly the energy of quiet speech. */
    private const val SPEECH_RMS = 900.0

    fun detect(samples: ShortArray): Boolean {
        // No model is bundled, so the stock engine never reports a hit. Drop a real
        // detector (Porcupine / Vosk / ONNX) in here and the service picks it up as-is.
        return false
    }

    fun rms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (sample in samples) {
            val v = sample.toDouble()
            sum += v * v
        }
        return sqrt(sum / samples.size)
    }

    fun isSpeech(samples: ShortArray): Boolean = rms(samples) > SPEECH_RMS
}
