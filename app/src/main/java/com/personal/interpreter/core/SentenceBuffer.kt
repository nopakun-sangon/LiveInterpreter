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
    private var partialIdleFlushJob: Job? = null
    private var latestUncommittedFromPartial: List<String> = emptyList()

    fun onPartialResult(partialText: String) {
        val clean = partialText.trim()
        if (clean.isEmpty()) return

        val chunksToFlush = mutableListOf<String>()
        var livePreview = ""

        synchronized(lock) {
            val rawWords = splitWords(clean)
            if (rawWords.isEmpty()) return

            // Strip words from this ongoing utterance that were already flushed mid-speech
            val startIdx = findUncommittedStartIndex(rawWords, committedPartialWords)
            if (startIdx == 0 && committedPartialWords.isNotEmpty() && rawWords.size < committedPartialWords.size - 2) {
                // SpeechRecognizer started a brand-new utterance silently
                committedPartialWords.clear()
            }

            val uncommitted = if (startIdx in 0..rawWords.size) {
                rawWords.subList(startIdx, rawWords.size)
            } else {
                emptyList()
            }

            val combined = mutableListOf<String>().apply {
                addAll(pendingWords)
                addAll(uncommitted)
            }

            var pendingRemaining = pendingWords.size

            // Incrementally flush chunks WHILE the speaker is still talking!
            while (combined.size >= PARTIAL_AUTO_SPLIT_WORDS || hasSentenceEndingWithMinWords(combined)) {
                val cut = findBestCutIndex(combined, isPartial = true) ?: break
                val flushed = combined.subList(0, cut).joinToString(" ").trim()
                if (flushed.isNotEmpty()) {
                    chunksToFlush.add(flushed)
                }

                // Track how many words came from pendingWords vs current raw partial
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

                // Remove flushed words from combined
                repeat(cut) { combined.removeAt(0) }
            }

            latestUncommittedFromPartial = combined.drop(pendingRemaining).toList()
            livePreview = combined.joinToString(" ").trim()
        }

        if (chunksToFlush.isNotEmpty()) {
            debounceJob?.cancel()
            chunksToFlush.forEach { onFlushSentence(it) }
        }
        onPartialUpdate(livePreview)

        // Auto-flush if the speaker pauses for 2.2s even while SpeechRecognizer stays open
        partialIdleFlushJob?.cancel()
        if (livePreview.isNotBlank()) {
            partialIdleFlushJob = scope.launch {
                delay(PARTIAL_IDLE_FLUSH_MS)
                flushLivePartialOnIdle()
            }
        }
    }

    private fun flushLivePartialOnIdle() {
        val textToFlush = synchronized(lock) {
            val allWords = mutableListOf<String>().apply {
                addAll(pendingWords)
                addAll(latestUncommittedFromPartial)
            }
            if (allWords.isEmpty()) return

            committedPartialWords.addAll(latestUncommittedFromPartial)
            pendingWords.clear()
            latestUncommittedFromPartial = emptyList()
            allWords.joinToString(" ").trim()
        }
        onPartialUpdate("")
        if (textToFlush.isNotEmpty()) {
            onFlushSentence(textToFlush)
        }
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
            partialIdleFlushJob?.cancel()
            latestUncommittedFromPartial = emptyList()
            val rawWords = splitWords(clean)
            val startIdx = findUncommittedStartIndex(rawWords, committedPartialWords)
            committedPartialWords.clear()

            val remainingFromFinal = if (startIdx in 0..rawWords.size) {
                rawWords.subList(startIdx, rawWords.size)
            } else {
                emptyList()
            }

            pendingWords.addAll(remainingFromFinal)

            // Split if the remaining tail is still long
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
            partialIdleFlushJob?.cancel()
            committedPartialWords.clear()
            val allWords = mutableListOf<String>().apply {
                addAll(pendingWords)
                addAll(latestUncommittedFromPartial)
            }
            pendingWords.clear()
            latestUncommittedFromPartial = emptyList()
            allWords.joinToString(" ").trim()
        }
        onPartialUpdate("")
        if (toFlush.isNotEmpty()) {
            onFlushSentence(toFlush)
        }
    }

    fun clear() {
        synchronized(lock) {
            debounceJob?.cancel()
            partialIdleFlushJob?.cancel()
            pendingWords.clear()
            committedPartialWords.clear()
            latestUncommittedFromPartial = emptyList()
        }
        onPartialUpdate("")
    }

    /**
     * Finds where the uncommitted words begin in [rawWords] after [committed] words
     * were already flushed mid-speech, tolerating minor SpeechRecognizer rewrites/punctuation.
     */
    private fun findUncommittedStartIndex(rawWords: List<String>, committed: List<String>): Int {
        if (committed.isEmpty()) return 0
        if (rawWords.size <= committed.size) {
            // Check if rawWords is just a slight rewrite of the already-committed prefix
            return if (rawWords.size >= committed.size - 2) rawWords.size else 0
        }

        // Try anchoring on the last 2 committed words around the expected boundary
        val anchorSize = minOf(2, committed.size)
        val anchor = committed.takeLast(anchorSize).map { normalizeWord(it) }
        val expectedEnd = committed.size
        val searchFrom = (expectedEnd - 3).coerceAtLeast(anchorSize)
        val searchTo = (expectedEnd + 3).coerceAtMost(rawWords.size)

        for (endPos in searchFrom..searchTo) {
            val candidate = rawWords.subList(endPos - anchorSize, endPos).map { normalizeWord(it) }
            if (candidate == anchor) {
                return endPos
            }
        }

        // Fallback to exact word count boundary
        return committed.size.coerceAtMost(rawWords.size)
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
        val punctuationMax = minOf(words.size - trailingGuard, 14)

        // 1. Prefer sentence-ending punctuation (. ? !) as soon as we have >= 4 words
        if (punctuationMax >= MIN_WORDS_IMMEDIATE_FLUSH) {
            for (i in (MIN_WORDS_IMMEDIATE_FLUSH - 1) until punctuationMax) {
                val w = words[i]
                if (w.endsWith(".") || w.endsWith("?") || w.endsWith("!")) {
                    return i + 1
                }
            }
        }

        val minCut = if (isPartial) 6 else 5
        val maxCut = minOf(words.size - (if (isPartial) 2 else 1), 14)
        if (maxCut < minCut) return null

        // 2. Prefer comma or semicolon
        for (i in (minCut - 1) until maxCut) {
            val w = words[i]
            if (w.endsWith(",") || w.endsWith(";")) {
                return i + 1
            }
        }

        // 3. Prefer splitting right before a conjunction
        for (i in minCut until maxCut) {
            val norm = normalizeWord(words[i])
            if (norm in SPLIT_CONJUNCTIONS) {
                return i
            }
        }

        // 4. Hard split at target chunk size (~11 words) so captions never stall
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
        private const val PARTIAL_AUTO_SPLIT_WORDS = 13
        private const val FINAL_MAX_WORDS_BEFORE_SPLIT = 14
        private const val TARGET_HARD_SPLIT_WORDS = 11
        private const val SHORT_FRAGMENT_DEBOUNCE_MS = 1300L
        private const val PARTIAL_IDLE_FLUSH_MS = 2200L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SPLIT_CONJUNCTIONS = setOf(
            "and", "but", "because", "so", "which", "that", "while", "when", "if", "then"
        )
    }
}
