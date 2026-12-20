package com.hymvp.player.translate

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A single translation request produced from one subtitle clause.
 *
 * @param targetCode       app-level target code: zh / en / ja / ko / zh-TW
 * @param targetPromptName Chinese target name used by instruction-tuned engines (Hy-MT3)
 * @param sourceLang       language tag reported by SenseVoice for this utterance (zh/en/ja/ko/yue/"")
 */
data class TranslateRequest(
    val text: String,
    val targetCode: String,
    val targetPromptName: String,
    val sourceLang: String = "",
    /** Previous sentence in the same scene, used as disambiguation context. */
    val context: String = "",
)

/**
 * Common contract for local MT backends so the caption pipeline is engine-agnostic.
 * Implementations: [LlamaServer] (Hy-MT3 via llama.cpp) and [VoxNexusEngine] (VoxNexus-MT CLI workers).
 */
interface TranslationEngine {
    val isReady: Boolean
    val backendLabel: String
    val lastError: String

    fun start()
    fun stop()

    /** Optional warm-up request (model already loaded); default runs one tiny translation. */
    fun warmUp(request: TranslateRequest, cancel: AtomicBoolean = AtomicBoolean(false)) {
        if (isReady) translate(request, cancel) { }
    }

    /**
     * Blocking translation of one clause. Returns null when [cancel] was set,
     * otherwise the translated text. Must be called from a worker thread.
     */
    @Throws(Exception::class)
    fun translate(request: TranslateRequest, cancel: AtomicBoolean, onDelta: (String) -> Unit): String?
}