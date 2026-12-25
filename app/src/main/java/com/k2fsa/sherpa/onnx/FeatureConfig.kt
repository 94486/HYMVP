// Adapted from k2-fsa/sherpa-onnx (https://github.com/k2-fsa/sherpa-onnx)
// Copyright (c) k2-fsa / sherpa-onnx contributors.
// Licensed under the Apache License, Version 2.0; modified for HYMVP.
package com.k2fsa.sherpa.onnx

data class FeatureConfig(
    var sampleRate: Int = 16000,
    var featureDim: Int = 80,
    var dither: Float = 0.0f,
)

fun getFeatureConfig(sampleRate: Int, featureDim: Int): FeatureConfig {
    return FeatureConfig(sampleRate = sampleRate, featureDim = featureDim)
}
