package dev.shibasis.reaktor.security

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.await
import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import kotlin.js.Promise

/**
 * Holds the instantiated Emscripten WebAssembly `rsec_web` module for browser and Node JS targets.
 * Call [loadFromUrl] during browser boot (or [install] directly in tests) before creating security engines.
 */
object WebSecurityRuntime {
    private var module: dynamic = null
    private var loading: CompletableDeferred<Boolean>? = null

    val ready: Boolean get() = module != null

    fun install(instance: dynamic) {
        require(instance != null && instance != undefined) { "WASM security module is null" }
        val abi = instance._rsec_abi_version().unsafeCast<Int>()
        check(abi == 2) { "Unsupported WASM security ABI version: $abi" }
        module = instance
    }

    fun resetForTests() {
        module = null
        loading = null
    }

    internal fun requireModule(): dynamic =
        module ?: throw UnsupportedOperationException("The WebAssembly security engine is not initialized")

    suspend fun loadFromUrl(
        moduleUrl: String = "/security/rsec_web.mjs",
        wasmUrl: String = "/security/rsec_web.wasm",
    ): Boolean {
        if (module != null) return true
        loading?.let { return it.await() }
        val deferred = CompletableDeferred<Boolean>()
        loading = deferred
        return try {
            val imported: dynamic = js("import(/* @vite-ignore */ moduleUrl)").unsafeCast<Promise<dynamic>>().await()
            val createRsec = imported.default
            val options = js("({})")
            options.locateFile = { path: String ->
                if (path.endsWith(".wasm")) wasmUrl else path
            }
            val instance = (createRsec(options) as Promise<dynamic>).await()
            install(instance)
            deferred.complete(true)
            true
        } catch (error: Throwable) {
            loading = null
            deferred.complete(false)
            false
        }
    }
}

private const val MAX_RSEC_BUFFER = 64 * 1024 * 1024 + 65536
private const val SIZEOF_PTR = 4
private const val SIZEOF_U64 = 8
private const val SIZEOF_BUFFER = 8
private const val SIZEOF_AUTH_KEY = 16
private const val SIZEOF_POLICY = 24
private const val SIZEOF_COMMIT = 32
private const val SIZEOF_SEALED = 24
private const val SIZEOF_ATTACHMENT = 24
private const val SIZEOF_OPENED = 28

