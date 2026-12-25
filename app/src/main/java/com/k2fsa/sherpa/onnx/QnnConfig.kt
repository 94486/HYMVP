// Adapted from k2-fsa/sherpa-onnx (https://github.com/k2-fsa/sherpa-onnx)
// Copyright (c) k2-fsa / sherpa-onnx contributors.
// Licensed under the Apache License, Version 2.0; modified for HYMVP.
package com.k2fsa.sherpa.onnx

data class QnnConfig(
    var backendLib: String = "",
    var contextBinary: String = "",
    var systemLib: String = "",
    var htpPerfMode: Boolean = false,
)
