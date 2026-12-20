package com.hymvp.player.translate

import android.content.Context
import com.hymvp.player.BuildConfig

/** Creates the translation backend selected by the active product flavor. */
object EngineFactory {
    fun create(
        context: Context,
        modelPath: String,
        listener: (MtState, String, String) -> Unit,
    ): TranslationEngine {
        return if (BuildConfig.MT_ENGINE == "voxnexus") {
            VoxNexusEngine(context, modelPath, listener)
        } else {
            LlamaServer(context, modelPath, listener)
        }
    }
}