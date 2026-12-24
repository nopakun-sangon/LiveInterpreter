package com.personal.interpreter.core

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Continuous, zero-beep On-Device Neural Streaming ASR powered by Sherpa-ONNX v2.0.4
 * + Kroko 2025 Streaming Zipformer2 English (punctuated, mixed-case, real-time word-by-word).
 */
class SherpaStreamingEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onPartialText: (String) -> Unit,
    private val onFinalSentence: (String) -> Unit
) {
    private val lock = Any()
    private var recognizer: OnlineRecognizer? = null
    private var stream: OnlineStream? = null

    // Tracks words already flushed mid-stream BEFORE recognizer.reset(stream)
    private val committedStreamWords = mutableListOf<String>()
    // Short fragment (< 4 words) waiting briefly to merge with immediate continuation
    private val pendingShortWords = mutableListOf<String>()
    private var shortFragmentJob: Job? = null
    private var lastEmittedPartial: String = ""

    val isInitialized: Boolean
        get() = synchronized(lock) { recognizer != null }

    fun initialize(): Boolean {
        synchronized(lock) {
            if (recognizer != null) return true
            return try {
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$MODEL_DIR/encoder.onnx",
                        decoder = "$MODEL_DIR/decoder.onnx",
                        joiner = "$MODEL_DIR/joiner.onnx"
                    ),
                    tokens = "$MODEL_DIR/tokens.txt",
                    numThreads = threads,
                    debug = false,
                    provider = "cpu",
                    modelType = "zipformer2"
                )

                val endpointConfig = EndpointConfig(
                    // Rule 1: Reset after 2.4s of pure silence even if nothing was spoken
                    rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 2.4f, minUtteranceLength = 0.0f),
                    // Rule 2: Commit utterance after 1.15s of pause following active speech
                    rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.15f, minUtteranceLength = 0.0f),
                    // Rule 3: Hard safety endpoint at 16s of non-stop speech
                    rule3 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 0.0f, minUtteranceLength = 16.0f)
                )

                val config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelConfig,
                    endpointConfig = endpointConfig,
                    enableEndpoint = true,
                    decodingMethod = "modified_beam_search",
                    maxActivePaths = 4
                )

                val rec = OnlineRecognizer(
                    assetManager = context.assets,
                    config = config
                )
                recognizer = rec
                stream = rec.createStream()
                Log.i(TAG, "Sherpa-ONNX Kroko 2025 Streaming Engine initialized ($threads threads)")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize Sherpa-ONNX OnlineRecognizer", e)
                false
            }
        }
    }

    /**
     * Feeds 16kHz float [-1.0, 1.0] audio samples directly into the neural streaming decoder.
     * Runs with ZERO gaps and ZERO system beeps.
     */
    fun acceptAudioSamples(samples: FloatArray) {
        if (samples.isEmpty()) return

        val flushedSentences = mutableListOf<String>()
        var livePreview: String? = null
        var scheduleShortDebounce = false

        synchronized(lock) {
            val rec = recognizer ?: return
            val st = stream ?: rec.createStream().also { stream = it }

            st.acceptWaveform(samples, sampleRate = SAMPLE_RATE)
            while (rec.isReady(st)) {
                rec.decode(st)
            }

            val rawText = rec.getResult(st).text.trim()
            val isEndpoint = rec.isEndpoint(st)

            if (rawText.isNotEmpty()) {
                val rawWords = splitWords(rawText)
                val startIdx = findUncommittedIndexInSameStream(rawWords, committedStreamWords)
                val uncommitted = rawWords.subList(startIdx, rawWords.size)

                val combined = mutableListOf<String>().apply {
                    addAll(pendingShortWords)
                    addAll(uncommitted)
                }
                var pendingCount = pendingShortWords.size

                // Real-time incremental split when speaker talks continuously (>= 14 words or clear sentence stop)
                while (combined.size >= AUTO_SPLIT_WORDS || hasCompletedSentenceBoundary(combined)) {
                    val cut = findBestCutIndex(combined, isFinalEndpoint = false) ?: break
                    val chunk = combined.subList(0, cut).joinToString(" ").trim()
                    if (chunk.isNotEmpty()) {
                        flushedSentences.add(chunk)
                    }

                    val fromPending = minOf(cut, pendingCount)
                    val fromStream = cut - fromPending
                    if (fromPending > 0) {
                        repeat(fromPending) { pendingShortWords.removeAt(0) }
                        pendingCount -= fromPending
                    }
                    if (fromStream > 0) {
                        committedStreamWords.addAll(combined.subList(fromPending, cut))
                    }
                    repeat(cut) { combined.removeAt(0) }
                }

                if (isEndpoint) {
                    shortFragmentJob?.cancel()
                    committedStreamWords.clear()
                    rec.reset(st)

                    // Flush remaining words at endpoint
                    pendingShortWords.clear()
                    pendingShortWords.addAll(combined)

                    while (pendingShortWords.size >= AUTO_SPLIT_WORDS) {
                        val cut = findBestCutIndex(pendingShortWords, isFinalEndpoint = true) ?: break
                        val chunk = pendingShortWords.subList(0, cut).joinToString(" ").trim()
                        if (chunk.isNotEmpty()) flushedSentences.add(chunk)
                        repeat(cut) { pendingShortWords.removeAt(0) }
                    }

                    if (pendingShortWords.isNotEmpty()) {
                        val tail = pendingShortWords.joinToString(" ").trim()
                        val endsPunct = tail.endsWith(".") || tail.endsWith("?") || tail.endsWith("!")
                        if (endsPunct || pendingShortWords.size >= MIN_WORDS_IMMEDIATE_FLUSH) {
                            flushedSentences.add(tail)
                            pendingShortWords.clear()
                            livePreview = ""
                        } else {
                            // Short 1-3 word phrase -> hold 1.2s in case speaker immediately continues
                            livePreview = tail
                            scheduleShortDebounce = true
                        }
                    } else {
                        livePreview = ""
                    }
                } else {
                    val previewCandidate = combined.joinToString(" ").trim()
                    if (previewCandidate != lastEmittedPartial) {
                        livePreview = previewCandidate
                    }
                }
            } else if (isEndpoint) {
                committedStreamWords.clear()
                rec.reset(st)
            }
        }

        if (flushedSentences.isNotEmpty()) {
            shortFragmentJob?.cancel()
            flushedSentences.forEach { onFinalSentence(it) }
        }

        if (livePreview != null) {
            lastEmittedPartial = livePreview!!
            onPartialText(livePreview!!)
        }

        if (scheduleShortDebounce) {
            shortFragmentJob?.cancel()
            shortFragmentJob = scope.launch {
                delay(SHORT_PHRASE_DEBOUNCE_MS)
                flushPendingNow()
            }
        }
    }

    fun flushPendingNow() {
        val textToFlush = synchronized(lock) {
            shortFragmentJob?.cancel()
            val rec = recognizer
            val st = stream
            var streamRemainder = emptyList<String>()

            if (rec != null && st != null) {
                val rawText = rec.getResult(st).text.trim()
                if (rawText.isNotEmpty()) {
                    val rawWords = splitWords(rawText)
                    val startIdx = findUncommittedIndexInSameStream(rawWords, committedStreamWords)
                    streamRemainder = rawWords.subList(startIdx, rawWords.size)
                }
                rec.reset(st)
            }

            committedStreamWords.clear()
            val all = mutableListOf<String>().apply {
                addAll(pendingShortWords)
                addAll(streamRemainder)
            }
            pendingShortWords.clear()
            lastEmittedPartial = ""
            all.joinToString(" ").trim()
        }

        onPartialText("")
        if (textToFlush.isNotEmpty()) {
            onFinalSentence(textToFlush)
        }
    }

    fun resetSession() {
        synchronized(lock) {
            shortFragmentJob?.cancel()
            pendingShortWords.clear()
            committedStreamWords.clear()
            lastEmittedPartial = ""
            val rec = recognizer
            val st = stream
            if (rec != null && st != null) {
                rec.reset(st)
            }
        }
        onPartialText("")
    }

    fun release() {
        synchronized(lock) {
            shortFragmentJob?.cancel()
            pendingShortWords.clear()
            committedStreamWords.clear()
            runCatching { stream?.release() }
            stream = null
            runCatching { recognizer?.release() }
            recognizer = null
        }
    }

    /**
     * Within a single unbroken OnlineStream (before reset), decoded words grow monotonically
     * with minor beam-search boundary refinements. Match tail anchor around committed.size.
     */
    private fun findUncommittedIndexInSameStream(rawWords: List<String>, committed: List<String>): Int {
        if (committed.isEmpty()) return 0
        if (rawWords.isEmpty()) return 0

        val anchorSize = minOf(2, committed.size)
        val anchor = committed.takeLast(anchorSize).map { normalize(it) }
        val expected = committed.size
        val from = (expected - 3).coerceAtLeast(anchorSize)
        val to = (expected + 3).coerceAtMost(rawWords.size)

        if (from <= to) {
            for (endPos in from..to) {
                val sub = rawWords.subList(endPos - anchorSize, endPos).map { normalize(it) }
                if (sub == anchor) return endPos
            }
        }

        // Single-word boundary fallback within the same stream
        val lastWord = normalize(committed.last())
        val sFrom = (expected - 2).coerceAtLeast(1)
        val sTo = (expected + 2).coerceAtMost(rawWords.size)
        if (sFrom <= sTo && lastWord.isNotEmpty()) {
            for (endPos in sFrom..sTo) {
                if (normalize(rawWords[endPos - 1]) == lastWord) return endPos
            }
        }

        return expected.coerceAtMost(rawWords.size)
    }

    private fun hasCompletedSentenceBoundary(words: List<String>): Boolean {
        if (words.size < MIN_WORDS_IMMEDIATE_FLUSH + 2) return false
        // Require at least 2 words AFTER the period/question mark so beam search has stabilized it
        for (i in (MIN_WORDS_IMMEDIATE_FLUSH - 1) until (words.size - 2)) {
            val w = words[i]
            if (w.endsWith(".") || w.endsWith("?") || w.endsWith("!")) {
                return true
            }
        }
        return false
    }

    private fun findBestCutIndex(words: List<String>, isFinalEndpoint: Boolean): Int? {
        val guard = if (isFinalEndpoint) 0 else 2
        val punctMax = minOf(words.size - guard, 15)

        if (punctMax >= MIN_WORDS_IMMEDIATE_FLUSH) {
            for (i in (MIN_WORDS_IMMEDIATE_FLUSH - 1) until punctMax) {
                val w = words[i]
                if (w.endsWith(".") || w.endsWith("?") || w.endsWith("!")) {
                    return i + 1
                }
            }
        }

        val minCut = if (isFinalEndpoint) 5 else 6
        val maxCut = minOf(words.size - guard, 15)
        if (maxCut < minCut) return null

        for (i in (minCut - 1) until maxCut) {
            val w = words[i]
            if (w.endsWith(",") || w.endsWith(";")) {
                return i + 1
            }
        }

        for (i in minCut until maxCut) {
            if (normalize(words[i]) in CONJUNCTIONS) {
                return i
            }
        }

        return minOf(12, maxCut)
    }

    private fun normalize(w: String): String =
        w.lowercase().trim(',', '.', '?', '!', ';', ':', '"', '\'')

    private fun splitWords(text: String): List<String> =
        text.split(WHITESPACE).filter { it.isNotBlank() }

    companion object {
        private const val TAG = "SherpaStreamingEngine"
        const val SAMPLE_RATE = 16_000
        private const val MODEL_DIR = "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06"
        private const val MIN_WORDS_IMMEDIATE_FLUSH = 4
        private const val AUTO_SPLIT_WORDS = 14
        private const val SHORT_PHRASE_DEBOUNCE_MS = 1250L
        private val WHITESPACE = Regex("\\s+")
        private val CONJUNCTIONS = setOf(
            "and", "but", "because", "so", "which", "that", "while", "when", "if", "then"
        )
    }
}

