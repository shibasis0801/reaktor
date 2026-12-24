package dev.shibasis.reaktor.core.memory

import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

@OptIn(NativeRuntimeApi::class)
internal actual fun onPlatformMemoryPressure(level: MemoryPressureLevel) {
    when (level) {
        MemoryPressureLevel.Critical, MemoryPressureLevel.Background -> GC.collect()
        MemoryPressureLevel.Normal, MemoryPressureLevel.Moderate -> Unit
    }
}
