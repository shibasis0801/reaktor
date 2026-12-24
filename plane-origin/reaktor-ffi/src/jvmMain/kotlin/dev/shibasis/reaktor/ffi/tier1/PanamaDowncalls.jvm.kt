package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.invoke.MethodHandle
import java.nio.ByteOrder

/** Non-critical handles for the regular ABI and a guarded leaf entry point. */
internal class PanamaDowncalls(private val lookup: SymbolLookup) {
    private val linker = Linker.nativeLinker()
    private val callSignature =
        FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT)
    private val runtimeSignature = FunctionDescriptor.of(JAVA_INT, JAVA_LONG)

    init {
        check(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN)
        val identity = standard("rffi_abi_identity", FunctionDescriptor.of(JAVA_INT, JAVA_INT))
        NativeAbi.verify(ADDRESS.byteSize().toInt()) { word -> identity.invokeExact(word) as Int }
    }

    val create = standard("rffi_runtime_create", FunctionDescriptor.of(JAVA_LONG))
    val close = standard("rffi_runtime_close", runtimeSignature)
    val call = standard("rffi_call_sync_len", callSignature)
    val callGrow = standard(
        "rffi_call_sync_grow",
        FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS),
    )
    val reserve = standard("rffi_out_buf_reserve", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
    val freeBuf = standard("rffi_free_buf", FunctionDescriptor.ofVoid(ADDRESS))
    val leaf = linker.downcallHandle(
        lookup.find("rffi_call_leaf_sync_len").orElseThrow(), callSignature, Linker.Option.critical(true),
    )
    val opFlags = standard("rffi_op_flags", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT))
    val batch = standard(
        "rffi_batch_call",
        FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT),
    )
    val register = standard(
        "rffi_register_handler",
        FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS),
    )
    val registerBuiltins = initializer("rffi_register_builtin_ops")
    val verify = standard("rffi_verify_struct_block", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT))
    val shmCreate = standard("rffi_shm_create", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT))
    val shmAnonymous = standard(
        "rffi_shm_create_fd", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
    )
    val shmAttach = standard("rffi_shm_attach_fd_verified", FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS))
    val shmBase = standard("rffi_shm_base_ptr", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS))
    val shmClose = standard("rffi_shm_close", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT))
    val shmServe = standard(
        "rffi_shm_serve_once",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT),
    )
    val shmWait = standard("rffi_shm_wait_doorbell", FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT))
    val shmWake = standard("rffi_shm_wake_doorbell", FunctionDescriptor.ofVoid(ADDRESS))
    val netStart = standard("rffi_net_server_start", FunctionDescriptor.of(ADDRESS, JAVA_SHORT, JAVA_LONG, ADDRESS))
    val netStartAuthenticated = lookup.find("rffi_net_server_start_authenticated").orElse(null)?.let {
        linker.downcallHandle(it, FunctionDescriptor.of(ADDRESS, JAVA_SHORT, JAVA_LONG, ADDRESS, ADDRESS, JAVA_INT))
    }
    val netStop = standard("rffi_net_server_stop", FunctionDescriptor.of(JAVA_INT, ADDRESS))

    fun initializer(name: String): MethodHandle = standard(name, runtimeSignature)

    fun symbol(name: String) = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing RFFI symbol $name") }

    private fun standard(name: String, descriptor: FunctionDescriptor): MethodHandle {
        return linker.downcallHandle(symbol(name), descriptor)
    }
}

internal enum class DowncallMode { STANDARD, LEAF }

internal object DowncallPolicy {
    private val upcallDepth = ThreadLocal<Int>()

    fun select(flags: Int): DowncallMode =
        if (inUpcall() || flags != RffiProtocol.RFFI_OP_LEAF) DowncallMode.STANDARD else DowncallMode.LEAF

    fun inUpcall(): Boolean = upcallDepth.get() != null

    fun <T> fromUpcall(invoke: () -> T): T {
        val previous = upcallDepth.get()
        upcallDepth.set((previous ?: 0) + 1)
        try {
            return invoke()
        } finally {
            if (previous == null) upcallDepth.remove() else upcallDepth.set(previous)
        }
    }
}
