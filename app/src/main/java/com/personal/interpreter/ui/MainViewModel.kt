package com.personal.interpreter.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.interpreter.core.AudioCaptureService
import com.personal.interpreter.core.SentenceBuffer
import com.personal.interpreter.core.SessionBridge
import com.personal.interpreter.core.SpeechManager
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.data.SettingsStore
import com.personal.interpreter.data.TranslationEngine
import com.personal.interpreter.data.TranslationItem
import com.personal.interpreter.data.TranslationRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val translationRepository = TranslationRepository(settingsStore)

    private val idCounter = AtomicLong(1L)
    private var lastEnglishContext: String? = null
    private var lastLiveTranslatedPartial: String = ""
    private var livePartialTranslateJob: Job? = null

    private val _items = MutableStateFlow<List<TranslationItem>>(emptyList())
    val items: StateFlow<List<TranslationItem>> = _items.asStateFlow()

    val captionState: StateFlow<LiveCaptionState> = SessionBridge.captionState

    private val _preferredEngine = MutableStateFlow(settingsStore.getPreferredEngine())
    val preferredEngine: StateFlow<TranslationEngine> = _preferredEngine.asStateFlow()

    private val _geminiApiKey = MutableStateFlow(settingsStore.getGeminiApiKey())
    val geminiApiKey: StateFlow<String> = _geminiApiKey.asStateFlow()

    private val _livePartialTranslate = MutableStateFlow(settingsStore.isLivePartialTranslateEnabled())
    val livePartialTranslate: StateFlow<Boolean> = _livePartialTranslate.asStateFlow()

    private val _preferOnDeviceStt = MutableStateFlow(settingsStore.isPreferOnDeviceStt())
    val preferOnDeviceStt: StateFlow<Boolean> = _preferOnDeviceStt.asStateFlow()

    private val sentenceBuffer = SentenceBuffer(
        scope = viewModelScope,
        onPartialUpdate = { partial ->
            handlePartialUpdate(partial)
        },
        onFlushSentence = { sentence ->
            enqueueFinalTranslation(sentence)
        }
    )

    private val speechManager = SpeechManager(
        context = appContext,
        onPartialResult = { partial ->
            sentenceBuffer.onPartialResult(partial)
        },
        onFinalResult = { finalText ->
            sentenceBuffer.onFinalResult(finalText)
        },
        onStatusChange = { status ->
            SessionBridge.updateState { it.copy(statusMessage = status) }
        },
        onCycleReset = {
            sentenceBuffer.onRecognitionCycleStarted()
        }
    )

    init {
        SessionBridge.onTogglePauseFromOverlay = {
            togglePauseOrStart()
        }
        SessionBridge.onStopFromOverlay = {
            stopAndClear(clearHistory = false)
        }
    }

    fun selectInputMode(mode: AudioInputMode) {
        val current = captionState.value
        if (current.mode == mode) return

        // Stop existing capture cleanly before switching
        if (current.isListening) {
            sentenceBuffer.flushNow()
            speechManager.stop()
        }
        if (mode == AudioInputMode.MIC) {
            stopSystemAudioService()
        }

        SessionBridge.updateState {
            it.copy(
                mode = mode,
                isListening = false,
                isPaused = false,
                partialEnglish = "",
                partialThai = "",
                statusMessage = if (mode == AudioInputMode.MIC) {
                    "โหมดไมค์พร้อมใช้งาน"
                } else {
                    "โหมดเสียงระบบ (YouTube) — กดปุ่มเริ่มเพื่ออนุญาตดักเสียง"
                }
            )
        }
    }

    fun startMicListening() {
        stopSystemAudioService()
        SessionBridge.updateState {
            it.copy(
                mode = AudioInputMode.MIC,
                isListening = true,
                isPaused = false,
                statusMessage = "กำลังเริ่มฟังไมค์..."
            )
        }
        speechManager.start(AudioInputMode.MIC, _preferOnDeviceStt.value)
    }

    fun startSystemAudioListening() {
        SessionBridge.updateState {
            it.copy(
                mode = AudioInputMode.SYSTEM_AUDIO,
                isListening = true,
                isPaused = false,
                statusMessage = "กำลังเชื่อมต่อเสียงระบบ (YouTube)..."
            )
        }
        viewModelScope.launch {
            // Wait briefly for AudioCaptureService to initialize AudioRecord
            var waited = 0
            while (!AudioCaptureService.isCapturing.value && waited < 2500) {
                delay(100)
                waited += 100
            }
            if (AudioCaptureService.isCapturing.value) {
                speechManager.start(AudioInputMode.SYSTEM_AUDIO, _preferOnDeviceStt.value)
            } else {
                SessionBridge.updateState {
                    it.copy(
                        isListening = false,
                        statusMessage = "ไม่สามารถดักจับเสียงระบบได้ กรุณาลองใหม่อีกครั้ง"
                    )
                }
            }
        }
    }

    fun togglePauseOrStart() {
        val current = captionState.value
        when {
            !current.isListening -> {
                if (current.mode == AudioInputMode.MIC) {
                    startMicListening()
                } else if (AudioCaptureService.isCapturing.value) {
                    startSystemAudioListening()
                }
            }

            current.isPaused -> {
                SessionBridge.updateState { it.copy(isPaused = false) }
                speechManager.resume()
            }

            else -> {
                sentenceBuffer.flushNow()
                SessionBridge.updateState { it.copy(isPaused = true, statusMessage = "หยุดชั่วคราว") }
                speechManager.pause()
            }
        }
    }

    fun stopAndClear(clearHistory: Boolean = true) {
        livePartialTranslateJob?.cancel()
        sentenceBuffer.clear()
        speechManager.stop()
        stopSystemAudioService()

        if (clearHistory) {
            _items.value = emptyList()
            lastEnglishContext = null
        }

        SessionBridge.updateState {
            it.copy(
                isListening = false,
                isPaused = false,
                partialEnglish = "",
                partialThai = "",
                latestEnglish = if (clearHistory) "" else it.latestEnglish,
                latestThai = if (clearHistory) "" else it.latestThai,
                statusMessage = if (clearHistory) "ล้างข้อความและหยุดแล้ว" else "หยุดการฟังแล้ว"
            )
        }
    }

    fun updateSettings(
        engine: TranslationEngine,
        apiKey: String,
        enableLivePartialTranslate: Boolean,
        preferOnDevice: Boolean
    ) {
        settingsStore.setPreferredEngine(engine)
        settingsStore.setGeminiApiKey(apiKey)
        settingsStore.setLivePartialTranslateEnabled(enableLivePartialTranslate)
        settingsStore.setPreferOnDeviceStt(preferOnDevice)

        _preferredEngine.value = engine
        _geminiApiKey.value = apiKey.trim()
        _livePartialTranslate.value = enableLivePartialTranslate
        _preferOnDeviceStt.value = preferOnDevice
    }

    fun exportTranscript(): String {
        return _items.value.joinToString("\n\n") { item ->
            "EN: ${item.originalText}\nTH: ${item.translatedText}"
        }
    }

    private fun handlePartialUpdate(partial: String) {
        SessionBridge.updateState {
            it.copy(
                partialEnglish = partial,
                partialThai = if (partial.isBlank()) "" else it.partialThai
            )
        }

        livePartialTranslateJob?.cancel()
        if (partial.isBlank() || !_livePartialTranslate.value) {
            if (partial.isBlank()) lastLiveTranslatedPartial = ""
            return
        }

        // Skip tiny incremental updates (< 4 chars or < 8 chars change) to prevent API rate-limiting
        val deltaChars = kotlin.math.abs(partial.length - lastLiveTranslatedPartial.length)
        if (partial.length < 4 || (lastLiveTranslatedPartial.isNotEmpty() && deltaChars < 8)) {
            return
        }

        // Debounced live translation using cached multi-tier free Google Translate
        livePartialTranslateJob = viewModelScope.launch {
            delay(1400L)
            val result = translationRepository.translate(
                text = partial,
                previousContext = null,
                forceGoogleTranslate = true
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

        val itemId = idCounter.getAndIncrement()
        val previousContext = lastEnglishContext
        lastEnglishContext = clean

        val placeholder = TranslationItem(
            id = itemId,
            originalText = clean,
            translatedText = "กำลังแปล...",
            engineUsed = "",
            isTranslating = true
        )
        _items.update { it + placeholder }

        viewModelScope.launch {
            val result = translationRepository.translate(
                text = clean,
                previousContext = previousContext,
                forceGoogleTranslate = false
            )

            _items.update { list ->
                list.map { item ->
                    if (item.id == itemId) {
                        item.copy(
                            translatedText = result.translatedText,
                            engineUsed = result.engineUsed,
                            isTranslating = false
                        )
                    } else {
                        item
                    }
                }
            }

            SessionBridge.updateState {
                it.copy(
                    latestEnglish = clean,
                    latestThai = result.translatedText
                )
            }
        }
    }

    private fun stopSystemAudioService() {
        val stopIntent = Intent(appContext, AudioCaptureService::class.java).apply {
            action = AudioCaptureService.ACTION_STOP
        }
        runCatching { appContext.startService(stopIntent) }
    }

    override fun onCleared() {
        livePartialTranslateJob?.cancel()
        speechManager.destroy()
        stopSystemAudioService()
        SessionBridge.onTogglePauseFromOverlay = null
        SessionBridge.onStopFromOverlay = null
        super.onCleared()
    }
}

