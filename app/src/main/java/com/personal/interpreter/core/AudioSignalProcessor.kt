package com.personal.interpreter.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Real-time 16kHz PCM signal conditioning for clear far-field / tablet microphone speech capture:
 * 1. DC-offset / sub-bass rumble high-pass filter
 * 2. Noise-gated Adaptive Gain Control (AGC) so distant meeting/speaker voices are boosted cleanly
 *    without amplifying silent room hiss
 * 3. Soft limiter to prevent clipping distortion
 */
class AudioSignalProcessor {

    private var prevInput = 0f
    private var prevHighPass = 0f
    private var smoothedSpeechRms = 0.05f
    private var currentGain = 1.8f

    data class ProcessedFrame(
        val samples: FloatArray,
        val visualLevel: Float
    )

    fun reset() {
        prevInput = 0f
        prevHighPass = 0f
        smoothedSpeechRms = 0.05f
        currentGain = 1.8f
    }

    fun processPcm16(
        pcmBuffer: ShortArray,
        count: Int,
        enableAgcBoost: Boolean
    ): ProcessedFrame {
        val out = FloatArray(count)
        if (count <= 0) return ProcessedFrame(out, 0f)

        // Step 1: Convert int16 -> float [-1, 1] & remove DC offset / low-frequency hum
        var sumSq = 0.0
        for (i in 0 until count) {
            val raw = pcmBuffer[i] / 32768.0f
            val hp = raw - prevInput + 0.995f * prevHighPass
            prevInput = raw
            prevHighPass = hp
            out[i] = hp
            sumSq += (hp * hp).toDouble()
        }

        val frameRms = sqrt(sumSq / count).toFloat()

        // Step 2: Adaptive Gain Control (only update gain on active speech above noise gate)
        if (enableAgcBoost) {
            if (frameRms > NOISE_GATE_RMS) {
                val alpha = if (frameRms > smoothedSpeechRms) 0.25f else 0.05f
                smoothedSpeechRms = alpha * frameRms + (1f - alpha) * smoothedSpeechRms

                val desiredGain = (TARGET_SPEECH_RMS / smoothedSpeechRms.coerceAtLeast(0.008f))
                    .coerceIn(1.0f, MAX_MIC_GAIN)
                currentGain = 0.20f * desiredGain + 0.80f * currentGain
            } else {
                // Gently relax gain toward neutral during silence so sudden speech doesn't pop
                currentGain = 0.05f * 1.6f + 0.95f * currentGain
            }

            val effectiveGain = if (frameRms < NOISE_GATE_RMS * 0.6f) {
                // Keep room noise floor natural without boosting hiss
                1.0f
            } else {
                currentGain
            }

            for (i in 0 until count) {
                val boosted = out[i] * effectiveGain
                // Smooth soft-knee limiter prevents harsh digital clipping
                val limited = boosted / (1f + 0.22f * abs(boosted))
                out[i] = limited.coerceIn(-0.98f, 0.98f)
            }
        }

        val postRms = if (enableAgcBoost) frameRms * currentGain else frameRms
        val visualLevel = (postRms / 0.16f).coerceIn(0f, 1f)
        return ProcessedFrame(out, visualLevel)
    }

    companion object {
        private const val NOISE_GATE_RMS = 0.0045f
        private const val TARGET_SPEECH_RMS = 0.11f
        private const val MAX_MIC_GAIN = 5.5f
    }
}

