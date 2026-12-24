@file:Suppress("KotlinJniMissingFunction")

package dev.shibasis.reaktor.ffi.interop.kernel

import dev.shibasis.reaktor.ffi.interop.generated.TypeScriptBundle

internal actual fun mobileKernel(dispatch: HostDispatch): InteropKernel =
    AndroidKernel(dispatch).withBundle(TypeScriptBundle.source)

@androidx.annotation.Keep
internal class AndroidKernel(private val dispatch: HostDispatch) : InteropKernel {
    private var handle = create()

    private fun liveHandle() = handle.also { check(it != 0L) { "Interop runtime is closed" } }

    override fun callNative(module: String, operation: String, request: String) =
        nativeCall(liveHandle(), module, operation, request)

    override fun callTypeScript(module: String, operation: String, request: String) =
        typescriptCall(liveHandle(), module, operation, request)

    override fun evaluate(source: String, sourceName: String) =
        evaluateSource(liveHandle(), source, sourceName)

    override fun evaluateBytes(bytes: ByteArray, sourceName: String) =
        evaluateBytesNative(liveHandle(), bytes, sourceName)

    override fun evaluateFile(filePath: String, sourceName: String) =
        evaluateFileNative(liveHandle(), filePath, sourceName)

    override fun rffiHandle(): Long = rffiHandleNative(liveHandle())

    override fun attachRffiRuntime(handle: Long) = attachRffiNative(liveHandle(), handle)

    override fun heapStats(): InteropHeapStats {
        val raw = heapStatsNative(liveHandle())
        return InteropHeapStats(
            allocatedBytes = raw.getOrElse(0) { 0L },
            heapSizeBytes = raw.getOrElse(1) { 0L },
            externalBytes = raw.getOrElse(2) { 0L },
            totalAllocatedBytes = raw.getOrElse(3) { 0L },
            vaBytes = raw.getOrElse(4) { 0L },
            numCollections = raw.getOrElse(5) { 0L },
        )
    }

    override fun bytecodeVersion(): Int = bytecodeVersionNative()

    override fun isHermesBytecode(bytes: ByteArray): Boolean = isHermesBytecodeNative(bytes)

    override fun trimMemory(cause: String) = trimMemoryNative(liveHandle(), cause)

    override fun close() {
        if (handle == 0L) return
        destroy(handle)
        handle = 0L
    }

    // Called by the owned C++ callback; R8 must retain the method and class names.
    @androidx.annotation.Keep
    fun invokeHost(module: String, operation: String, request: String) = dispatch.invoke(module, operation, request)

    private external fun create(): Long
    private external fun destroy(handle: Long)
    private external fun nativeCall(handle: Long, module: String, operation: String, request: String): String
    private external fun typescriptCall(handle: Long, module: String, operation: String, request: String): String
    private external fun evaluateSource(handle: Long, source: String, name: String)
    private external fun evaluateBytesNative(handle: Long, bytes: ByteArray, name: String)
    private external fun evaluateFileNative(handle: Long, filePath: String, name: String)
    private external fun rffiHandleNative(handle: Long): Long
    private external fun attachRffiNative(handle: Long, rffiHandle: Long)
    private external fun heapStatsNative(handle: Long): LongArray
    private external fun bytecodeVersionNative(): Int
    private external fun isHermesBytecodeNative(bytes: ByteArray): Boolean
    private external fun trimMemoryNative(handle: Long, cause: String)

    companion object {
        init {
            System.loadLibrary("ReaktorFFI")
        }
    }
}
