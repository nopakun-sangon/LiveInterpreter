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
    private val pendingBuilder = StringBuilder()
    private var debounceJob: Job? = null

    fun onPartialResult(partialText: String) {
        val clean = partialText.trim()
        if (clean.isEmpty()) return

        val preview = synchronized(lock) {
            if (pendingBuilder.isNotEmpty()) {
                "${pendingBuilder.toString().trim()} $clean"
            } else {
                clean
            }
        }
        onPartialUpdate(preview)
    }

    fun onFinalResult(finalText: String) {
        val clean = finalText.trim()
        if (clean.isEmpty()) return

        val chunksToFlush = mutableListOf<String>()
        var shouldStartDebounce = false
        var remainingPreview = ""

        synchronized(lock) {
            debounceJob?.cancel()
            if (pendingBuilder.isNotEmpty()) {
                pendingBuilder.append(' ')
            }
            pendingBuilder.append(clean)

            var current = pendingBuilder.toString().trim()
            var words = splitWords(current)

            // Rule 3: If speaker talks continuously (> 18 words), split at comma or conjunction
            while (words.size >= MAX_WORDS_BEFORE_FORCE_SPLIT) {
                val splitResult = splitLongUtterance(current)
                if (splitResult != null) {
                    chunksToFlush.add(splitResult.first)
                    current = splitResult.second
                    words = splitWords(current)
                } else {
                    break
                }
            }

            pendingBuilder.clear()
            if (current.isNotEmpty()) {
                val endsWithPunctuation = current.endsWith(".") ||
                    current.endsWith("?") ||
                    current.endsWith("!")

                when {
                    // Rule 1: Sentence punctuation or normal length (>= 6 words) -> flush now
                    endsWithPunctuation || words.size >= MIN_WORDS_IMMEDIATE_FLUSH -> {
                        chunksToFlush.add(current)
                    }
                    // Rule 2: Short fragment (< 6 words) -> debounce 1.7s to merge with next utterance
                    else -> {
                        pendingBuilder.append(current)
                        remainingPreview = current
                        shouldStartDebounce = true
                    }
                }
            }
        }

        chunksToFlush.forEach { sentence ->
            onFlushSentence(sentence)
        }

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
            val text = pendingBuilder.toString().trim()
            pendingBuilder.clear()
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
            pendingBuilder.clear()
        }
        onPartialUpdate("")
    }

    private fun splitWords(text: String): List<String> {
        return text.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
    }

    private fun splitLongUtterance(text: String): Pair<String, String>? {
        val words = splitWords(text)
        if (words.size < MAX_WORDS_BEFORE_FORCE_SPLIT) return null

        // Prefer splitting at a comma between word index 7 and 17
        for (i in 7 until minOf(words.size - 2, 18)) {
            if (words[i].endsWith(",") || words[i].endsWith(";")) {
                val first = words.subList(0, i + 1).joinToString(" ").trim()
                val second = words.subList(i + 1, words.size).joinToString(" ").trim()
                if (first.isNotEmpty() && second.isNotEmpty()) {
                    return first to second
                }
            }
        }

        // Next prefer splitting before a conjunction between word index 8 and 17
        for (i in 8 until minOf(words.size - 2, 18)) {
            val normalized = words[i].lowercase().trim(',', '.', ';')
            if (normalized in SPLIT_CONJUNCTIONS) {
                val first = words.subList(0, i).joinToString(" ").trim()
                val second = words.subList(i, words.size).joinToString(" ").trim()
                if (first.isNotEmpty() && second.isNotEmpty()) {
                    return first to second
                }
            }
        }

        // Fallback hard split at word 15
        val cut = 15
        val first = words.subList(0, cut).joinToString(" ").trim()
        val second = words.subList(cut, words.size).joinToString(" ").trim()
        return if (first.isNotEmpty() && second.isNotEmpty()) first to second else null
    }

    companion object {
        private const val MIN_WORDS_IMMEDIATE_FLUSH = 6
        private const val MAX_WORDS_BEFORE_FORCE_SPLIT = 18
        private const val SHORT_FRAGMENT_DEBOUNCE_MS = 1700L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SPLIT_CONJUNCTIONS = setOf("and", "but", "because", "so", "which", "that", "while")
    }
}

