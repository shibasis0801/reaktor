@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.ffi.interop.kernel

import cnames.structs.ReaktorInteropResult
import dev.shibasis.reaktor.ffi.interop.generated.TypeScriptBundle
import dev.shibasis.reaktor.native.ReaktorInteropHeapStats
import dev.shibasis.reaktor.native.ReaktorInterop_attachRffi
import dev.shibasis.reaktor.native.ReaktorInterop_bytecodeVersion
import dev.shibasis.reaktor.native.ReaktorInterop_close
import dev.shibasis.reaktor.native.ReaktorInterop_create
import dev.shibasis.reaktor.native.ReaktorInterop_error
import dev.shibasis.reaktor.native.ReaktorInterop_evaluate
import dev.shibasis.reaktor.native.ReaktorInterop_evaluateBytes
import dev.shibasis.reaktor.native.ReaktorInterop_evaluateFile
import dev.shibasis.reaktor.native.ReaktorInterop_failure
import dev.shibasis.reaktor.native.ReaktorInterop_heapStats
import dev.shibasis.reaktor.native.ReaktorInterop_isHermesBytecode
import dev.shibasis.reaktor.native.ReaktorInterop_native
import dev.shibasis.reaktor.native.ReaktorInterop_release
import dev.shibasis.reaktor.native.ReaktorInterop_rffiHandle
import dev.shibasis.reaktor.native.ReaktorInterop_success
import dev.shibasis.reaktor.native.ReaktorInterop_trimMemory
import dev.shibasis.reaktor.native.ReaktorInterop_typescript
import dev.shibasis.reaktor.native.ReaktorInterop_value
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned

internal actual fun mobileKernel(dispatch: HostDispatch): InteropKernel =
    AppleKernel(dispatch).withBundle(TypeScriptBundle.source)

private fun invokeHost(
    context: COpaquePointer?,
    module: CPointer<ByteVar>?,
    operation: CPointer<ByteVar>?,
    request: CPointer<ByteVar>?,
): CPointer<ReaktorInteropResult>? = try {
    val dispatch = requireNotNull(context).asStableRef<HostDispatch>().get()
    val result = dispatch.invoke(
        requireNotNull(module).toKString(),
        requireNotNull(operation).toKString(),
        requireNotNull(request).toKString(),
    )
    ReaktorInterop_success(result)
} catch (failure: Throwable) {
    ReaktorInterop_failure(failure.message ?: "Kotlin host operation failed")
}

private fun consume(result: CPointer<ReaktorInteropResult>?): String {
    val owned = requireNotNull(result) { "Native runtime returned no result" }
    try {
        ReaktorInterop_error(owned)?.toKString()?.let { throw IllegalStateException(it) }
        return requireNotNull(ReaktorInterop_value(owned)).toKString()
    } finally {
        ReaktorInterop_release(owned)
    }
}

internal class AppleKernel(dispatch: HostDispatch) : InteropKernel {
    private val host = StableRef.create(dispatch)
    private var handle = ReaktorInterop_create(staticCFunction(::invokeHost), host.asCPointer()).also {
        if (it == null) {
            host.dispose()
            error("Unable to create native interop runtime")
        }
    }

    private fun liveHandle() = checkNotNull(handle) { "Interop runtime is closed" }

    override fun callNative(module: String, operation: String, request: String) =
        consume(ReaktorInterop_native(liveHandle(), module, operation, request))

    override fun callTypeScript(module: String, operation: String, request: String) =
        consume(ReaktorInterop_typescript(liveHandle(), module, operation, request))

    override fun evaluate(source: String, sourceName: String) {
        consume(ReaktorInterop_evaluate(liveHandle(), source, sourceName))
    }

    override fun evaluateBytes(bytes: ByteArray, sourceName: String) {
        if (bytes.isEmpty()) {
            consume(ReaktorInterop_evaluateBytes(liveHandle(), null, 0uL, sourceName))
            return
        }
        bytes.usePinned { pinned ->
            consume(
                ReaktorInterop_evaluateBytes(
                    liveHandle(),
                    pinned.addressOf(0).reinterpret(),
                    bytes.size.toULong(),
                    sourceName,
                ),
            )
        }
    }

    override fun evaluateFile(filePath: String, sourceName: String) {
        consume(ReaktorInterop_evaluateFile(liveHandle(), filePath, sourceName))
    }

    override fun rffiHandle(): Long = ReaktorInterop_rffiHandle(liveHandle()).toLong()

    override fun attachRffiRuntime(handle: Long) {
        consume(ReaktorInterop_attachRffi(liveHandle(), handle.toULong()))
    }

    override fun heapStats(): InteropHeapStats = memScoped {
        val raw = alloc<ReaktorInteropHeapStats>()
        if (ReaktorInterop_heapStats(liveHandle(), raw.ptr) == 0) return InteropHeapStats()
        InteropHeapStats(
            allocatedBytes = raw.allocatedBytes.toLong(),
            heapSizeBytes = raw.heapSizeBytes.toLong(),
            externalBytes = raw.externalBytes.toLong(),
            totalAllocatedBytes = raw.totalAllocatedBytes.toLong(),
            vaBytes = raw.vaBytes.toLong(),
            numCollections = raw.numCollections.toLong(),
        )
    }

    override fun bytecodeVersion(): Int = ReaktorInterop_bytecodeVersion().toInt()

    override fun isHermesBytecode(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return bytes.usePinned { pinned ->
            ReaktorInterop_isHermesBytecode(pinned.addressOf(0).reinterpret(), bytes.size.toULong()) != 0
        }
    }

    override fun trimMemory(cause: String) {
        consume(ReaktorInterop_trimMemory(liveHandle(), cause))
    }

    override fun close() {
        val current = handle ?: return
        consume(ReaktorInterop_close(current))
        handle = null
        host.dispose()
    }
}
