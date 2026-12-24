package dev.shibasis.reaktor.tooling.gate

internal actual fun nativeGateKernel(): Result<GateKernel> = NativeGateLibrary.kernel()
