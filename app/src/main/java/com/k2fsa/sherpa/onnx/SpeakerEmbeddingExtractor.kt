// Adapted from k2-fsa/sherpa-onnx (https://github.com/k2-fsa/sherpa-onnx)
// Copyright (c) k2-fsa / sherpa-onnx contributors.
// Licensed under the Apache License, Version 2.0; modified for HYMVP.
package com.k2fsa.sherpa.onnx

import android.content.res.AssetManager

data class SpeakerEmbeddingExtractorConfig(
    var model: String = "",
    var numThreads: Int = 1,
    var debug: Boolean = false,
    var provider: String = "cpu",
)

/**
 * Minimal binding for the speaker-embedding-extractor symbols already exported by
 * libsherpa-onnx-jni.so. Mirrors the layout of the vendored OfflineRecognizer
 * binding: configs are passed as Kotlin data classes and read field-by-field in JNI.
 */
class SpeakerEmbeddingExtractor(
    assetManager: AssetManager? = null,
    val config: SpeakerEmbeddingExtractorConfig,
) {
    private var ptr: Long = 0L

    init {
        ptr = if (assetManager != null) {
            newFromAsset(assetManager, config)
        } else {
            newFromFile(config)
        }
        require(ptr != 0L) { "Failed to create SpeakerEmbeddingExtractor" }
    }

    fun createStream(): OnlineStream {
        val p = createStream(ptr)
        return OnlineStream(p)
    }

    fun isReady(stream: OnlineStream): Boolean = isReady(ptr, stream.ptr)

    fun dim(): Int = dim(ptr)

    fun compute(stream: OnlineStream): FloatArray = compute(ptr, stream.ptr)

    fun release() {
        if (ptr != 0L) {
            delete(ptr)
            ptr = 0L
        }
    }

    protected fun finalize() {
        release()
    }

    private external fun newFromAsset(
        assetManager: AssetManager,
        config: SpeakerEmbeddingExtractorConfig,
    ): Long

    private external fun newFromFile(
        config: SpeakerEmbeddingExtractorConfig,
    ): Long

    private external fun delete(ptr: Long)

    private external fun createStream(ptr: Long): Long

    private external fun isReady(ptr: Long, streamPtr: Long): Boolean

    private external fun compute(ptr: Long, streamPtr: Long): FloatArray

    private external fun dim(ptr: Long): Int

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}