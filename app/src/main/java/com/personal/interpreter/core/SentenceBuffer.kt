package com.personal.interpreter.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SentenceBuffer(
    private val scope: CoroutineScope,
    private val onPartialUpdate: (String) -> Unit,
    private val onFlushSentence: (String) -> Unit
) {
    private val lock = Any()
    private val pendingWords = mutableListOf<String>()
    private val committedPartialWords = mutableListOf<String>()
    private var debounceJob: Job? = null

    /**
     * Called by SpeechManager whenever a new recognition cycle starts so stale
     * partial-tracking state can NEVER swallow words from a new utterance.
     */
    fun onRecognitionCycleStarted() {
        synchronized(lock) {
            committedPartialWords.clear()
        }
    }

    fun onPartialResult(partialText: String) {
        val clean = partialText.trim()
        if (clean.isEmpty()) return

        val chunksToFlush = mutableListOf<String>()
        var livePreview = ""

        synchronized(lock) {
            val rawWords = splitWords(clean)
            if (rawWords.isEmpty()) return

            val startIdx = findSafeUncommittedStartIndex(rawWords, committedPartialWords)
            if (startIdx == 0 && committedPartialWords.isNotEmpty()) {
                // Anchor didn't match -> fresh utterance; never drop words
                committedPartialWords.clear()
            }

            val uncommitted = rawWords.subList(startIdx, rawWords.size)
            val combined = mutableListOf<String>().apply {
                addAll(pendingWords)
                addAll(uncommitted)
            }

            var pendingRemaining = pendingWords.size

            // Incrementally split ONLY when a continuous utterance grows long (>= 14 words)
            // or has a clear sentence-ending punctuation mark (. ? !) with >= 4 words
            while (combined.size >= PARTIAL_AUTO_SPLIT_WORDS || hasSentenceEndingWithMinWords(combined)) {
                val cut = findBestCutIndex(combined, isPartial = true) ?: break
                val flushed = combined.subList(0, cut).joinToString(" ").trim()
                if (flushed.isNotEmpty()) {
                    chunksToFlush.add(flushed)
                }

                val takenFromPending = minOf(cut, pendingRemaining)
                val takenFromPartial = cut - takenFromPending
                if (takenFromPending > 0) {
                    repeat(takenFromPending) { pendingWords.removeAt(0) }
                    pendingRemaining -= takenFromPending
                }
                if (takenFromPartial > 0) {
                    val partialSlice = combined.subList(takenFromPending, cut)
                    committedPartialWords.addAll(partialSlice)
                }

                repeat(cut) { combined.removeAt(0) }
            }

            livePreview = combined.joinToString(" ").trim()
        }

        if (chunksToFlush.isNotEmpty()) {
            debounceJob?.cancel()
            chunksToFlush.forEach { onFlushSentence(it) }
        }
        onPartialUpdate(livePreview)
    }

    fun onFinalResult(finalText: String) {
        val clean = finalText.trim()
        if (clean.isEmpty()) {
            synchronized(lock) { committedPartialWords.clear() }
            return
        }

        val chunksToFlush = mutableListOf<String>()
        var shouldStartDebounce = false
        var remainingPreview = ""

        synchronized(lock) {
            debounceJob?.cancel()
            val rawWords = splitWords(clean)
            val startIdx = findSafeUncommittedStartIndex(rawWords, committedPartialWords)
            committedPartialWords.clear()

            val remainingFromFinal = rawWords.subList(startIdx, rawWords.size)
            pendingWords.addAll(remainingFromFinal)

            while (pendingWords.size >= FINAL_MAX_WORDS_BEFORE_SPLIT) {
                val cut = findBestCutIndex(pendingWords, isPartial = false) ?: break
                val chunk = pendingWords.subList(0, cut).joinToString(" ").trim()
                if (chunk.isNotEmpty()) {
                    chunksToFlush.add(chunk)
                }
                repeat(cut) { pendingWords.removeAt(0) }
            }

            if (pendingWords.isNotEmpty()) {
                val tailText = pendingWords.joinToString(" ").trim()
                val endsWithPunctuation = tailText.endsWith(".") ||
                    tailText.endsWith("?") ||
                    tailText.endsWith("!")

                if (endsWithPunctuation || pendingWords.size >= MIN_WORDS_IMMEDIATE_FLUSH) {
                    chunksToFlush.add(tailText)
                    pendingWords.clear()
                } else {
                    remainingPreview = tailText
                    shouldStartDebounce = true
                }
            }
        }

        chunksToFlush.forEach { onFlushSentence(it) }
        onPartialUpdate(remainingPreview)

        if (shouldStartDebounce) {
            debounceJob = scope.launch {
                delay(SHORT_FRAGMENT_DEBOUNCE_MS)
                flushNow()
            }
        }
    }

    fun flushNow() {
        val toFlush = synchronized(lock) {
            debounceJob?.cancel()
            committedPartialWords.clear()
            val text = pendingWords.joinToString(" ").trim()
            pendingWords.clear()
            text
        }
        onPartialUpdate("")
        if (toFlush.isNotEmpty()) {
            onFlushSentence(toFlush)
        }
    }

    fun clear() {
        synchronized(lock) {
            debounceJob?.cancel()
            pendingWords.clear()
            committedPartialWords.clear()
        }
        onPartialUpdate("")
    }

    /**
     * Strictly verifies that [rawWords] actually contains the tail of [committed] near the expected
     * boundary before stripping it. If it does NOT match, returns 0 so new words are NEVER lost.
     */
    private fun findSafeUncommittedStartIndex(rawWords: List<String>, committed: List<String>): Int {
        if (committed.isEmpty()) return 0

        val anchorSize = minOf(2, committed.size)
        val anchor = committed.takeLast(anchorSize).map { normalizeWord(it) }
        val expectedEnd = committed.size
        val searchFrom = (expectedEnd - 3).coerceAtLeast(anchorSize)
        val searchTo = (expectedEnd + 3).coerceAtMost(rawWords.size)

        if (searchFrom <= searchTo) {
            for (endPos in searchFrom..searchTo) {
                val candidate = rawWords.subList(endPos - anchorSize, endPos).map { normalizeWord(it) }
                if (candidate == anchor) {
                    return endPos
                }
            }
        }

        // Also check single last word if SpeechRecognizer rewrote the second-to-last word
        val lastWord = normalizeWord(committed.last())
        val singleFrom = (expectedEnd - 2).coerceAtLeast(1)
        val singleTo = (expectedEnd + 2).coerceAtMost(rawWords.size)
        if (singleFrom <= singleTo && lastWord.length >= 2) {
            for (endPos in singleFrom..singleTo) {
                if (normalizeWord(rawWords[endPos - 1]) == lastWord) {
                    return endPos
                }
            }
        }

        // Did NOT match -> treat as fresh text; NEVER blindly chop words
        return 0
    }

    private fun hasSentenceEndingWithMinWords(words: List<String>): Boolean {
        if (words.size < MIN_WORDS_IMMEDIATE_FLUSH) return false
        for (i in (MIN_WORDS_IMMEDIATE_FLUSH - 1) until words.size - 1) {
            val w = words[i]
            if (w.endsWith(".") || w.endsWith("?") || w.endsWith("!")) {
                return true
            }
        }
        return false
    }

    private fun findBestCutIndex(words: List<String>, isPartial: Boolean): Int? {
        val trailingGuard = if (isPartial) 1 else 0
        val punctuationMax = minOf(words.size - trailingGuard, 15)

        if (punctuationMax >= MIN_WORDS_IMMEDIATE_FLUSH) {
            for (i in (MIN_WORDS_IMMEDIATE_FLUSH - 1) until punctuationMax) {
                val w = words[i]
                if (w.endsWith(".") || w.endsWith("?") || w.endsWith("!")) {
                    return i + 1
                }
            }
        }

        val minCut = if (isPartial) 6 else 5
        val maxCut = minOf(words.size - (if (isPartial) 2 else 1), 15)
        if (maxCut < minCut) return null

        for (i in (minCut - 1) until maxCut) {
            val w = words[i]
            if (w.endsWith(",") || w.endsWith(";")) {
                return i + 1
            }
        }

        for (i in minCut until maxCut) {
            val norm = normalizeWord(words[i])
            if (norm in SPLIT_CONJUNCTIONS) {
                return i
            }
        }

        return minOf(TARGET_HARD_SPLIT_WORDS, maxCut)
    }

    private fun normalizeWord(word: String): String {
        return word.lowercase().trim(',', '.', '?', '!', ';', ':', '"', '\'')
    }

    private fun splitWords(text: String): List<String> {
        return text.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
    }

    companion object {
        private const val MIN_WORDS_IMMEDIATE_FLUSH = 4
        private const val PARTIAL_AUTO_SPLIT_WORDS = 14
        private const val FINAL_MAX_WORDS_BEFORE_SPLIT = 15
        private const val TARGET_HARD_SPLIT_WORDS = 12
        private const val SHORT_FRAGMENT_DEBOUNCE_MS = 1500L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SPLIT_CONJUNCTIONS = setOf(
            "and", "but", "because", "so", "which", "that", "while", "when", "if", "then"
        )
    }
}
