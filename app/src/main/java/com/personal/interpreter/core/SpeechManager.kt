package com.personal.interpreter.core

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.personal.interpreter.data.AudioInputMode
import java.util.Locale

class SpeechManager(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String) -> Unit,
    private val onStatusChange: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val sessionMutedStreams = mutableSetOf<Int>()
    private var musicTemporarilyMuted = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeReadPipe: ParcelFileDescriptor? = null

    private var isActive = false
    private var isPaused = false
    private var currentMode = AudioInputMode.MIC
    private var preferOnDevice = true
    private var onDeviceFailedFallbackToCloud = false

    private val restartRunnable = Runnable {
        if (isActive && !isPaused) {
            startRecognitionCycle()
        }
    }

    private val unmuteMusicRunnable = Runnable {
        restoreMusicStream()
    }

    fun start(mode: AudioInputMode, preferOnDeviceStt: Boolean) {
        mainHandler.post {
            currentMode = mode
            preferOnDevice = preferOnDeviceStt
            onDeviceFailedFallbackToCloud = false
            isActive = true
            isPaused = false
            muteSessionBeepStreams()
            startRecognitionCycle()
        }
    }

    fun pause() {
        mainHandler.post {
            isPaused = true
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizerInternal()
            restoreAllMutedStreams()
            onStatusChange("หยุดชั่วคราว")
        }
    }

    fun resume() {
        mainHandler.post {
            if (!isActive) return@post
            isPaused = false
            muteSessionBeepStreams()
            startRecognitionCycle()
        }
    }

    fun stop() {
        mainHandler.post {
            isActive = false
            isPaused = false
            mainHandler.removeCallbacks(restartRunnable)
            stopRecognizerInternal()
            restoreAllMutedStreams()
            onStatusChange("หยุดการฟังแล้ว")
        }
    }

    fun destroy() {
        stop()
    }

    private fun startRecognitionCycle() {
        if (!isActive || isPaused) return

        stopRecognizerInternal()

        if (currentMode == AudioInputMode.SYSTEM_AUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onStatusChange("โหมดเสียงระบบ (Pipe) ต้องใช้ Android 13 ขึ้นไป")
            return
        }

        val useOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            preferOnDevice &&
            !onDeviceFailedFallbackToCloud &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

        val recognizer = try {
            if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create SpeechRecognizer", e)
            onStatusChange("ไม่สามารถเริ่มระบบรับเสียงได้: ${e.message}")
            return
        }

        speechRecognizer = recognizer
        recognizer.setRecognitionListener(createListener(useOnDevice))

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Keep session open longer during pauses to minimize restart beeps;
            // SentenceBuffer handles fast incremental chunking & 2.2s idle flush.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)

            if (currentMode == AudioInputMode.SYSTEM_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val pipeReadEnd = AudioCaptureService.openAudioPipe()
                if (pipeReadEnd == null) {
                    onStatusChange("รอการเชื่อมต่อเสียงระบบ...")
                    scheduleRestart(600L)
                    return
                }
                activeReadPipe = pipeReadEnd
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipeReadEnd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, AudioCaptureService.SAMPLE_RATE)
            }
        }

        val modeLabel = if (currentMode == AudioInputMode.SYSTEM_AUDIO) {
            "กำลังฟังเสียงระบบ (YouTube/สื่อ)"
        } else if (useOnDevice) {
            "กำลังฟังไมค์ (On-Device)"
        } else {
            "กำลังฟังไมค์"
        }
        onStatusChange(modeLabel)

        try {
            if (currentMode == AudioInputMode.MIC) {
                muteMusicTemporarily(500L)
            }
            recognizer.startListening(intent)
        } catch (e: Exception) {
            restoreMusicStream()
            Log.e(TAG, "startListening error", e)
            scheduleRestart(700L)
        }
    }

    private fun createListener(isOnDevice: Boolean): RecognitionListener {
        return object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onPartialResults(partialResults: Bundle?) {
                if (!isActive || isPaused) return
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    onPartialResult(text)
                }
            }

            override fun onResults(results: Bundle?) {
                if (!isActive || isPaused) return
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    onFinalResult(text)
                }
                scheduleRestart(300L)
            }

            override fun onError(error: Int) {
                if (!isActive || isPaused) return

                // If On-Device STT fails because offline English pack is missing, fallback to Cloud STT
                if (isOnDevice && (
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                        )
                ) {
                    Log.w(TAG, "On-Device STT error $error, falling back to standard SpeechRecognizer")
                    onDeviceFailedFallbackToCloud = true
                    scheduleRestart(350L)
                    return
                }

                val delayMs = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 300L
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 800L
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                        onStatusChange("เครือข่ายขัดข้อง กำลังเชื่อมต่อใหม่...")
                        1200L
                    }
                    else -> {
                        onStatusChange("รีสตาร์ทระบบรับเสียง (code $error)...")
                        700L
                    }
                }
                scheduleRestart(delayMs)
            }
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if (isActive && !isPaused) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun stopRecognizerInternal() {
        if (currentMode == AudioInputMode.MIC && speechRecognizer != null) {
            muteMusicTemporarily(250L)
        }
        speechRecognizer?.let { recognizer ->
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
        speechRecognizer = null

        activeReadPipe?.let { pipe ->
            runCatching { pipe.close() }
        }
        activeReadPipe = null
        AudioCaptureService.closeActivePipe()
    }

    /**
     * Keeps notification & system beep streams muted for the whole active listening session
     * so neither start-beep nor end-beep can play.
     */
    private fun muteSessionBeepStreams() {
        val am = audioManager ?: return
        val targetStreams = intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)
        for (stream in targetStreams) {
            if (stream !in sessionMutedStreams) {
                runCatching {
                    if (!am.isStreamMute(stream)) {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                        sessionMutedStreams.add(stream)
                    }
                }
            }
        }
    }

    /**
     * Some Samsung/Google devices route the SpeechRecognizer beep through STREAM_MUSIC.
     * In MIC mode we briefly mute STREAM_MUSIC around start/stop transitions only.
     */
    private fun muteMusicTemporarily(durationMs: Long) {
        val am = audioManager ?: return
        mainHandler.removeCallbacks(unmuteMusicRunnable)
        if (!musicTemporarilyMuted) {
            runCatching {
                if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                    musicTemporarilyMuted = true
                }
            }
        }
        mainHandler.postDelayed(unmuteMusicRunnable, durationMs)
    }

    private fun restoreMusicStream() {
        mainHandler.removeCallbacks(unmuteMusicRunnable)
        val am = audioManager ?: return
        if (musicTemporarilyMuted) {
            runCatching {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }
            musicTemporarilyMuted = false
        }
    }

    private fun restoreAllMutedStreams() {
        restoreMusicStream()
        val am = audioManager ?: return
        if (sessionMutedStreams.isEmpty()) return
        for (stream in sessionMutedStreams.toList()) {
            runCatching {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            }
        }
        sessionMutedStreams.clear()
    }

    companion object {
        private const val TAG = "SpeechManager"
    }
}

