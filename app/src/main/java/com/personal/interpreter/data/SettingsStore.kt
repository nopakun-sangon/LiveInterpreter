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

    fun isMicBoostEnabled(): Boolean {
        return prefs.getBoolean(KEY_MIC_BOOST, true)
    }

    fun setMicBoostEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MIC_BOOST, enabled).apply()
    }

    fun getPopupFontScale(): Float {
        return prefs.getFloat(KEY_POPUP_FONT_SCALE, 1.0f).coerceIn(0.85f, 1.40f)
    }

    fun setPopupFontScale(scale: Float) {
        prefs.edit().putFloat(KEY_POPUP_FONT_SCALE, scale.coerceIn(0.85f, 1.40f)).apply()
    }

    fun getPopupWidthDp(): Int {
        return prefs.getInt(KEY_POPUP_WIDTH_DP, -1)
    }

    fun getPopupHeightDp(): Int {
        return prefs.getInt(KEY_POPUP_HEIGHT_DP, 220)
    }

    fun setPopupSizeDp(widthDp: Int, heightDp: Int) {
        prefs.edit()
            .putInt(KEY_POPUP_WIDTH_DP, widthDp)
            .putInt(KEY_POPUP_HEIGHT_DP, heightDp)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "live_interpreter_prefs_v2"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_ENGINE = "preferred_engine"
        private const val KEY_LIVE_PARTIAL_TRANSLATE = "live_partial_translate"
        private const val KEY_MIC_BOOST = "mic_boost_agc"
        private const val KEY_POPUP_FONT_SCALE = "popup_font_scale"
        private const val KEY_POPUP_WIDTH_DP = "popup_width_dp"
        private const val KEY_POPUP_HEIGHT_DP = "popup_height_dp"
    }
}
