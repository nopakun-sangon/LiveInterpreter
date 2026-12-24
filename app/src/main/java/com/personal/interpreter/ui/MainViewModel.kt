package com.personal.interpreter.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.interpreter.core.LiveInterpreterService
import com.personal.interpreter.core.SessionBridge
import com.personal.interpreter.data.AudioInputMode
import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.data.SettingsStore
import com.personal.interpreter.data.TranscriptStorage
import com.personal.interpreter.data.TranslationEngine
import com.personal.interpreter.data.TranslationItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val transcriptStorage = TranscriptStorage(appContext)

    val items: StateFlow<List<TranslationItem>> = SessionBridge.items
    val captionState: StateFlow<LiveCaptionState> = SessionBridge.captionState

    private val _preferredEngine = MutableStateFlow(settingsStore.getPreferredEngine())
    val preferredEngine: StateFlow<TranslationEngine> = _preferredEngine.asStateFlow()

    private val _geminiApiKey = MutableStateFlow(settingsStore.getGeminiApiKey())
    val geminiApiKey: StateFlow<String> = _geminiApiKey.asStateFlow()

    private val _livePartialTranslate = MutableStateFlow(settingsStore.isLivePartialTranslateEnabled())
    val livePartialTranslate: StateFlow<Boolean> = _livePartialTranslate.asStateFlow()

    private val _micBoostEnabled = MutableStateFlow(settingsStore.isMicBoostEnabled())
    val micBoostEnabled: StateFlow<Boolean> = _micBoostEnabled.asStateFlow()

    init {
        SessionBridge.updateState {
            it.copy(popupFontScale = settingsStore.getPopupFontScale())
        }
        SessionBridge.onTogglePauseFromOverlay = {
            togglePauseOrStart()
        }
        SessionBridge.onAdjustPopupFontScale = { delta ->
            val next = (SessionBridge.captionState.value.popupFontScale + delta).coerceIn(0.85f, 1.40f)
            settingsStore.setPopupFontScale(next)
            SessionBridge.updateState { it.copy(popupFontScale = next) }
        }

        // Restore auto-saved transcript from previous session if memory is currently empty
        viewModelScope.launch {
            if (SessionBridge.items.value.isEmpty() && !SessionBridge.captionState.value.isListening) {
                val restored = transcriptStorage.loadBackup()
                if (restored.isNotEmpty() && SessionBridge.items.value.isEmpty()) {
                    SessionBridge.setItems(restored)
                    val last = restored.last()
                    SessionBridge.updateState {
                        it.copy(
                            latestEnglish = last.originalText,
                            latestThai = last.translatedText,
                            statusMessage = "กู้คืนบันทึกอัตโนมัติ (${restored.size} ข้อความ)"
                        )
                    }
                }
            }
        }
    }

    fun selectInputMode(mode: AudioInputMode) {
        val current = captionState.value
        if (current.mode == mode) return

        if (current.isListening) {
            sendServiceAction(LiveInterpreterService.ACTION_STOP, clearHistory = false)
        }

        SessionBridge.updateState {
            it.copy(
                mode = mode,
                isListening = false,
                isPaused = false,
                audioLevel = 0f,
                partialEnglish = "",
                partialThai = "",
                statusMessage = if (mode == AudioInputMode.MIC) {
                    "โหมดไมค์พร้อมใช้งาน (Neural ASR ไร้เสียงบี๊บ)"
                } else {
                    "โหมดเสียงระบบ (YouTube) — กด ▶ เพื่ออนุญาตดักเสียง"
                }
            )
        }
    }

    fun startMicListening() {
        val intent = Intent(appContext, LiveInterpreterService::class.java).apply {
            action = LiveInterpreterService.ACTION_START_MIC
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    fun startSystemAudioListening(resultCode: Int, data: Intent) {
        val intent = Intent(appContext, LiveInterpreterService::class.java).apply {
            action = LiveInterpreterService.ACTION_START_SYSTEM_AUDIO
            putExtra(LiveInterpreterService.EXTRA_RESULT_CODE, resultCode)
            putExtra(LiveInterpreterService.EXTRA_RESULT_DATA, data)
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    fun togglePauseOrStart() {
        val current = captionState.value
        when {
            !current.isListening -> {
                if (current.mode == AudioInputMode.MIC) {
                    startMicListening()
                }
            }
            current.isPaused -> sendServiceAction(LiveInterpreterService.ACTION_RESUME)
            else -> sendServiceAction(LiveInterpreterService.ACTION_PAUSE)
        }
    }

    fun stopAndClear(clearHistory: Boolean = true) {
        if (captionState.value.isListening) {
            sendServiceAction(LiveInterpreterService.ACTION_STOP, clearHistory = clearHistory)
        } else if (clearHistory) {
            SessionBridge.clearItems()
            viewModelScope.launch { transcriptStorage.clearBackup() }
            SessionBridge.updateState {
                it.copy(
                    partialEnglish = "",
                    partialThai = "",
                    latestEnglish = "",
                    latestThai = "",
                    statusMessage = "ล้างข้อความแล้ว"
                )
            }
        }
    }

    fun updateSettings(
        engine: TranslationEngine,
        apiKey: String,
        enableLivePartialTranslate: Boolean,
        enableMicBoost: Boolean
    ) {
        settingsStore.setPreferredEngine(engine)
        settingsStore.setGeminiApiKey(apiKey)
        settingsStore.setLivePartialTranslateEnabled(enableLivePartialTranslate)
        settingsStore.setMicBoostEnabled(enableMicBoost)

        _preferredEngine.value = engine
        _geminiApiKey.value = apiKey.trim()
        _livePartialTranslate.value = enableLivePartialTranslate
        _micBoostEnabled.value = enableMicBoost
    }

    fun exportTranscriptForClipboard(): String {
        return items.value.joinToString("\n\n") { item ->
            "EN: ${item.originalText}\nTH: ${item.translatedText}"
        }
    }

    fun exportTranscriptForFile(): String {
        return TranscriptStorage.formatForTxtExport(items.value)
    }

    private fun sendServiceAction(action: String, clearHistory: Boolean = false) {
        val intent = Intent(appContext, LiveInterpreterService::class.java).apply {
            this.action = action
            putExtra(LiveInterpreterService.EXTRA_CLEAR_HISTORY, clearHistory)
        }
        runCatching { appContext.startService(intent) }
    }
}
