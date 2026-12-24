package com.personal.interpreter.data

import android.content.Context
import com.personal.interpreter.BuildConfig

class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getGeminiApiKey(): String {
        val saved = prefs.getString(KEY_GEMINI_API, "")?.trim().orEmpty()
        return saved.ifBlank { BuildConfig.GEMINI_API_KEY.trim() }
    }

    fun setGeminiApiKey(apiKey: String) {
        prefs.edit().putString(KEY_GEMINI_API, apiKey.trim()).apply()
    }

    fun getPreferredEngine(): TranslationEngine {
        val name = prefs.getString(KEY_ENGINE, TranslationEngine.GOOGLE_TRANSLATE.name)
        return runCatching { TranslationEngine.valueOf(name ?: "") }
            .getOrDefault(TranslationEngine.GOOGLE_TRANSLATE)
    }

    fun setPreferredEngine(engine: TranslationEngine) {
        prefs.edit().putString(KEY_ENGINE, engine.name).apply()
    }

    fun isLivePartialTranslateEnabled(): Boolean {
        return prefs.getBoolean(KEY_LIVE_PARTIAL_TRANSLATE, true)
    }

    fun setLivePartialTranslateEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LIVE_PARTIAL_TRANSLATE, enabled).apply()
    }

    fun isPreferOnDeviceStt(): Boolean {
        return prefs.getBoolean(KEY_PREFER_ON_DEVICE_STT, true)
    }

    fun setPreferOnDeviceStt(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PREFER_ON_DEVICE_STT, enabled).apply()
    }

    companion object {
        private const val PREFS_NAME = "live_interpreter_prefs"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_ENGINE = "preferred_engine"
        private const val KEY_LIVE_PARTIAL_TRANSLATE = "live_partial_translate"
        private const val KEY_PREFER_ON_DEVICE_STT = "prefer_on_device_stt"
    }
}

