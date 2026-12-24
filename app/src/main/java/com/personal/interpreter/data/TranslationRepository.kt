package com.personal.interpreter.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class TranslationResult(
    val translatedText: String,
    val engineUsed: String
)

class TranslationRepository(
    private val settingsStore: SettingsStore
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun translate(
        text: String,
        previousContext: String? = null,
        forceGoogleTranslate: Boolean = false
    ): TranslationResult = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return@withContext TranslationResult("", "None")
        }

        val engine = if (forceGoogleTranslate) {
            TranslationEngine.GOOGLE_TRANSLATE
        } else {
            settingsStore.getPreferredEngine()
        }

        if (engine == TranslationEngine.GEMINI_FLASH) {
            val apiKey = settingsStore.getGeminiApiKey()
            if (apiKey.isNotBlank()) {
                val geminiResult = runCatching {
                    translateWithGemini(cleanText, previousContext, apiKey)
                }.getOrNull()

                if (!geminiResult.isNullOrBlank()) {
                    return@withContext TranslationResult(geminiResult, "Gemini Flash")
                }
            }
        }

        val googleResult = runCatching {
            translateWithGoogleGtx(cleanText)
        }.getOrNull()

        if (!googleResult.isNullOrBlank()) {
            TranslationResult(googleResult, "Google Translate")
        } else {
            TranslationResult("ไม่สามารถแปลข้อความได้ในขณะนี้", "Error")
        }
    }

    private fun translateWithGemini(
        text: String,
        previousContext: String?,
        apiKey: String
    ): String? {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"

        val userPrompt = if (!previousContext.isNullOrBlank()) {
            """
            บริบทประโยคก่อนหน้า (ห้ามแปลประโยคนี้ ใช้เพื่อเข้าใจคำสรรพนามเท่านั้น):
            $previousContext

            แปลประโยคปัจจุบันต่อไปนี้เป็นภาษาไทย:
            $text
            """.trimIndent()
        } else {
            text
        }

        val bodyJson = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", userPrompt))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 256)
                }
            )
        }

        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return null
            }
            val raw = response.body?.string() ?: return null
            val root = JSONObject(raw)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            if (parts.length() == 0) return null
            return parts.getJSONObject(0).optString("text").trim().ifBlank { null }
        }
    }

    private fun translateWithGoogleGtx(text: String): String? {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=th&dt=t&q=$encoded"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return null
            }
            val raw = response.body?.string() ?: return null
            val rootArray = JSONArray(raw)
            val sentencesArray = rootArray.optJSONArray(0) ?: return null
            val builder = StringBuilder()
            for (i in 0 until sentencesArray.length()) {
                val segment = sentencesArray.optJSONArray(i) ?: continue
                val translatedPart = segment.optString(0, "")
                if (translatedPart.isNotEmpty() && translatedPart != "null") {
                    builder.append(translatedPart)
                }
            }
            return builder.toString().trim().ifBlank { null }
        }
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "คุณคือล่ามแปลภาษาสำหรับการประชุมสาย IT/DevOps แปลจากภาษาอังกฤษเป็นภาษาไทยให้กระชับ เป็นธรรมชาติ อ่านง่าย และคงคำศัพท์เทคนิคภาษาอังกฤษไว้ ตอบกลับเฉพาะคำแปลภาษาไทยเท่านั้น"
    }
}

