package com.personal.interpreter.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
        .retryOnConnectionFailure(true)
        .build()

    // In-memory cache to avoid duplicate API calls (e.g. live partial -> final sentence)
    private val cache = ConcurrentHashMap<String, TranslationResult>()

    // Cooldown timestamps (epoch ms) when an endpoint hits HTTP 429
    private val gtxCooldownUntil = AtomicLong(0L)
    private val clients5CooldownUntil = AtomicLong(0L)
    private val microsoftCooldownUntil = AtomicLong(0L)
    private val myMemoryCooldownUntil = AtomicLong(0L)

    suspend fun translate(
        text: String,
        previousContext: String? = null,
        forceFastFreeEngine: Boolean = false
    ): TranslationResult = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return@withContext TranslationResult("", "None")
        }

        val preferred = settingsStore.getPreferredEngine()
        val engine = if (forceFastFreeEngine && preferred == TranslationEngine.GEMINI_FLASH) {
            TranslationEngine.GOOGLE_TRANSLATE
        } else {
            preferred
        }

        val cacheKey = "${engine.name}:${cleanText.lowercase()}"
        if (engine != TranslationEngine.GEMINI_FLASH) {
            cache[cacheKey]?.let { return@withContext it }
        }

        var lastError = ""

        // Optional Primary: Gemini 2.5 Flash (when user selects Gemini + provides API Key)
        if (engine == TranslationEngine.GEMINI_FLASH) {
            val apiKey = settingsStore.getGeminiApiKey()
            if (apiKey.isNotBlank()) {
                val (geminiText, err) = translateWithGemini(cleanText, previousContext, apiKey)
                if (!geminiText.isNullOrBlank()) {
                    return@withContext TranslationResult(geminiText, "Gemini Flash")
                }
                if (!err.isNullOrBlank()) lastError = "Gemini: $err"
            }
        }

        val now = System.currentTimeMillis()

        // Optional Primary: Microsoft Translator first if user explicitly picked Microsoft
        if (engine == TranslationEngine.MICROSOFT_TRANSLATOR && now >= microsoftCooldownUntil.get()) {
            val (msText, err, code) = translateWithMicrosoftEdge(cleanText)
            if (!msText.isNullOrBlank()) {
                val res = TranslationResult(msText, "Microsoft Translator")
                putCache(cacheKey, res)
                return@withContext res
            }
            if (code == 429) microsoftCooldownUntil.set(now + RATE_LIMIT_COOLDOWN_MS)
            if (!err.isNullOrBlank()) lastError = "Microsoft: $err"
        }

        // Free Tier 1: Google Translate (gtx)
        if (now >= gtxCooldownUntil.get()) {
            val (gtxText, err, code) = translateWithGoogleGtx(cleanText)
            if (!gtxText.isNullOrBlank()) {
                val res = TranslationResult(gtxText, "Google Translate")
                putCache(cacheKey, res)
                return@withContext res
            }
            if (code == 429) gtxCooldownUntil.set(now + RATE_LIMIT_COOLDOWN_MS)
            if (!err.isNullOrBlank()) lastError = "Google(1): $err"
        }

        // Free Tier 2: Google Translate (clients5 chrome-ex endpoint - separate bucket)
        if (now >= clients5CooldownUntil.get()) {
            val (c5Text, err, code) = translateWithGoogleClients5(cleanText)
            if (!c5Text.isNullOrBlank()) {
                val res = TranslationResult(c5Text, "Google Translate (Alt)")
                putCache(cacheKey, res)
                return@withContext res
            }
            if (code == 429) clients5CooldownUntil.set(now + RATE_LIMIT_COOLDOWN_MS)
            if (!err.isNullOrBlank()) lastError = "Google(2): $err"
        }

        // Free Tier 3 (Right after Google!): Microsoft Translator (zero-key Edge endpoint)
        if (engine != TranslationEngine.MICROSOFT_TRANSLATOR && now >= microsoftCooldownUntil.get()) {
            val (msText, err, code) = translateWithMicrosoftEdge(cleanText)
            if (!msText.isNullOrBlank()) {
                val res = TranslationResult(msText, "Microsoft Translator")
                putCache(cacheKey, res)
                return@withContext res
            }
            if (code == 429) microsoftCooldownUntil.set(now + RATE_LIMIT_COOLDOWN_MS)
            if (!err.isNullOrBlank()) lastError = "Microsoft: $err"
        }

        // Free Tier 4: MyMemory Translation API (emergency independent fallback)
        if (now >= myMemoryCooldownUntil.get()) {
            val (mmText, err, code) = translateWithMyMemory(cleanText)
            if (!mmText.isNullOrBlank()) {
                val res = TranslationResult(mmText, "MyMemory")
                putCache(cacheKey, res)
                return@withContext res
            }
            if (code == 429) myMemoryCooldownUntil.set(now + RATE_LIMIT_COOLDOWN_MS)
            if (!err.isNullOrBlank()) lastError = "MyMemory: $err"
        }

        val detail = if (lastError.isNotBlank()) " ($lastError)" else ""
        TranslationResult("ไม่สามารถแปลข้อความได้ในขณะนี้$detail", "Error")
    }

    private fun putCache(key: String, result: TranslationResult) {
        if (cache.size > MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        cache[key] = result
    }

    private fun translateWithGemini(
        text: String,
        previousContext: String?,
        apiKey: String
    ): Pair<String?, String?> {
        return try {
            val url =
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"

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
                    return null to "HTTP ${response.code}"
                }
                val raw = response.body?.string() ?: return null to "Empty body"
                val root = JSONObject(raw)
                val candidates = root.optJSONArray("candidates") ?: return null to "No candidates"
                if (candidates.length() == 0) return null to "Empty candidates"
                val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null to "No content"
                val parts = content.optJSONArray("parts") ?: return null to "No parts"
                if (parts.length() == 0) return null to "Empty parts"
                val out = parts.getJSONObject(0).optString("text").trim().ifBlank { null }
                out to null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini error", e)
            null to e.javaClass.simpleName
        }
    }

    private fun translateWithGoogleGtx(text: String): Triple<String?, String?, Int> {
        return try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url =
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=th&dt=t&q=$encoded"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", CHROME_USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Triple(null, "HTTP ${response.code}", response.code)
                }
                val raw = response.body?.string() ?: return Triple(null, "Empty", response.code)
                val rootArray = JSONArray(raw)
                val sentencesArray = rootArray.optJSONArray(0)
                    ?: return Triple(null, "Parse error", response.code)
                val builder = StringBuilder()
                for (i in 0 until sentencesArray.length()) {
                    val segment = sentencesArray.optJSONArray(i) ?: continue
                    val translatedPart = segment.optString(0, "")
                    if (translatedPart.isNotEmpty() && translatedPart != "null") {
                        builder.append(translatedPart)
                    }
                }
                val result = builder.toString().trim().ifBlank { null }
                Triple(result, null, response.code)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Google gtx error", e)
            Triple(null, e.javaClass.simpleName, -1)
        }
    }

    private fun translateWithGoogleClients5(text: String): Triple<String?, String?, Int> {
        return try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url =
                "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=en&tl=th&q=$encoded"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", CHROME_USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Triple(null, "HTTP ${response.code}", response.code)
                }
                val raw = response.body?.string()?.trim()
                    ?: return Triple(null, "Empty", response.code)

                val rootArray = JSONArray(raw)
                if (rootArray.length() == 0) return Triple(null, "Empty array", response.code)

                val first = rootArray.get(0)
                val translated = when (first) {
                    is String -> first.trim()
                    is JSONArray -> first.optString(0, "").trim()
                    else -> ""
                }.ifBlank { null }

                Triple(translated, null, response.code)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Google clients5 error", e)
            Triple(null, e.javaClass.simpleName, -1)
        }
    }

    private fun translateWithMicrosoftEdge(text: String): Triple<String?, String?, Int> {
        return try {
            val url =
                "https://edge.microsoft.com/translate/translatetext?from=en&to=th&isEnterpriseClient=false"
            val payload = JSONArray().put(text).toString()

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", EDGE_USER_AGENT)
                .header("Accept", "application/json, text/plain, */*")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Triple(null, "HTTP ${response.code}", response.code)
                }
                val raw = response.body?.string()?.trim()
                    ?: return Triple(null, "Empty", response.code)
                val rootArray = JSONArray(raw)
                if (rootArray.length() == 0) return Triple(null, "Empty array", response.code)

                val firstObj = rootArray.optJSONObject(0)
                    ?: return Triple(null, "Parse error", response.code)
                val translations = firstObj.optJSONArray("translations")
                    ?: return Triple(null, "No translations", response.code)
                if (translations.length() == 0) return Triple(null, "Empty translations", response.code)

                val builder = StringBuilder()
                for (i in 0 until translations.length()) {
                    val part = translations.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (part.isNotEmpty()) {
                        if (builder.isNotEmpty()) builder.append(' ')
                        builder.append(part)
                    }
                }
                val translated = builder.toString().trim().ifBlank { null }
                Triple(translated, null, response.code)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Microsoft Edge translator error", e)
            Triple(null, e.javaClass.simpleName, -1)
        }
    }

    private fun translateWithMyMemory(text: String): Triple<String?, String?, Int> {
        return try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val url = "https://api.mymemory.translated.net/get?q=$encoded&langpair=en|th"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", CHROME_USER_AGENT)
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Triple(null, "HTTP ${response.code}", response.code)
                }
                val raw = response.body?.string() ?: return Triple(null, "Empty", response.code)
                val root = JSONObject(raw)
                val responseStatus = root.optInt("responseStatus", 200)
                if (responseStatus == 429) {
                    return Triple(null, "HTTP 429", 429)
                }
                val responseData = root.optJSONObject("responseData")
                    ?: return Triple(null, "No responseData", response.code)
                val translated = responseData.optString("translatedText", "").trim().ifBlank { null }
                Triple(translated, null, response.code)
            }
        } catch (e: Exception) {
            Log.w(TAG, "MyMemory error", e)
            Triple(null, e.javaClass.simpleName, -1)
        }
    }

    companion object {
        private const val TAG = "TranslationRepository"
        private const val MAX_CACHE_ENTRIES = 200
        private const val RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val CHROME_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; SM-X520) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val EDGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        private const val SYSTEM_PROMPT =
            "คุณคือล่ามแปลภาษาสำหรับการประชุมสาย IT/DevOps แปลจากภาษาอังกฤษเป็นภาษาไทยให้กระชับ เป็นธรรมชาติ อ่านง่าย และคงคำศัพท์เทคนิคภาษาอังกฤษไว้ ตอบกลับเฉพาะคำแปลภาษาไทยเท่านั้น"
    }
}
