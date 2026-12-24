package com.personal.interpreter.data

enum class AudioInputMode {
    MIC,
    SYSTEM_AUDIO
}

enum class TranslationEngine {
    GOOGLE_TRANSLATE,
    GEMINI_FLASH
}

data class TranslationItem(
    val id: Long,
    val originalText: String,
    val translatedText: String,
    val engineUsed: String,
    val isTranslating: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class LiveCaptionState(
    val partialEnglish: String = "",
    val partialThai: String = "",
    val latestEnglish: String = "",
    val latestThai: String = "",
    val isListening: Boolean = false,
    val isPaused: Boolean = false,
    val isPopupVisible: Boolean = false,
    val mode: AudioInputMode = AudioInputMode.MIC,
    val statusMessage: String = "พร้อมใช้งาน"
)

