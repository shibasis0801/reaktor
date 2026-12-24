package dev.shibasis.reaktor.ffi.tier2

import dev.shibasis.reaktor.ffi.protocol.RffiFrame
import dev.shibasis.reaktor.ffi.protocol.RffiFrameDecoder
import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Link
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

private fun jsCanUseSharedArrayBuffer(): Boolean = js(
    "typeof SharedArrayBuffer !== 'undefined' && typeof Atomics !== 'undefined' && " +
        "typeof Atomics.waitAsync === 'function' && globalThis.crossOriginIsolated === true",
) as Boolean

private fun jsNewSharedArrayBuffer(bytes: Int): dynamic = js("new SharedArrayBuffer(bytes)")
private fun jsNewInt32Array(buf: dynamic, byteOffset: Int, length: Int): dynamic =
    js("new Int32Array(buf, byteOffset, length)")
private fun jsNewUint8Array(buf: dynamic, byteOffset: Int, length: Int): dynamic =
    js("new Uint8Array(buf, byteOffset, length)")
private fun jsNewInt8ArrayFromBuffer(buf: dynamic): dynamic = js("new Int8Array(buf)")
private fun jsNewInt8ArraySlice(buf: dynamic, byteOffset: Int, byteLength: Int): dynamic =
    js("new Int8Array(buf, byteOffset, byteLength)")
private fun jsAtomicsLoad(arr: dynamic, index: Int): Int = js("Atomics.load(arr, index)") as Int
private fun jsAtomicsStore(arr: dynamic, index: Int, value: Int) {
    js("Atomics.store(arr, index, value)")
}
private fun jsAtomicsNotify(arr: dynamic, index: Int) {
    js("Atomics.notify(arr, index)")
}
private fun jsAtomicsWaitAsync(arr: dynamic, index: Int, expected: Int): dynamic =
    js("Atomics.waitAsync(arr, index, expected)")
private fun jsMakeSabInit(reqSab: dynamic, respSab: dynamic): dynamic =
    js("({ __reaktorSabInit: true, reqSab: reqSab, respSab: respSab })")
private fun jsIsArrayBuffer(v: dynamic): Boolean = js("v instanceof ArrayBuffer") as Boolean
private fun jsIsArrayBufferView(v: dynamic): Boolean = js("ArrayBuffer.isView(v)") as Boolean

/**
 * Tier-2 Chrome / Browser WebWorker RFFI/1 [Link] for Kotlin/JS.
 *
 * - Automatically detects `SharedArrayBuffer` + `crossOriginIsolated` + `Atomics.waitAsync` to
 *   run lock-free shared-memory ring IPC without blocking the browser UI thread.
 * - Falls back automatically to zero-copy `Transferable` `ArrayBuffer` handoff
 *   (`postMessage(ab, [ab])`) when `crossOriginIsolated` is false.
 */