internal class WasmSecurityEngine private constructor(
    private val rsec: dynamic,
    private var handle: Int,
) : SecurityEngine {
    private fun engine(): Int {
        check(handle != 0) { "Security engine is closed" }
        return handle
    }

    override fun close() {
        if (handle != 0) {
            rsec._rsec_engine_destroy(handle)
            handle = 0
        }
    }

    override fun snapshot(): ByteArray = outBuffer(rsec) { outPtr ->
        rsec._rsec_engine_snapshot(engine(), outPtr).unsafeCast<Int>()
    }

    override fun exportKeyRing(): ByteArray = outBuffer(rsec) { outPtr ->
        rsec._rsec_engine_key_ring(engine(), outPtr).unsafeCast<Int>()
    }

    override fun publicKey(): ByteArray = outBuffer(rsec) { outPtr ->
        rsec._rsec_device_public_key(engine(), outPtr).unsafeCast<Int>()
    }

    override fun proveDevice(user: String, device: String): ByteArray =
        withBytes(rsec, user.encodeToByteArray()) { uPtr, uLen ->
            withBytes(rsec, device.encodeToByteArray()) { dPtr, dLen ->
                outBuffer(rsec) { outPtr ->
                    rsec._rsec_device_proof(engine(), uPtr, uLen, dPtr, dLen, outPtr).unsafeCast<Int>()
                }
            }
        }

    override fun keyPackage(): ByteArray = outBuffer(rsec) { outPtr ->
        rsec._rsec_generate_key_package(engine(), outPtr).unsafeCast<Int>()
    }

    override fun lastResortKeyPackage(): ByteArray = outBuffer(rsec) { outPtr ->
        rsec._rsec_last_resort_key_package(engine(), outPtr).unsafeCast<Int>()
    }

    override fun installCredential(credential: ByteArray) =
        withBytes(rsec, credential) { ptr, len ->
            checkStatus(rsec, rsec._rsec_install_credential(engine(), ptr, len).unsafeCast<Int>())
        }

    override fun setMembers(id: String, users: Set<String>) =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBufferArray(rsec, users.map(String::encodeToByteArray), 4096) { arrPtr, count ->
                checkStatus(rsec, rsec._rsec_set_members(engine(), idPtr, idLen, arrPtr, count).unsafeCast<Int>())
            }
        }

    override fun roster(id: String): List<ByteArray> =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            val countPtr = allocZero(rsec, SIZEOF_PTR)
            try {
                checkStatus(rsec, rsec._rsec_roster_count(engine(), idPtr, idLen, countPtr).unsafeCast<Int>())
                val count = readU32(rsec, countPtr)
                check(count in 0..4096)
                List(count) { index ->
                    outBuffer(rsec) { outPtr ->
                        rsec._rsec_roster_credential(engine(), idPtr, idLen, index, outPtr).unsafeCast<Int>()
                    }
                }
            } finally {
                freeZero(rsec, countPtr, SIZEOF_PTR)
            }
        }

    override fun pending(id: String): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            outCommit(rsec) { outPtr ->
                rsec._rsec_pending_commit(engine(), idPtr, idLen, outPtr).unsafeCast<Int>()
            }
        }

    override fun prepareCreate(id: String, packages: List<ByteArray>): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBufferArray(rsec, packages, 4095) { arrPtr, count ->
                outCommit(rsec) { outPtr ->
                    rsec._rsec_prepare_create(engine(), idPtr, idLen, arrPtr, count, outPtr).unsafeCast<Int>()
                }
            }
        }

    override fun prepareAdd(id: String, packages: List<ByteArray>): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBufferArray(rsec, packages, 4095) { arrPtr, count ->
                outCommit(rsec) { outPtr ->
                    rsec._rsec_prepare_add(engine(), idPtr, idLen, arrPtr, count, outPtr).unsafeCast<Int>()
                }
            }
        }

    override fun prepareRemove(id: String, index: Int): EngineCommit {
        require(index >= 0)
        return withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            outCommit(rsec) { outPtr ->
                rsec._rsec_prepare_remove(engine(), idPtr, idLen, index, outPtr).unsafeCast<Int>()
            }
        }
    }

    override fun prepareMembership(id: String, packages: List<ByteArray>, removals: List<Int>): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBufferArray(rsec, packages, 4095) { arrPtr, count ->
                val encodedRemovals = encodeRosterIndices(removals)
                withBytes(rsec, encodedRemovals) { remPtr, remLen ->
                    outCommit(rsec) { outPtr ->
                        rsec._rsec_prepare_membership(engine(), idPtr, idLen, arrPtr, count, remPtr, remLen, outPtr).unsafeCast<Int>()
                    }
                }
            }
        }

    override fun prepareRotate(id: String): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            outCommit(rsec) { outPtr ->
                rsec._rsec_prepare_rotate(engine(), idPtr, idLen, outPtr).unsafeCast<Int>()
            }
        }

    override fun prepareExternalJoin(id: String, info: ByteArray): EngineCommit =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBytes(rsec, info) { infoPtr, infoLen ->
                outCommit(rsec) { outPtr ->
                    rsec._rsec_prepare_external_join(engine(), idPtr, idLen, infoPtr, infoLen, outPtr).unsafeCast<Int>()
                }
            }
        }

    override fun accept(id: String, commit: ByteArray): Long =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBytes(rsec, commit) { cPtr, cLen ->
                val epochPtr = allocZero(rsec, SIZEOF_U64)
                try {
                    checkStatus(rsec, rsec._rsec_accept_pending(engine(), idPtr, idLen, cPtr, cLen, epochPtr).unsafeCast<Int>())
                    readU64(rsec, epochPtr).also { check(it >= 0) }
                } finally {
                    freeZero(rsec, epochPtr, SIZEOF_U64)
                }
            }
        }

    override fun discard(id: String) =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            checkStatus(rsec, rsec._rsec_discard_pending(engine(), idPtr, idLen).unsafeCast<Int>())
        }

    override fun forgetGroup(id: String) =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            checkStatus(rsec, rsec._rsec_forget_group(engine(), idPtr, idLen).unsafeCast<Int>())
        }

    override fun epoch(id: String): Long =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            val epochPtr = allocZero(rsec, SIZEOF_U64)
            try {
                checkStatus(rsec, rsec._rsec_epoch(engine(), idPtr, idLen, epochPtr).unsafeCast<Int>())
                readU64(rsec, epochPtr).also { check(it >= 0) }
            } finally {
                freeZero(rsec, epochPtr, SIZEOF_U64)
            }
        }

    override fun join(id: String, welcome: ByteArray) =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBytes(rsec, welcome) { wPtr, wLen ->
                checkStatus(rsec, rsec._rsec_join_group(engine(), idPtr, idLen, wPtr, wLen).unsafeCast<Int>())
            }
        }

    override fun process(id: String, commit: ByteArray): Boolean =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBytes(rsec, commit) { cPtr, cLen ->
                val advPtr = allocZero(rsec, 4)
                try {
                    checkStatus(rsec, rsec._rsec_process_handshake(engine(), idPtr, idLen, cPtr, cLen, advPtr).unsafeCast<Int>())
                    heapU8(rsec)[advPtr].toInt() != 0
                } finally {
                    freeZero(rsec, advPtr, 4)
                }
            }
        }

    override fun seal(
        id: String,
        envelope: ByteArray,
        plaintext: ByteArray,
        circleGame: Boolean,
        anonymous: Boolean,
    ): EngineSealed =
        withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
            withBytes(rsec, envelope) { envPtr, envLen ->
                withBytes(rsec, plaintext) { ptPtr, ptLen ->
                    val outPtr = allocZero(rsec, SIZEOF_SEALED)
                    try {
                        checkStatus(
                            rsec,
                            rsec._rsec_seal_content(
                                engine(), idPtr, idLen, envPtr, envLen, ptPtr, ptLen,
                                if (circleGame) 1 else 0, if (anonymous) 1 else 0, outPtr,
                            ).unsafeCast<Int>(),
                        )
                        EngineSealed(
                            readBufferField(rsec, outPtr),
                            readBufferField(rsec, outPtr + 8),
                            readBufferField(rsec, outPtr + 16),
                        )
                    } finally {
                        rsec._rsec_buffer_free_ptr(outPtr)
                        rsec._rsec_buffer_free_ptr(outPtr + 8)
                        rsec._rsec_buffer_free_ptr(outPtr + 16)
                        freeZero(rsec, outPtr, SIZEOF_SEALED)
                    }
                }
            }
        }

    override fun open(
        id: String,
        envelope: ByteArray,
        sealed: EngineSealed,
        circleGame: Boolean,
    ): EngineOpened = openContent(rsec, id, envelope, sealed) { idPtr, idLen, envPtr, envLen, sealedPtr, outPtr ->
        rsec._rsec_open_content(engine(), idPtr, idLen, envPtr, envLen, sealedPtr, if (circleGame) 1 else 0, outPtr).unsafeCast<Int>()
    }

    internal class KeyRing(
        private val rsec: dynamic,
        private var handle: Int,
    ) : EngineKeyRing {
        override fun close() {
            if (handle != 0) {
                rsec._rsec_key_ring_destroy(handle)
                handle = 0
            }
        }

        override fun open(
            id: String,
            envelope: ByteArray,
            sealed: EngineSealed,
            circleGame: Boolean,
        ): EngineOpened {
            check(handle != 0) { "Key ring is closed" }
            return openContent(rsec, id, envelope, sealed) { idPtr, idLen, envPtr, envLen, sealedPtr, outPtr ->
                rsec._rsec_key_ring_open(handle, idPtr, idLen, envPtr, envLen, sealedPtr, if (circleGame) 1 else 0, outPtr).unsafeCast<Int>()
            }
        }
    }

    companion object {
        fun create(policy: EnginePolicy, suite: MlsCipherSuiteId): WasmSecurityEngine {
            val rsec = WebSecurityRuntime.requireModule()
            return withPolicy(rsec, policy) { policyPtr ->
                val outPtr = allocZero(rsec, SIZEOF_PTR)
                try {
                    checkStatus(rsec, rsec._rsec_engine_create_verified(policyPtr, suite.code, outPtr).unsafeCast<Int>())
                    val handle = readU32(rsec, outPtr)
                    check(handle != 0) { "WASM engine create returned null handle" }
                    WasmSecurityEngine(rsec, handle)
                } finally {
                    freeZero(rsec, outPtr, SIZEOF_PTR)
                }
            }
        }

        fun restore(snapshot: ByteArray, policy: EnginePolicy): WasmSecurityEngine {
            val rsec = WebSecurityRuntime.requireModule()
            return withPolicy(rsec, policy) { policyPtr ->
                withBytes(rsec, snapshot) { snapPtr, snapLen ->
                    val outPtr = allocZero(rsec, SIZEOF_PTR)
                    try {
                        checkStatus(rsec, rsec._rsec_engine_restore_verified(policyPtr, snapPtr, snapLen, outPtr).unsafeCast<Int>())
                        val handle = readU32(rsec, outPtr)
                        check(handle != 0) { "WASM engine restore returned null handle" }
                        WasmSecurityEngine(rsec, handle)
                    } finally {
                        freeZero(rsec, outPtr, SIZEOF_PTR)
                    }
                }
            }
        }

        fun keyRing(encoded: ByteArray, policy: EnginePolicy): EngineKeyRing {
            val rsec = WebSecurityRuntime.requireModule()
            return withPolicy(rsec, policy) { policyPtr ->
                withBytes(rsec, encoded) { encPtr, encLen ->
                    val outPtr = allocZero(rsec, SIZEOF_PTR)
                    try {
                        checkStatus(rsec, rsec._rsec_key_ring_create(policyPtr, encPtr, encLen, outPtr).unsafeCast<Int>())
                        val handle = readU32(rsec, outPtr)
                        check(handle != 0) { "WASM key ring create returned null handle" }
                        KeyRing(rsec, handle)
                    } finally {
                        freeZero(rsec, outPtr, SIZEOF_PTR)
                    }
                }
            }
        }

        fun sealAttachment(plaintext: ByteArray): SealedAttachment {
            val rsec = WebSecurityRuntime.requireModule()
            return withBytes(rsec, plaintext) { ptPtr, ptLen ->
                val outPtr = allocZero(rsec, SIZEOF_ATTACHMENT)
                try {
                    checkStatus(rsec, rsec._rsec_attachment_seal_file(ptPtr, ptLen, outPtr).unsafeCast<Int>())
                    SealedAttachment(
                        readBufferField(rsec, outPtr),
                        readBufferField(rsec, outPtr + 8),
                        readBufferField(rsec, outPtr + 16),
                    )
                } finally {
                    rsec._rsec_buffer_free_ptr(outPtr)
                    rsec._rsec_buffer_free_ptr(outPtr + 8)
                    rsec._rsec_buffer_free_ptr(outPtr + 16)
                    freeZero(rsec, outPtr, SIZEOF_ATTACHMENT)
                }
            }
        }

        fun openAttachment(key: ByteArray, digest: ByteArray, ciphertext: ByteArray): ByteArray {
            val rsec = WebSecurityRuntime.requireModule()
            return withBytes(rsec, key) { kPtr, kLen ->
                withBytes(rsec, digest) { dPtr, dLen ->
                    withBytes(rsec, ciphertext) { cPtr, cLen ->
                        outBuffer(rsec) { outPtr ->
                            rsec._rsec_attachment_open_file(kPtr, kLen, dPtr, dLen, cPtr, cLen, outPtr).unsafeCast<Int>()
                        }
                    }
                }
            }
        }

        fun storageKey(): ByteArray {
            val rsec = WebSecurityRuntime.requireModule()
            return outBuffer(rsec) { outPtr -> rsec._rsec_storage_key(outPtr).unsafeCast<Int>() }
        }

        fun sealStorage(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
            val rsec = WebSecurityRuntime.requireModule()
            return withBytes(rsec, key) { kPtr, kLen ->
                withBytes(rsec, aad) { aPtr, aLen ->
                    withBytes(rsec, plaintext) { pPtr, pLen ->
                        outBuffer(rsec) { outPtr ->
                            rsec._rsec_storage_seal(kPtr, kLen, aPtr, aLen, pPtr, pLen, outPtr).unsafeCast<Int>()
                        }
                    }
                }
            }
        }

        fun openStorage(key: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
            val rsec = WebSecurityRuntime.requireModule()
            return withBytes(rsec, key) { kPtr, kLen ->
                withBytes(rsec, aad) { aPtr, aLen ->
                    withBytes(rsec, ciphertext) { cPtr, cLen ->
                        outBuffer(rsec) { outPtr ->
                            rsec._rsec_storage_open(kPtr, kLen, aPtr, aLen, cPtr, cLen, outPtr).unsafeCast<Int>()
                        }
                    }
                }
            }
        }

        private fun heapU8(rsec: dynamic): Uint8Array = rsec.HEAPU8.unsafeCast<Uint8Array>()

        private fun dataView(rsec: dynamic): DataView {
            val heap = heapU8(rsec)
            return DataView(heap.buffer, heap.byteOffset, heap.byteLength)
        }

        private fun allocZero(rsec: dynamic, size: Int): Int {
            val n = maxOf(1, size)
            val ptr = rsec._malloc(n).unsafeCast<Int>()
            check(ptr != 0) { "WASM malloc($n) failed" }
            val heap = heapU8(rsec)
            Uint8Array(heap.buffer, heap.byteOffset + ptr, n).asDynamic().fill(0)
            return ptr
        }

        private fun freeZero(rsec: dynamic, ptr: Int, size: Int) {
            if (ptr == 0) return
            val n = maxOf(1, size)
            val heap = heapU8(rsec)
            Uint8Array(heap.buffer, heap.byteOffset + ptr, n).asDynamic().fill(0)
            rsec._free(ptr)
        }

        private fun readU32(rsec: dynamic, ptr: Int): Int =
            dataView(rsec).getUint32(ptr, true).unsafeCast<Int>()

        private fun writeU32(rsec: dynamic, ptr: Int, value: Int) {
            dataView(rsec).setUint32(ptr, value, true)
        }

        private fun readU64(rsec: dynamic, ptr: Int): Long {
            val view = dataView(rsec)
            val lo = (view.getUint32(ptr, true).unsafeCast<Double>()).toLong() and 0xFFFF_FFFFL
            val hi = (view.getUint32(ptr + 4, true).unsafeCast<Double>()).toLong() and 0xFFFF_FFFFL
            return (hi shl 32) or lo
        }

        private fun readBytes(rsec: dynamic, ptr: Int, len: Int): ByteArray {
            check(len in 0..MAX_RSEC_BUFFER) { "WASM buffer length out of range: $len" }
            if (len == 0) return ByteArray(0)
            check(ptr != 0) { "Non-empty WASM buffer has null pointer" }
            val heap = heapU8(rsec)
            val src = Int8Array(heap.buffer, heap.byteOffset + ptr, len)
            val copy = Int8Array(len)
            copy.set(src)
            return copy.unsafeCast<ByteArray>()
        }

        private fun readBufferField(rsec: dynamic, structPtr: Int): ByteArray {
            val dataPtr = readU32(rsec, structPtr)
            val len = readU32(rsec, structPtr + 4)
            return readBytes(rsec, dataPtr, len)
        }

        private fun readCString(rsec: dynamic, ptr: Int): String? {
            if (ptr == 0) return null
            val heap = heapU8(rsec)
            var len = 0
            while (len < 1024 && heap[ptr + len].toInt() != 0) len++
            if (len == 0) return null
            return readBytes(rsec, ptr, len).decodeToString()
        }

        private fun checkStatus(rsec: dynamic, status: Int) {
            if (status != 0) {
                val detail = runCatching { readCString(rsec, rsec._rsec_last_error().unsafeCast<Int>()) }.getOrNull()
                throw NativeSecurityException(status, detail)
            }
        }

        private inline fun <T> withBytes(rsec: dynamic, bytes: ByteArray, block: (ptr: Int, len: Int) -> T): T {
            val ptr = allocZero(rsec, bytes.size)
            try {
                if (bytes.isNotEmpty()) {
                    val heap = heapU8(rsec)
                    val src = bytes.unsafeCast<Int8Array>()
                    heap.set(Uint8Array(src.buffer, src.byteOffset, src.byteLength), ptr)
                }
                return block(ptr, bytes.size)
            } finally {
                freeZero(rsec, ptr, bytes.size)
            }
        }

        private inline fun outBuffer(rsec: dynamic, call: (outPtr: Int) -> Int): ByteArray {
            val outPtr = allocZero(rsec, SIZEOF_BUFFER)
            try {
                checkStatus(rsec, call(outPtr))
                return readBufferField(rsec, outPtr)
            } finally {
                rsec._rsec_buffer_free_ptr(outPtr)
                freeZero(rsec, outPtr, SIZEOF_BUFFER)
            }
        }

        private inline fun outCommit(rsec: dynamic, call: (outPtr: Int) -> Int): EngineCommit {
            val outPtr = allocZero(rsec, SIZEOF_COMMIT)
            try {
                checkStatus(rsec, call(outPtr))
                val epoch = readU64(rsec, outPtr + 24)
                check(epoch >= 0)
                return EngineCommit(
                    readBufferField(rsec, outPtr),
                    readBufferField(rsec, outPtr + 8),
                    readBufferField(rsec, outPtr + 16),
                    epoch,
                )
            } finally {
                rsec._rsec_buffer_free_ptr(outPtr)
                rsec._rsec_buffer_free_ptr(outPtr + 8)
                rsec._rsec_buffer_free_ptr(outPtr + 16)
                freeZero(rsec, outPtr, SIZEOF_COMMIT)
            }
        }

        private inline fun <T> withBufferArray(
            rsec: dynamic,
            values: List<ByteArray>,
            maximum: Int,
            block: (arrPtr: Int, count: Int) -> T,
        ): T {
            require(values.size <= maximum)
            if (values.isEmpty()) return block(0, 0)
            val arrPtr = allocZero(rsec, values.size * SIZEOF_BUFFER)
            val allocated = mutableListOf<Pair<Int, Int>>()
            try {
                values.forEachIndexed { i, bytes ->
                    val dataPtr = allocZero(rsec, bytes.size)
                    allocated += dataPtr to bytes.size
                    if (bytes.isNotEmpty()) {
                        val heap = heapU8(rsec)
                        val src = bytes.unsafeCast<Int8Array>()
                        heap.set(Uint8Array(src.buffer, src.byteOffset, src.byteLength), dataPtr)
                    }
                    writeU32(rsec, arrPtr + i * SIZEOF_BUFFER, dataPtr)
                    writeU32(rsec, arrPtr + i * SIZEOF_BUFFER + 4, bytes.size)
                }
                return block(arrPtr, values.size)
            } finally {
                allocated.forEach { (p, n) -> freeZero(rsec, p, n) }
                freeZero(rsec, arrPtr, values.size * SIZEOF_BUFFER)
            }
        }

        private fun <T> withPolicy(rsec: dynamic, policy: EnginePolicy, block: (policyPtr: Int) -> T): T {
            require(policy.authKeys.size in 1..8)
            val entries = policy.authKeys.entries.toList()
            val policyPtr = allocZero(rsec, SIZEOF_POLICY)
            var keysPtr = 0
            val allocated = mutableListOf<Pair<Int, Int>>()
            fun copyIn(bytes: ByteArray): Int {
                val ptr = allocZero(rsec, bytes.size)
                allocated += ptr to bytes.size
                if (bytes.isNotEmpty()) {
                    val heap = heapU8(rsec)
                    val src = bytes.unsafeCast<Int8Array>()
                    heap.set(Uint8Array(src.buffer, src.byteOffset, src.byteLength), ptr)
                }
                return ptr
            }
            try {
                keysPtr = allocZero(rsec, entries.size * SIZEOF_AUTH_KEY)
                val tenantBytes = policy.tenantId.encodeToByteArray()
                val appBytes = policy.appId.encodeToByteArray()
                val tenantPtr = copyIn(tenantBytes)
                val appPtr = copyIn(appBytes)
                writeU32(rsec, policyPtr, tenantPtr)
                writeU32(rsec, policyPtr + 4, tenantBytes.size)
                writeU32(rsec, policyPtr + 8, appPtr)
                writeU32(rsec, policyPtr + 12, appBytes.size)
                entries.forEachIndexed { i, (kid, pub) ->
                    val kidBytes = kid.encodeToByteArray()
                    val kidPtr = copyIn(kidBytes)
                    val pubPtr = copyIn(pub)
                    val base = keysPtr + i * SIZEOF_AUTH_KEY
                    writeU32(rsec, base, kidPtr)
                    writeU32(rsec, base + 4, kidBytes.size)
                    writeU32(rsec, base + 8, pubPtr)
                    writeU32(rsec, base + 12, pub.size)
                }
                writeU32(rsec, policyPtr + 16, keysPtr)
                writeU32(rsec, policyPtr + 20, entries.size)
                return block(policyPtr)
            } finally {
                allocated.forEach { (p, n) -> freeZero(rsec, p, n) }
                freeZero(rsec, keysPtr, entries.size * SIZEOF_AUTH_KEY)
                freeZero(rsec, policyPtr, SIZEOF_POLICY)
            }
        }

        private inline fun openContent(
            rsec: dynamic,
            id: String,
            envelope: ByteArray,
            sealed: EngineSealed,
            call: (idPtr: Int, idLen: Int, envPtr: Int, envLen: Int, sealedPtr: Int, outPtr: Int) -> Int,
        ): EngineOpened =
            withBytes(rsec, id.encodeToByteArray()) { idPtr, idLen ->
                withBytes(rsec, envelope) { envPtr, envLen ->
                    withBytes(rsec, sealed.header) { hPtr, hLen ->
                        withBytes(rsec, sealed.commitment) { cmPtr, cmLen ->
                            withBytes(rsec, sealed.ciphertext) { ctPtr, ctLen ->
                                val sealedPtr = allocZero(rsec, SIZEOF_SEALED)
                                var outPtr = 0
                                try {
                                    outPtr = allocZero(rsec, SIZEOF_OPENED)
                                    writeU32(rsec, sealedPtr, hPtr)
                                    writeU32(rsec, sealedPtr + 4, hLen)
                                    writeU32(rsec, sealedPtr + 8, cmPtr)
                                    writeU32(rsec, sealedPtr + 12, cmLen)
                                    writeU32(rsec, sealedPtr + 16, ctPtr)
                                    writeU32(rsec, sealedPtr + 20, ctLen)
                                    checkStatus(rsec, call(idPtr, idLen, envPtr, envLen, sealedPtr, outPtr))
                                    val heap = heapU8(rsec)
                                    val authenticated = heap[outPtr + 24].toInt() != 0
                                    val duplicate = heap[outPtr + 25].toInt() != 0
                                    EngineOpened(
                                        readBufferField(rsec, outPtr),
                                        readBufferField(rsec, outPtr + 8),
                                        readBufferField(rsec, outPtr + 16),
                                        authenticated,
                                        duplicate,
                                    )
                                } finally {
                                    if (outPtr != 0) {
                                        rsec._rsec_buffer_free_ptr(outPtr)
                                        rsec._rsec_buffer_free_ptr(outPtr + 8)
                                        rsec._rsec_buffer_free_ptr(outPtr + 16)
                                        freeZero(rsec, outPtr, SIZEOF_OPENED)
                                    }
                                    freeZero(rsec, sealedPtr, SIZEOF_SEALED)
                                }
                            }
                        }
                    }
                }
            }
    }
}
