package com.personal.interpreter.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TranscriptStorage(context: Context) {

    private val backupFile = File(context.filesDir, BACKUP_FILENAME)
    private val fileLock = Any()

    suspend fun saveBackup(items: List<TranslationItem>) = withContext(Dispatchers.IO) {
        runCatching {
            val completed = items.filter { !it.isTranslating && it.originalText.isNotBlank() }
            val arr = JSONArray()
            for (item in completed) {
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("originalText", item.originalText)
                        put("translatedText", item.translatedText)
                        put("engineUsed", item.engineUsed)
                        put("timestampMs", item.timestampMs)
                    }
                )
            }
            synchronized(fileLock) {
                backupFile.writeText(arr.toString(), Charsets.UTF_8)
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to save transcript backup", e)
        }
    }

    suspend fun loadBackup(): List<TranslationItem> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = synchronized(fileLock) {
                if (!backupFile.exists()) return@withContext emptyList()
                backupFile.readText(Charsets.UTF_8)
            }
            if (raw.isBlank()) return@withContext emptyList()

            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val orig = obj.optString("originalText", "").trim()
                    val trans = obj.optString("translatedText", "").trim()
                    if (orig.isNotEmpty()) {
                        add(
                            TranslationItem(
                                id = obj.optLong("id", (i + 1).toLong()),
                                originalText = orig,
                                translatedText = trans,
                                engineUsed = obj.optString("engineUsed", ""),
                                isTranslating = false,
                                timestampMs = obj.optLong("timestampMs", System.currentTimeMillis())
                            )
                        )
                    }
                }
            }
        }.getOrElse { e ->
            Log.w(TAG, "Failed to load transcript backup", e)
            emptyList()
        }
    }

    suspend fun clearBackup() = withContext(Dispatchers.IO) {
        runCatching {
            synchronized(fileLock) {
                if (backupFile.exists()) {
                    backupFile.delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "TranscriptStorage"
        private const val BACKUP_FILENAME = "auto_saved_transcript_v2.json"

        fun suggestFileName(): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US)
            return "Transcript_${fmt.format(Date())}.txt"
        }

        fun formatForTxtExport(items: List<TranslationItem>): String {
            if (items.isEmpty()) return ""
            val headerFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

            val sb = StringBuilder()
            sb.appendLine("=== Live Interpreter Transcript ===")
            sb.appendLine("Exported: ${headerFmt.format(Date())}")
            sb.appendLine("Total segments: ${items.size}")
            sb.appendLine("===================================")
            sb.appendLine()

            for (item in items) {
                val timeStr = timeFmt.format(Date(item.timestampMs))
                sb.appendLine("[$timeStr] EN: ${item.originalText}")
                sb.appendLine("           TH: ${item.translatedText}")
                sb.appendLine()
            }
            return sb.toString().trimEnd()
        }
    }
}