class BrowserWorkerFfiLink private constructor(
    private val sendBytes: (ByteArray) -> Unit,
    private val closeTransport: () -> Unit,
    val usesSharedArrayBuffer: Boolean,
    private val opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
    deadline: Duration = DefaultDeadline,
) : Link(deadline) {
    override val transport: String get() = if (usesSharedArrayBuffer) "ffi-worker-sab" else "ffi-worker-transfer"
    override val supportsFastPath: Boolean get() = true

    private var nextCallId = 1
    private val decoder = RffiFrameDecoder()
    private val pending = HashMap<Int, CancellableContinuation<ByteArray>>()

    internal fun onIncomingBytes(bytes: ByteArray) {
        try {
            decoder.feed(bytes) { frame -> dispatchFrame(frame) }
        } catch (e: IllegalStateException) {
            failAll(e)
        } catch (e: IllegalArgumentException) {
            failAll(e)
        }
    }

    private fun dispatchFrame(frame: RffiFrame) {
        if (frame.kind != RffiProtocol.KIND_ANSWER) return
        val cont = pending.remove(frame.correlationId) ?: return
        if (!cont.isActive) return
        if (frame.opIdOrStatus == RffiProtocol.OK) {
            cont.resume(frame.payload)
        } else {
            cont.resumeWithException(RffiProtocol.toCallFailure(frame.opIdOrStatus, transport))
        }
    }

    private fun failAll(error: Throwable) {
        val copy = pending.values.toList()
        pending.clear()
        for (cont in copy) {
            if (cont.isActive) cont.resumeWithException(error)
        }
    }

    override suspend fun <In, Out> transmitFast(operation: Call<In, Out>, request: In): Out =
        invokeWorker(operation, request)

    override suspend fun <In, Out> transmit(operation: Call<In, Out>, exchange: Exchange<In, Out>): Out =
        invokeWorker(operation, exchange.request)

    private suspend fun <In, Out> invokeWorker(operation: Call<In, Out>, request: In): Out {
        val reqCodec: BinaryCodec<In> = operation.requestBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for BrowserWorkerFfiLink")
        val respCodec: BinaryCodec<Out> = operation.responseBinary
            ?: throw IllegalStateException("${operation.id} requires BinaryCodec for BrowserWorkerFfiLink")
        val reqBytes = reqCodec.encode(request)
        val respBytes = callRaw(opIdMapper(operation), reqBytes)
        return respCodec.decode(respBytes, 0, respBytes.size)
    }

    suspend fun callRaw(opId: Int, reqBytes: ByteArray): ByteArray {
        val callId = nextCallId++
        return suspendCancellableCoroutine { cont ->
            pending[callId] = cont
            cont.invokeOnCancellation { pending.remove(callId) }
            try {
                val frame = RffiProtocol.encodeFrame(
                    RffiProtocol.KIND_ASK,
                    RffiProtocol.FLAG_NONE,
                    callId,
                    opId,
                    reqBytes,
                )
                sendBytes(frame)
            } catch (e: IllegalStateException) {
                if (pending.remove(callId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("WebWorker send failed: ${e.message}"))
                }
            } catch (e: IllegalArgumentException) {
                if (pending.remove(callId) != null && cont.isActive) {
                    cont.resumeWithException(OutcomeUnknown("WebWorker send failed: ${e.message}"))
                }
            }
        }
    }

    fun close() {
        closeTransport()
        failAll(OutcomeUnknown("BrowserWorkerFfiLink closed"))
    }

    companion object {
        private const val SAB_HEADER_BYTES = 64

        /**
         * Connects to a browser `Worker` or `MessagePort`, automatically enabling `SharedArrayBuffer`
         * + `Atomics.waitAsync` when `crossOriginIsolated` is true and falling back to `Transferable`.
         */
        fun connect(
            port: dynamic,
            ringBytesPow2: Int = 262_144,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            deadline: Duration = DefaultDeadline,
        ): BrowserWorkerFfiLink {
            if (jsCanUseSharedArrayBuffer()) {
                return connectSharedArrayBuffer(port, ringBytesPow2, opIdMapper, deadline)
            }
            return connectTransferable(port, opIdMapper, deadline)
        }

        fun connectTransferable(
            port: dynamic,
            opIdMapper: (Call<*, *>) -> Int = { it.opId.toInt() },
            deadline: Duration = DefaultDeadline,
        ): BrowserWorkerFfiLink {
            lateinit var link: BrowserWorkerFfiLink
            link = BrowserWorkerFfiLink(
                sendBytes = { bytes ->
                    val copy = bytes.copyOf()
                    val ab: dynamic = copy.asDynamic().buffer
                    port.postMessage(ab, arrayOf(ab))
                },
                closeTransport = {
                    if (port.close != null) port.close()
                },
                usesSharedArrayBuffer = false,
                opIdMapper = opIdMapper,
                deadline = deadline,
            )
            port.addEventListener(
                "message",
                { ev: dynamic ->
                    val bytes = toByteArrayOrNull(ev.data)
                    if (bytes != null) link.onIncomingBytes(bytes)
                },
            )
            if (port.start != null) port.start()
            return link
        }

        private fun connectSharedArrayBuffer(
            port: dynamic,
            ringBytesPow2: Int,
            opIdMapper: (Call<*, *>) -> Int,
            deadline: Duration,
        ): BrowserWorkerFfiLink {
            val totalBytes = SAB_HEADER_BYTES + ringBytesPow2
            val reqSab = jsNewSharedArrayBuffer(totalBytes)
            val respSab = jsNewSharedArrayBuffer(totalBytes)
            val reqCtrl = jsNewInt32Array(reqSab, 0, 16)
            val respCtrl = jsNewInt32Array(respSab, 0, 16)
            val reqData = jsNewUint8Array(reqSab, SAB_HEADER_BYTES, ringBytesPow2)
            val respData = jsNewUint8Array(respSab, SAB_HEADER_BYTES, ringBytesPow2)
            val mask = ringBytesPow2 - 1

            jsAtomicsStore(reqCtrl, 2, ringBytesPow2)
            jsAtomicsStore(respCtrl, 2, ringBytesPow2)
            port.postMessage(jsMakeSabInit(reqSab, respSab))

            lateinit var link: BrowserWorkerFfiLink
            link = BrowserWorkerFfiLink(
                sendBytes = { bytes ->
                    val dyn: dynamic = bytes
                    val src = jsNewUint8Array(dyn.buffer, dyn.byteOffset.unsafeCast<Int>(), bytes.size)
                    val written = writeSabRing(reqCtrl, reqData, ringBytesPow2, mask, src)
                    check(written) { "SharedArrayBuffer ring full ($ringBytesPow2 bytes)" }
                },
                closeTransport = {
                    jsAtomicsStore(reqCtrl, 3, 1)
                    jsAtomicsNotify(reqCtrl, 0)
                    jsAtomicsStore(respCtrl, 3, 1)
                    jsAtomicsNotify(respCtrl, 0)
                },
                usesSharedArrayBuffer = true,
                opIdMapper = opIdMapper,
                deadline = deadline,
            )
            startSabPump(respCtrl, respData, ringBytesPow2, mask) { chunk ->
                link.onIncomingBytes(chunk)
            }
            return link
        }

        private fun writeSabRing(ctrl: dynamic, data: dynamic, cap: Int, mask: Int, src: dynamic): Boolean {
            if (jsAtomicsLoad(ctrl, 3) != 0) return false
            val len = src.length.unsafeCast<Int>()
            if (len == 0) return true
            val w = jsAtomicsLoad(ctrl, 0)
            val r = jsAtomicsLoad(ctrl, 1)
            val used = w - r
            if (len > cap - used) return false
            val start = w and mask
            val first = minOf(len, cap - start)
            data.set(if (first == len) src else src.subarray(0, first), start)
            if (first < len) data.set(src.subarray(first), 0)
            jsAtomicsStore(ctrl, 0, w + len)
            if (jsAtomicsLoad(ctrl, 4) != 0) {
                jsAtomicsNotify(ctrl, 0)
            }
            return true
        }

        private fun startSabPump(
            ctrl: dynamic,
            data: dynamic,
            cap: Int,
            mask: Int,
            onChunk: (ByteArray) -> Unit,
        ) {
            fun step() {
                if (jsAtomicsLoad(ctrl, 3) != 0) return
                val r = jsAtomicsLoad(ctrl, 1)
                val w = jsAtomicsLoad(ctrl, 0)
                val avail = w - r
                if (avail > 0) {
                    val out = ByteArray(avail)
                    val outU8 = jsNewUint8Array(out.asDynamic().buffer, 0, avail)
                    val start = r and mask
                    val first = minOf(avail, cap - start)
                    outU8.set(data.subarray(start, start + first), 0)
                    if (first < avail) outU8.set(data.subarray(0, avail - first), first)
                    jsAtomicsStore(ctrl, 1, r + avail)
                    if (jsAtomicsLoad(ctrl, 5) != 0) {
                        jsAtomicsNotify(ctrl, 1)
                    }
                    onChunk(out)
                    step()
                    return
                }
                jsAtomicsStore(ctrl, 4, 1)
                val w2 = jsAtomicsLoad(ctrl, 0)
                if (w2 != r || jsAtomicsLoad(ctrl, 3) != 0) {
                    jsAtomicsStore(ctrl, 4, 0)
                    step()
                    return
                }
                val res = jsAtomicsWaitAsync(ctrl, 0, w2)
                if (res.async == true) {
                    res.value.then {
                        jsAtomicsStore(ctrl, 4, 0)
                        step()
                    }
                } else {
                    jsAtomicsStore(ctrl, 4, 0)
                    step()
                }
            }
            step()
        }

        private fun toByteArrayOrNull(data: dynamic): ByteArray? {
            if (jsIsArrayBuffer(data)) {
                return jsNewInt8ArrayFromBuffer(data).unsafeCast<ByteArray>()
            }
            if (jsIsArrayBufferView(data)) {
                val i8 = jsNewInt8ArraySlice(
                    data.buffer,
                    data.byteOffset.unsafeCast<Int>(),
                    data.byteLength.unsafeCast<Int>(),
                )
                return i8.unsafeCast<ByteArray>().copyOf()
            }
            return null
        }
    }
}
