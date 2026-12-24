package dev.shibasis.reaktor.ffi.tier1

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier3.NativeNetHello
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Service
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.file.Path
import java.security.PublicKey
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

/** Same-process FFM bridge. The native dispatch table authorizes critical leaf calls. */
class PanamaFfiRuntime private constructor(
    private val arena: Arena,
    private val library: SignedLibrary,
    val runtimeHandle: Long,
    private val downcalls: PanamaDowncalls,
) : NativeFfiRuntime, AutoCloseable {
    private val pinnedUpcalls = CopyOnWriteArrayList<PanamaUpcall>()
    private val lifetime = ReentrantReadWriteLock(true)
    private val channels = Collections.synchronizedMap(IdentityHashMap<MemorySegment, Boolean>())
    private val servers = Collections.synchronizedMap(IdentityHashMap<MemorySegment, Boolean>())

    @Volatile
    private var retiring = false

    private inline fun <T> active(block: () -> T): T {
        check(!retiring) { "Runtime is retiring" }
        return lifetime.read {
            check(!retiring) { "Runtime is retiring" }
            block()
        }
    }

    private inline fun exclusive(block: () -> Unit) {
        check(!DowncallPolicy.inUpcall() && lifetime.readHoldCount == 0) { "Cannot retire during a callback" }
        val lock = lifetime.writeLock()
        check(lock.tryLock(250, TimeUnit.MILLISECONDS)) { "RFFI calls still active, retry retirement" }
        try {
            block()
        } finally {
            lock.unlock()
        }
    }

    private fun checkedResult(result: Int, capacity: Int): Int =
        if (result > capacity || result == Int.MIN_VALUE) -RffiProtocol.ERR_CONTRACT_DRIFT else result

    override fun callSyncLen(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
    ): Int {
        require(reqOff >= 0 && reqLen >= 0 && reqOff <= reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(respOff >= 0 && respCap >= 0 && respOff <= respDst.size - respCap) {
            "Invalid response slice: off=$respOff cap=$respCap size=${respDst.size}"
        }
        val request = MemorySegment.ofArray(reqBytes).asSlice(reqOff.toLong(), reqLen.toLong())
        val response = MemorySegment.ofArray(respDst).asSlice(respOff.toLong(), respCap.toLong())
        return callSyncCriticalSegment(opId, request, reqLen, response, respCap)
    }

    override fun callSyncAlloc(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        initialCap: Int,
        maxCap: Int,
        operationId: String,
    ): ByteArray = active {
        require(reqOff >= 0 && reqLen >= 0 && reqOff <= reqBytes.size - reqLen) {
            "Invalid request slice: off=$reqOff len=$reqLen size=${reqBytes.size}"
        }
        require(maxCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && reqLen <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(initialCap in 0..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        val request = MemorySegment.ofArray(reqBytes).asSlice(reqOff.toLong(), reqLen.toLong())
        GrowArena(downcalls, runtimeHandle, operationId, maxCap).call(opId, request, minOf(initialCap, maxCap))
    }

    internal fun <T> withShm(block: (PanamaDowncalls) -> T): T = active { block(downcalls) }

    /** Uses the guarded leaf ABI for a declared leaf and the ordinary ABI for other operations. */
    fun callSyncCriticalSegment(
        opId: Int,
        reqSeg: MemorySegment,
        reqLen: Int,
        respSeg: MemorySegment,
        respCap: Int,
    ): Int = active {
        checkSlices(reqSeg, reqLen, respSeg, respCap)
        val leaf = downcalls.leaf
        if (reqLen <= NativeAbi.MAX_LEAF_BYTES && respCap <= NativeAbi.MAX_LEAF_BYTES && mode(opId) == DowncallMode.LEAF) {
            val result = leaf.invokeExact(runtimeHandle, opId, reqSeg, reqLen, respSeg, respCap) as Int
            if (result != Int.MIN_VALUE) return@active checkedResult(result, respCap)
        }
        checkedResult(callStandard(opId, reqSeg, reqLen, respSeg, respCap), respCap)
    }

    internal fun mode(opId: Int): DowncallMode = active {
        if (opId !in 10..14 || DowncallPolicy.inUpcall()) return@active DowncallMode.STANDARD
        DowncallPolicy.select(downcalls.opFlags.invokeExact(runtimeHandle, opId) as Int)
    }

    /** Uses the ordinary FFM ABI, staging heap segments in native memory. */
    fun callSyncStandardSegment(
        opId: Int,
        reqSeg: MemorySegment,
        reqLen: Int,
        respSeg: MemorySegment,
        respCap: Int,
    ): Int = active {
        checkSlices(reqSeg, reqLen, respSeg, respCap)
        checkedResult(callStandard(opId, reqSeg, reqLen, respSeg, respCap), respCap)
    }

    private fun callStandard(
        opId: Int,
        request: MemorySegment,
        length: Int,
        response: MemorySegment,
        capacity: Int,
    ): Int {
        if (request.isNative && response.isNative) {
            return downcalls.call.invokeExact(runtimeHandle, opId, request, length, response, capacity) as Int
        }
        return Arena.ofConfined().use { staging ->
            val source = staging.stage(request, length.toLong())
            val destination = staging.stage(response, capacity.toLong(), copy = false)
            val result = downcalls.call.invokeExact(runtimeHandle, opId, source, length, destination, capacity) as Int
            if (!response.isNative && result in 1..capacity) {
                MemorySegment.copy(destination, 0L, response, 0L, result.toLong())
            }
            result
        }
    }

    private fun checkSlices(request: MemorySegment, length: Int, response: MemorySegment, capacity: Int) {
        require(!response.isReadOnly && length <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && capacity <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(length.toLong() in 0L..request.byteSize()) { "Request length exceeds segment" }
        require(capacity.toLong() in 0L..response.byteSize()) { "Response capacity exceeds segment" }
    }

    /** Dispatches arbitrary mixed batches through one ordinary FFM transition. */
    fun batchCallCritical(
        itemsSeg: MemorySegment,
        count: Int,
        reqSlab: MemorySegment,
        reqSlabLen: Int,
        respSlab: MemorySegment,
        respSlabCap: Int,
    ): Int = active {
        val itemBytes = count.toLong() * BATCH_ITEM_BYTES
        require(!itemsSeg.isReadOnly && itemBytes <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES && itemBytes in 0L..itemsSeg.byteSize()) { "Batch count exceeds items segment" }
        checkSlices(reqSlab, reqSlabLen, respSlab, respSlabCap)
        if (itemsSeg.isNative && reqSlab.isNative && respSlab.isNative) {
            return@active downcalls.batch.invokeExact(
                runtimeHandle, itemsSeg, count, reqSlab, reqSlabLen, respSlab, respSlabCap,
            ) as Int
        }
        Arena.ofConfined().use { staging ->
            val items = staging.stage(itemsSeg, itemBytes)
            val request = staging.stage(reqSlab, reqSlabLen.toLong())
            val response = staging.stage(respSlab, respSlabCap.toLong())
            val result = downcalls.batch.invokeExact(
                runtimeHandle, items, count, request, reqSlabLen, response, respSlabCap,
            ) as Int
            if (!itemsSeg.isNative) MemorySegment.copy(items, 0L, itemsSeg, 0L, itemBytes)
            if (!respSlab.isNative) MemorySegment.copy(response, 0L, respSlab, 0L, respSlabCap.toLong())
            result
        }
    }

    fun verifyStructBlock(seg: MemorySegment, len: Int): Int = active {
        require(len <= RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        require(len.toLong() in 0L..seg.byteSize()) { "Struct length exceeds segment" }
        if (seg.isNative) return@active downcalls.verify.invokeExact(seg, len) as Int
        Arena.ofConfined().use { staging ->
            val source = staging.stage(seg, len.toLong())
            downcalls.verify.invokeExact(source, len) as Int
        }
    }

    fun registerBuiltinOps(): Int = active { downcalls.registerBuiltins.invokeExact(runtimeHandle) as Int }

    fun invokeNativeInit(symbolName: String): Int = active {
        downcalls.initializer(symbolName).invokeExact(runtimeHandle) as Int
    }

    /** Resolve a companion entry point from the same verified image and pin it through the call. */
    fun <T> withNativeSymbol(name: String, invoke: (MemorySegment) -> T): T = active {
        invoke(downcalls.symbol(name))
    }

    /** Registers a managed callback on the ordinary native dispatch path. */
    fun registerUpcall(opId: Int, handler: (reqBytes: ByteArray) -> ByteArray): Int = active {
        val bridge = PanamaUpcall(handler, downcalls.reserve)
        val stub = Linker.nativeLinker().upcallStub(bridge.target(), PanamaUpcall.descriptor, arena)
        pinnedUpcalls.add(bridge)
        val status = downcalls.register.invokeExact(runtimeHandle, opId, stub, MemorySegment.NULL) as Int
        if (status != RffiProtocol.OK) pinnedUpcalls.remove(bridge)
        status
    }

    /**
     * Registers all answered binary [Call] operations of a Kotlin [Service] as Tier-1 C11 upcalls on this runtime.
     */
    @Suppress("UNCHECKED_CAST")
    fun registerService(service: Service) {
        for (name in service.answers) {
            val call = service.operation(name) as? Call<Any?, Any?>
            val reqCodec = call?.requestBinary
            val respCodec = call?.responseBinary
            if (call == null || reqCodec == null || respCodec == null) continue
            val rc = registerUpcall(call.opId.toInt()) { reqBytes ->
                val decoded = reqCodec.decode(reqBytes, 0, reqBytes.size)
                val answered = if (call.isFastHandler) {
                    call.callSync(decoded)
                } else {
                    kotlinx.coroutines.runBlocking { call(decoded) }
                }
                respCodec.encode(answered)
            }
            check(rc == RffiProtocol.OK) { "Failed to register upcall for ${call.id}: rffi status=$rc" }
        }
    }

    /** Starts a C++23 Tier-2 SHM channel backed by this runtime (for JVM <-> C++23 cross-layer tests). */
    fun createNativeShm(name: String, ringEntriesPow2: Int = 256, arenaBytes: Int = 4 * 1024 * 1024): MemorySegment = active {
        require(name.isNotBlank() && '\u0000' !in name)
        require(ringEntriesPow2 in 16..65536 && ringEntriesPow2.countOneBits() == 1)
        require(arenaBytes in 65536..RffiProtocol.MAX_FRAME_PAYLOAD_BYTES)
        Arena.ofConfined().use { local ->
            val channel = downcalls.shmCreate.invokeExact(local.allocateFrom(name), ringEntriesPow2, arenaBytes) as MemorySegment
            check(channel != MemorySegment.NULL) { "Could not create shared memory channel" }
            channels[channel] = true
            channel
        }
    }

    fun serveNativeShmOnce(shmChannel: MemorySegment, spinIters: Int = 1024, timeoutUs: Int = 5000): Int = active {
        require(spinIters >= 0 && timeoutUs >= 0)
        check(channels.containsKey(shmChannel)) { "Unknown or closed shared memory channel" }
        downcalls.shmServe.invokeExact(shmChannel, runtimeHandle, spinIters, timeoutUs) as Int
    }

    fun closeNativeShm(shmChannel: MemorySegment, unlink: Boolean = true) = exclusive {
        releaseChannel(shmChannel, unlink)
    }

    private fun releaseChannel(channel: MemorySegment, unlink: Boolean) {
        if (!channels.containsKey(channel)) return
        downcalls.shmClose.invokeExact(channel, if (unlink) 1 else 0)
        channels.remove(channel)
    }

    fun waitShmDoorbell(segment: MemorySegment, observed: Int, timeoutUs: Int) = active {
        require(segment.isNative && segment.byteSize() >= 4 && segment.address() % 4 == 0L)
        require(timeoutUs in 1..2000)
        downcalls.shmWait.invokeExact(segment, observed, timeoutUs)
        Unit
    }

    fun wakeShmDoorbell(doorbellSegment: MemorySegment) = active {
        require(doorbellSegment.isNative && !doorbellSegment.isReadOnly && doorbellSegment.byteSize() >= 4)
        require(doorbellSegment.address() % 4 == 0L)
        downcalls.shmWake.invokeExact(doorbellSegment)
        Unit
    }

    fun startNativeNetServer(port: Int = 0, authenticationKey: ByteArray? = null): Pair<MemorySegment, Int> = active {
        Arena.ofConfined().use { local ->
            require(port in 0..65535)
            val outPort = local.allocate(ValueLayout.JAVA_SHORT)
            val server = if (authenticationKey == null) {
                downcalls.netStart.invokeExact(port.toShort(), runtimeHandle, outPort) as MemorySegment
            } else {
                startAuthenticated(port.toShort(), outPort, local, authenticationKey)
            }
            check(server != MemorySegment.NULL) { "Could not start the native RFFI TCP server" }
            servers[server] = true
            server to (outPort.get(ValueLayout.JAVA_SHORT, 0).toInt() and 0xffff)
        }
    }

    private fun startAuthenticated(port: Short, outPort: MemorySegment, local: Arena, key: ByteArray): MemorySegment {
        require(key.size == NativeNetHello.KEY_BYTES)
        val start = checkNotNull(downcalls.netStartAuthenticated) { "Native RFFI authentication support is required" }
        val secret = local.allocate(key.size.toLong())
        secret.copyFrom(MemorySegment.ofArray(key))
        return try {
            start.invokeExact(port, runtimeHandle, outPort, secret, key.size) as MemorySegment
        } finally {
            secret.fill(0)
        }
    }

    /** If the server times out while draining a callback, retry with the same handle. */
    fun stopNativeNetServer(serverSeg: MemorySegment) = exclusive { stopServer(serverSeg) }

    private fun stopServer(server: MemorySegment) {
        if (!servers.containsKey(server)) return
        val status = downcalls.netStop.invokeExact(server) as Int
        check(status == RffiProtocol.OK) { "Native RFFI TCP stop failed with status $status" }
        servers.remove(server)
    }

    override fun close() {
        check(!DowncallPolicy.inUpcall() && lifetime.readHoldCount == 0) { "Cannot close during a callback" }
        retiring = true
        exclusive {
            if (arena.scope().isAlive) {
                // A timeout leaves the remaining resources pinned. A subsequent close resumes draining.
                servers.keys.toList().forEach(::stopServer)
                channels.keys.toList().forEach { releaseChannel(it, true) }
                val status = downcalls.close.invokeExact(runtimeHandle) as Int
                check(status == RffiProtocol.OK || status == RffiProtocol.ERR_CLOSED) { "RFFI close failed with status $status" }
                arena.close()
                pinnedUpcalls.clear()
            }
            library.close()
        }
    }

    companion object {
        private const val BATCH_ITEM_BYTES = 24L

        /** Reads a detached binary .sig with the trusted base64 X.509 key from reaktor.ffi.ed25519. */
        fun load(libraryPath: Path, registerBuiltins: Boolean = true): PanamaFfiRuntime =
            open(SignedLibrary.configured(libraryPath), registerBuiltins)

        fun loadSigned(
            libraryPath: Path,
            trustedKey: PublicKey,
            signature: ByteArray,
            registerBuiltins: Boolean = true,
        ): PanamaFfiRuntime = open(SignedLibrary.verify(libraryPath, trustedKey, signature), registerBuiltins)

        private fun open(library: SignedLibrary, registerBuiltins: Boolean): PanamaFfiRuntime {
            val arena = Arena.ofShared()
            val runtime = runCatching {
                val downcalls = PanamaDowncalls(SymbolLookup.libraryLookup(library.path, arena))
                val handle = downcalls.create.invokeExact() as Long
                check(handle != 0L) { "rffi_runtime_create returned 0" }
                PanamaFfiRuntime(arena, library, handle, downcalls)
            }.onFailure { failure ->
                runCatching(arena::close).exceptionOrNull()?.let(failure::addSuppressed)
                runCatching(library::close).exceptionOrNull()?.let(failure::addSuppressed)
            }.getOrThrow()
            if (!registerBuiltins) return runtime
            return runCatching {
                check(runtime.registerBuiltinOps() == RffiProtocol.OK) { "RFFI built-in registration failed" }
                runtime
            }.onFailure { failure ->
                runCatching(runtime::close).exceptionOrNull()?.let(failure::addSuppressed)
            }.getOrThrow()
        }
    }
}

private fun Arena.stage(segment: MemorySegment, length: Long, copy: Boolean = true): MemorySegment {
    if (segment.isNative) return segment
    if (length == 0L) return MemorySegment.NULL
    val native = allocate(length)
    if (copy) MemorySegment.copy(segment, 0L, native, 0L, length)
    return native
}
