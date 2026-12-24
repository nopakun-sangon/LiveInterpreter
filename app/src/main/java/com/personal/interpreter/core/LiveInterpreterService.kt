package com.personal.interpreter.core

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.SettingsStore
import com.personal.interpreter.data.TranscriptStorage
import com.personal.interpreter.data.TranslationItem
import com.personal.interpreter.data.TranslationRepository
import com.personal.interpreter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Unified Foreground Service running:
 * 1. Continuous zero-beep 16kHz audio capture (Mic with DSP/AGC OR System Audio MediaProjection)
 * 2. On-device Sherpa-ONNX Kroko 2025 Neural Streaming ASR (real-time word-by-word)
 * 3. Multi-tier cached translation (Google Translate / Gemini 2.5 Flash)
 *
 * Because everything runs inside a microphone/mediaProjection Foreground Service,
 * capturing & translating continues seamlessly for 60+ minutes even while watching YouTube fullscreen.
 */
class LiveInterpreterService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var settingsStore: SettingsStore
    private lateinit var transcriptStorage: TranscriptStorage
    private lateinit var translationRepository: TranslationRepository
    private lateinit var sherpaEngine: SherpaStreamingEngine
    private val signalProcessor = AudioSignalProcessor()

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var captureJob: Job? = null
    private var livePartialTranslateJob: Job? = null

    private val isPausedFlag = AtomicBoolean(false)
    private val itemIdCounter = AtomicLong(1L)

    @Volatile
    private var lastEnglishContext: String? = null

    @Volatile
    private var lastLiveTranslatedPartial: String = ""

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopAudioCaptureOnly()
            SessionBridge.updateState {
                it.copy(
                    isListening = false,
                    isPaused = false,
                    audioLevel = 0f,
                    statusMessage = "การแชร์เสียงระบบสิ้นสุดแล้ว"
                )
            }
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(applicationContext)
        transcriptStorage = TranscriptStorage(applicationContext)
        translationRepository = TranslationRepository(settingsStore)
        // Ensure new item IDs continue above any restored backup items
        val maxExistingId = SessionBridge.items.value.maxOfOrNull { it.id } ?: 0L
        itemIdCounter.set(maxExistingId + 1L)
        sherpaEngine = SherpaStreamingEngine(
            context = applicationContext,
            scope = serviceScope,
            onPartialText = { partial -> handlePartialUpdate(partial) },
            onFinalSentence = { sentence -> enqueueFinalTranslation(sentence) }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MIC -> {
                startForegroundForMode(AudioInputMode.MIC)
                launchCaptureSession(AudioInputMode.MIC, Activity.RESULT_CANCELED, null)
            }

            ACTION_START_SYSTEM_AUDIO -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    SessionBridge.updateState {
                        it.copy(isListening = false, statusMessage = "ไม่ได้รับสิทธิ์ดักจับเสียงระบบ")
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundForMode(AudioInputMode.SYSTEM_AUDIO)
                launchCaptureSession(AudioInputMode.SYSTEM_AUDIO, resultCode, resultData)
            }

            ACTION_PAUSE -> {
                isPausedFlag.set(true)
                sherpaEngine.flushPendingNow()
                SessionBridge.updateState {
                    it.copy(
                        isPaused = true,
                        audioLevel = 0f,
                        statusMessage = "หยุดชั่วคราว (ไม่มีเสียงบี๊บ)"
                    )
                }
            }

            ACTION_RESUME -> {
                signalProcessor.reset()
                isPausedFlag.set(false)
                val mode = SessionBridge.captionState.value.mode
                SessionBridge.updateState {
                    it.copy(
                        isPaused = false,
                        statusMessage = activeModeStatusText(mode)
                    )
                }
            }

            ACTION_CLEAR_HISTORY -> {
                lastEnglishContext = null
                lastLiveTranslatedPartial = ""
                SessionBridge.clearItems()
                serviceScope.launch { transcriptStorage.clearBackup() }
                sherpaEngine.resetSession()
                SessionBridge.updateState {
                    it.copy(
                        partialEnglish = "",
                        partialThai = "",
                        latestEnglish = "",
                        latestThai = ""
                    )
                }
            }

            ACTION_STOP -> {
                val clearHistory = intent.getBooleanExtra(EXTRA_CLEAR_HISTORY, false)
                livePartialTranslateJob?.cancel()
                stopAudioCaptureOnly()
                if (clearHistory) {
                    lastEnglishContext = null
                    SessionBridge.clearItems()
                    serviceScope.launch { transcriptStorage.clearBackup() }
                } else {
                    sherpaEngine.flushPendingNow()
                }
                sherpaEngine.resetSession()
                SessionBridge.updateState {
                    it.copy(
                        isListening = false,
                        isPaused = false,
                        isModelLoading = false,
                        audioLevel = 0f,
                        partialEnglish = "",
                        partialThai = "",
                        latestEnglish = if (clearHistory) "" else it.latestEnglish,
                        latestThai = if (clearHistory) "" else it.latestThai,
                        statusMessage = if (clearHistory) "ล้างข้อความและหยุดแล้ว" else "หยุดการฟังแล้ว"
                    )
                }
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundForMode(mode: AudioInputMode) {
        createNotificationChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (mode == AudioInputMode.SYSTEM_AUDIO) {
            "Live Interpreter: กำลังแปลเสียงระบบ (YouTube)"
        } else {
            "Live Interpreter: กำลังฟังผ่านไมค์ (Neural ASR)"
        }

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("ทำงานต่อเนื่องไร้เสียงบี๊บ — แตะเพื่อเปิดแอป")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        if (mode == AudioInputMode.SYSTEM_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else if (mode == AudioInputMode.MIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun launchCaptureSession(
        mode: AudioInputMode,
        projectionResultCode: Int,
        projectionData: Intent?
    ) {
        stopAudioCaptureOnly()
        isPausedFlag.set(false)
        signalProcessor.reset()

        // IMPORTANT on Android 14+: obtain MediaProjection promptly on Main thread after startForeground
        val projection: MediaProjection? = if (mode == AudioInputMode.SYSTEM_AUDIO && projectionData != null) {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mgr.getMediaProjection(projectionResultCode, projectionData)?.also {
                it.registerCallback(projectionCallback, null)
            }
        } else {
            null
        }
        mediaProjection = projection

        if (mode == AudioInputMode.SYSTEM_AUDIO && projection == null) {
            SessionBridge.updateState {
                it.copy(isListening = false, statusMessage = "ไม่สามารถเริ่มโหมดเสียงระบบได้")
            }
            stopSelf()
            return
        }

        captureJob = serviceScope.launch {
            if (!sherpaEngine.isInitialized) {
                SessionBridge.updateState {
                    it.copy(
                        mode = mode,
                        isModelLoading = true,
                        isListening = true,
                        isPaused = false,
                        statusMessage = "กำลังเตรียมโมเดล Neural ASR (ครั้งแรก ~1 วินาที)..."
                    )
                }
                val ok = withContext(Dispatchers.IO) { sherpaEngine.initialize() }
                if (!ok) {
                    SessionBridge.updateState {
                        it.copy(
                            isModelLoading = false,
                            isListening = false,
                            statusMessage = "โหลดโมเดลเสียงไม่สำเร็จ กรุณาตรวจสอบไฟล์ APK"
                        )
                    }
                    stopSelf()
                    return@launch
                }
            }

            sherpaEngine.resetSession()

            val record = createAudioRecord(mode, projection)
            if (record == null) {
                SessionBridge.updateState {
                    it.copy(
                        isModelLoading = false,
                        isListening = false,
                        statusMessage = "ไม่สามารถเปิดอุปกรณ์รับเสียงได้"
                    )
                }
                stopSelf()
                return@launch
            }

            audioRecord = record
            if (mode == AudioInputMode.MIC) {
                attachHardwareAudioEffects(record.audioSessionId)
            }

            try {
                record.startRecording()
            } catch (e: Exception) {
                Log.e(TAG, "startRecording failed", e)
                stopAudioCaptureOnly()
                SessionBridge.updateState {
                    it.copy(
                        isModelLoading = false,
                        isListening = false,
                        statusMessage = "เริ่มอัดเสียงไม่สำเร็จ: ${e.message}"
                    )
                }
                stopSelf()
                return@launch
            }

            SessionBridge.updateState {
                it.copy(
                    mode = mode,
                    isModelLoading = false,
                    isListening = true,
                    isPaused = false,
                    statusMessage = activeModeStatusText(mode)
                )
            }

            // 100ms chunks (1,600 samples at 16 kHz) for smooth ~10 FPS word-by-word updates
            val pcmBuffer = ShortArray(1600)
            var uiLevelTick = 0

            while (isActive) {
                val readCount = record.read(pcmBuffer, 0, pcmBuffer.size)
                if (readCount <= 0) {
                    delay(15)
                    continue
                }

                if (isPausedFlag.get()) {
                    continue
                }

                val useAgc = (mode == AudioInputMode.MIC) && settingsStore.isMicBoostEnabled()
                val processed = signalProcessor.processPcm16(pcmBuffer, readCount, enableAgcBoost = useAgc)

                // Update audio level bar at ~5 Hz to keep Compose UI effortless
                uiLevelTick++
                if (uiLevelTick >= 2) {
                    uiLevelTick = 0
                    SessionBridge.updateState { state ->
                        val smoothed = 0.45f * processed.visualLevel + 0.55f * state.audioLevel
                        state.copy(audioLevel = smoothed)
                    }
                }

                sherpaEngine.acceptAudioSamples(processed.samples)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        mode: AudioInputMode,
        projection: MediaProjection?
    ): AudioRecord? {
        val minBytes = AudioRecord.getMinBufferSize(
            SherpaStreamingEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(6400)

        val bufferBytes = minBytes * 3

        if (mode == AudioInputMode.SYSTEM_AUDIO && projection != null) {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SherpaStreamingEngine.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()

            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            rec.release()
            return null
        }

        // MIC mode: prefer VOICE_RECOGNITION (clean unclipped speech DSP on Samsung tablets), fallback to MIC
        val sourcesToTry = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )

        for (src in sourcesToTry) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SherpaStreamingEngine.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
            }.getOrNull()

            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Initialized AudioRecord with source=$src")
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun attachHardwareAudioEffects(audioSessionId: Int) {
        releaseAudioEffects()
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
    }

    private fun releaseAudioEffects() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
    }

    private fun handlePartialUpdate(partial: String) {
        SessionBridge.updateState {
            it.copy(
                partialEnglish = partial,
                partialThai = if (partial.isBlank()) "" else it.partialThai
            )
        }

        livePartialTranslateJob?.cancel()
        if (partial.isBlank() || !settingsStore.isLivePartialTranslateEnabled()) {
            if (partial.isBlank()) lastLiveTranslatedPartial = ""
            return
        }

        val deltaChars = abs(partial.length - lastLiveTranslatedPartial.length)
        if (partial.length < 4 || (lastLiveTranslatedPartial.isNotEmpty() && deltaChars < 8)) {
            return
        }

        livePartialTranslateJob = serviceScope.launch {
            delay(1300L)
            val result = translationRepository.translate(
                text = partial,
                previousContext = null,
                forceFastFreeEngine = true
            )
            if (result.engineUsed != "Error" &&
                SessionBridge.captionState.value.partialEnglish == partial &&
                result.translatedText.isNotBlank()
            ) {
                lastLiveTranslatedPartial = partial
                SessionBridge.updateState {
                    it.copy(partialThai = result.translatedText)
                }
            }
        }
    }

    private fun enqueueFinalTranslation(sentence: String) {
        val clean = sentence.trim()
        if (clean.isEmpty()) return

        val itemId = itemIdCounter.getAndIncrement()
        val previousContext = lastEnglishContext
        lastEnglishContext = clean

        SessionBridge.appendItem(
            TranslationItem(
                id = itemId,
                originalText = clean,
                translatedText = "กำลังแปล...",
                engineUsed = "",
                isTranslating = true
            )
        )

        serviceScope.launch {
            val result = translationRepository.translate(
                text = clean,
                previousContext = previousContext,
                forceFastFreeEngine = false
            )

            SessionBridge.updateItem(itemId) {
                it.copy(
                    translatedText = result.translatedText,
                    engineUsed = result.engineUsed,
                    isTranslating = false
                )
            }

            // Persist updated transcript automatically so closing app or battery drain never loses data
            transcriptStorage.saveBackup(SessionBridge.items.value)

            SessionBridge.updateState {
                it.copy(
                    latestEnglish = clean,
                    latestThai = result.translatedText
                )
            }
        }
    }

    private fun activeModeStatusText(mode: AudioInputMode): String {
        return if (mode == AudioInputMode.SYSTEM_AUDIO) {
            "กำลังแปลเสียงระบบ (YouTube) — Neural ASR ไร้เสียงบี๊บ"
        } else {
            val agcLabel = if (settingsStore.isMicBoostEnabled()) " + ขยายเสียงพูดชัด" else ""
            "กำลังฟังไมค์ (Neural ASR ไร้เสียงบี๊บ$agcLabel)"
        }
    }

    private fun stopAudioCaptureOnly() {
        captureJob?.cancel()
        captureJob = null
        releaseAudioEffects()

        audioRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        audioRecord = null

        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        livePartialTranslateJob?.cancel()
        stopAudioCaptureOnly()
        sherpaEngine.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Interpreter Neural ASR",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "แสดงสถานะขณะฟังและแปลภาษาแบบเรียลไทม์"
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "LiveInterpreterService"
        private const val CHANNEL_ID = "live_interpreter_neural_channel"
        private const val NOTIFICATION_ID = 2101

        const val ACTION_START_MIC = "com.personal.interpreter.ACTION_START_MIC"
        const val ACTION_START_SYSTEM_AUDIO = "com.personal.interpreter.ACTION_START_SYSTEM_AUDIO"
        const val ACTION_PAUSE = "com.personal.interpreter.ACTION_PAUSE"
        const val ACTION_RESUME = "com.personal.interpreter.ACTION_RESUME"
        const val ACTION_STOP = "com.personal.interpreter.ACTION_STOP"
        const val ACTION_CLEAR_HISTORY = "com.personal.interpreter.ACTION_CLEAR_HISTORY"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CLEAR_HISTORY = "extra_clear_history"
    }
}

