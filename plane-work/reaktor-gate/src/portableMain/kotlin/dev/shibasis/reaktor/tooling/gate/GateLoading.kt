package dev.shibasis.reaktor.tooling.gate

internal actual fun nativeGateKernel(): Result<GateKernel> =
    Result.failure(UnsupportedOperationException("The rgate native library loads only on the JVM"))
