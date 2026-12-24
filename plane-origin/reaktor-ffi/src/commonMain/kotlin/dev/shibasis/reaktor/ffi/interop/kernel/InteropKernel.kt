package dev.shibasis.reaktor.ffi.interop.kernel

/** Snapshot of Hermes JS VM memory usage reported by the native runtime kernel. */
data class InteropHeapStats(
    val allocatedBytes: Long = 0L,
    val heapSizeBytes: Long = 0L,
    val externalBytes: Long = 0L,
    val totalAllocatedBytes: Long = 0L,
    val vaBytes: Long = 0L,
    val numCollections: Long = 0L,
)

/** A backend owns its runtime, callbacks and thread policy. No platform handle escapes this boundary. */
interface InteropKernel : AutoCloseable {
    fun callNative(module: String, operation: String, request: String): String
    fun callTypeScript(module: String, operation: String, request: String): String
    fun evaluate(source: String, sourceName: String)
    fun trimMemory(cause: String = "memory_pressure") {}

    /** Evaluates JS source bytes or precompiled Hermes `.hbc` bytecode bytes. */
    fun evaluateBytes(bytes: ByteArray, sourceName: String = "bundle.hbc") {
        evaluate(bytes.decodeToString(), sourceName)
    }

    /** Evaluates a JS/Hermes `.hbc` file directly from disk (zero-copy `mmap` on native backends). */
    fun evaluateFile(filePath: String, sourceName: String = filePath) {
        throw UnsupportedOperationException("evaluateFile is not supported by this InteropKernel")
    }

    /** Returns the shared C++ Tier-1 `rffi_runtime` generational handle bound to `ReaktorFFI` in Hermes. */
    fun rffiHandle(): Long = 0L

    /** Attaches an external shared `rffi_runtime` handle (survives Hermes OTA VM swaps). */
    fun attachRffiRuntime(handle: Long) {
        throw UnsupportedOperationException("attachRffiRuntime is not supported by this InteropKernel")
    }

    fun heapStats(): InteropHeapStats = InteropHeapStats()
    fun bytecodeVersion(): Int = 0
    fun isHermesBytecode(bytes: ByteArray): Boolean = false
}

fun interface HostDispatch {
    fun invoke(module: String, operation: String, request: String): String
}

internal expect fun mobileKernel(dispatch: HostDispatch): InteropKernel
