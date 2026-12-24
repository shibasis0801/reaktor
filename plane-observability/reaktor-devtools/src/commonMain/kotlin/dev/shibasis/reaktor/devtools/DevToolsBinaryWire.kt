package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.core.digest.Sha256

import dev.shibasis.reaktor.remote.delta.LegacyDelta
import dev.shibasis.reaktor.remote.protocol.RffiHeader as WireHeader
import dev.shibasis.reaktor.remote.wire.Envelope
import dev.shibasis.reaktor.remote.protocol.RffiProtocol as RemoteProtocol
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Pure-KMP, zero-native-dependency binary framing for `reaktor-devtools`.
 *
 * Bit-identical to:
 * - `reaktor-ffi` `RFFI/1` 16-byte little-endian frame header (`RffiProtocol.kt` & `RffiAbi.h`)
 * - `reaktor-struct` Rev 4.1 `RKSTRUCT` 64-byte header + canonical 128-bit SHA-256 digest
 * - `reaktor-struct` `RSDLTA01` word-aligned delta wire format (`RsDelta.kt`)
 *
 * Kept self-contained inside `reaktor-devtools` so mobile release builds never link Hermes,
 * fbjni, or C++ shared libraries just to carry observability frames.
 */
object DevToolsRffi {
    const val MAGIC_LO: Int = Envelope.MAGIC_LO
    const val MAGIC_HI: Int = Envelope.MAGIC_HI
    const val VERSION: Int = RemoteProtocol.VERSION
    const val HEADER_BYTES: Int = RemoteProtocol.HEADER_BYTES
    const val MAX_PAYLOAD_BYTES: Int = 16 * 1024 * 1024

    // Frame kinds (bit-identical to RffiProtocol / RffiAbi.h)
    const val KIND_ASK: Int = RemoteProtocol.KIND_ASK
    const val KIND_ANSWER: Int = RemoteProtocol.KIND_ANSWER
    const val KIND_OPEN: Int = RemoteProtocol.KIND_OPEN
    const val KIND_ITEM: Int = RemoteProtocol.KIND_ITEM
    const val KIND_END: Int = RemoteProtocol.KIND_END
    const val KIND_CANCEL: Int = RemoteProtocol.KIND_CANCEL
    const val KIND_CREDIT: Int = RemoteProtocol.KIND_CREDIT
    const val KIND_HANDSHAKE: Int = RemoteProtocol.KIND_HANDSHAKE
    const val KIND_PING: Int = RemoteProtocol.KIND_PING
    const val KIND_PONG: Int = RemoteProtocol.KIND_PONG
    const val KIND_EVENT: Int = RemoteProtocol.KIND_EVENT

    // Frame flags (bit-identical to RffiProtocol / RffiAbi.h)
    const val FLAG_NONE: Int = 0x00
    const val FLAG_PREVERIFIED: Int = RemoteProtocol.FLAG_PREVERIFIED
    const val FLAG_RS_DELTA: Int = RemoteProtocol.FLAG_RS_DELTA
    const val FLAG_HAS_DEADLINE: Int = RemoteProtocol.FLAG_HAS_DEADLINE
    const val FLAG_PIPELINED: Int = RemoteProtocol.FLAG_PIPELINED
    const val FLAG_STRUCT_BLOCK: Int = RemoteProtocol.FLAG_STRUCT_BLOCK
    const val FLAG_NAMED_OP: Int = RemoteProtocol.FLAG_NAMED_OP
    const val FLAG_CLIENT_STREAM: Int = RemoteProtocol.FLAG_CLIENT_STREAM
    const val FLAG_CREDIT_FLOW: Int = Envelope.LEGACY_CREDIT_FLOW

    // Bijective status codes
    const val OK: Int = RemoteProtocol.OK
    const val ERR_REJECTED: Int = RemoteProtocol.ERR_REJECTED
    const val ERR_UNKNOWN_OP: Int = RemoteProtocol.ERR_UNKNOWN_OP
    const val ERR_UNAUTHORIZED: Int = RemoteProtocol.ERR_UNAUTHORIZED
    const val ERR_UNAVAILABLE: Int = RemoteProtocol.ERR_UNAVAILABLE
    const val ERR_BAD_STRUCT_BLOCK: Int = RemoteProtocol.ERR_BAD_STRUCT_BLOCK
    const val ERR_BAD_FRAME: Int = RemoteProtocol.ERR_BAD_FRAME

    // Stable DevTools op IDs (FNV-1a-32 of canonical operation names)
    val OP_DESCRIBE: Int = fnv1a32(DevToolsService.Describe)
    val OP_SEMANTICS: Int = fnv1a32(DevToolsService.Semantics)
    val OP_LOGS: Int = fnv1a32(DevToolsService.Logs)
    val OP_SCREENSHOT: Int = fnv1a32(DevToolsService.Screenshot)
    val OP_COMMAND: Int = fnv1a32(DevToolsService.Command)
    val OP_CARRIER: Int = fnv1a32("devtools.carrier")
    val OP_STREAM_SCREEN: Int = fnv1a32(AgentCapability.Screen)
    val OP_STREAM_FRAMES: Int = fnv1a32(AgentCapability.FrameVitals)
    val OP_STREAM_MEMORY: Int = fnv1a32(AgentCapability.MemoryVitals)
    val OP_STREAM_LOGS: Int = fnv1a32(AgentCapability.Logs)
    val OP_STREAM_TRAFFIC: Int = fnv1a32(AgentCapability.Traffic)
    val OP_STREAM_PORTS: Int = fnv1a32(AgentCapability.PortEvents)
    val OP_STREAM_GRAPH: Int = fnv1a32(AgentCapability.GraphShape)
    val OP_STREAM_FFI: Int = fnv1a32(AgentCapability.FfiCalls)
    val OP_STREAM_CRASH: Int = fnv1a32(AgentCapability.Crash)
    val OP_STREAM_STARTUP: Int = fnv1a32(AgentCapability.StartupVitals)
    val OP_STREAM_BOOKMARKS: Int = fnv1a32(AgentCapability.Bookmarks)

    const val DEFAULT_TELEMETRY_CREDITS: Int = 32
    const val DEFAULT_SCREEN_CREDITS: Int = 8

    private val serviceByOpId: Map<Int, String> = mapOf(
        OP_DESCRIBE to DevToolsService.Describe,
        OP_SEMANTICS to DevToolsService.Semantics,
        OP_LOGS to DevToolsService.Logs,
        OP_SCREENSHOT to DevToolsService.Screenshot,
        OP_COMMAND to DevToolsService.Command,
    )

    private val capabilityByOpId: Map<Int, String> = mapOf(
        OP_STREAM_SCREEN to AgentCapability.Screen,
        OP_STREAM_FRAMES to AgentCapability.FrameVitals,
        OP_STREAM_MEMORY to AgentCapability.MemoryVitals,
        OP_STREAM_LOGS to AgentCapability.Logs,
        OP_STREAM_TRAFFIC to AgentCapability.Traffic,
        OP_STREAM_PORTS to AgentCapability.PortEvents,
        OP_STREAM_GRAPH to AgentCapability.GraphShape,
        OP_STREAM_FFI to AgentCapability.FfiCalls,
        OP_STREAM_CRASH to AgentCapability.Crash,
        OP_STREAM_STARTUP to AgentCapability.StartupVitals,
        OP_STREAM_BOOKMARKS to AgentCapability.Bookmarks,
    )

    const val OFFER = FLAG_STRUCT_BLOCK or FLAG_RS_DELTA or FLAG_CREDIT_FLOW

    fun negotiate(frame: DevToolsRffiFrame): Int? {
        if (frame.kind != KIND_HANDSHAKE || frame.callId != 0 || frame.opIdOrStatus != VERSION) return null
        if (frame.payload.isNotEmpty() || frame.flags and FLAG_STRUCT_BLOCK == 0) return null
        return frame.flags and OFFER
    }

    fun opIdForService(name: String): Int = fnv1a32(name)
    fun serviceForOpId(opId: Int): String? = serviceByOpId[opId]
    fun opIdForCapability(capability: String): Int = fnv1a32(capability)
    fun capabilityForOpId(opId: Int): String? = capabilityByOpId[opId]

    fun encodeNamedCall(operation: String, payloadUtf8: ByteArray): ByteArray {
        val w = BinaryWriter(operation.length + payloadUtf8.size + 16)
        w.writeString(operation)
        w.writeBytes(payloadUtf8)
        return w.toByteArray()
    }

    fun decodeNamedCall(payload: ByteArray): Pair<String, ByteArray>? = runCatching {
        val r = BinaryReader(payload)
        (r.readString() to r.readBytes()).also { r.requireEnd() }
    }.getOrNull()

    data class StreamOpen(
        val capability: String,
        val sinceSequence: Long,
        val initialCredits: Int,
    )

    fun encodeStreamOpen(capability: String, sinceSequence: Long, initialCredits: Int): ByteArray {
        val w = BinaryWriter(capability.length + 20)
        w.writeString(capability)
        w.writeI64(sinceSequence)
        w.writeI32(initialCredits)
        return w.toByteArray()
    }

    fun decodeStreamOpen(payload: ByteArray): StreamOpen? = runCatching {
        val r = BinaryReader(payload)
        StreamOpen(r.readString(), r.readI64(), r.readI32()).also { r.requireEnd() }
    }.getOrNull()

    fun encodePing(token: String, monotonicNanos: Long = 0L): ByteArray {
        val w = BinaryWriter(token.length + 16)
        w.writeString(token)
        w.writeI64(monotonicNanos)
        return w.toByteArray()
    }

    fun decodePing(payload: ByteArray): Pair<String, Long>? = runCatching {
        val r = BinaryReader(payload)
        r.readString() to r.readI64()
    }.getOrNull()

    fun fnv1a32(text: String): Int = Envelope.operationId(text)

    fun packWord0(kind: Int, flags: Int = FLAG_NONE): Int = Envelope.word(kind, flags)

    fun isValidWord0(w0: Int): Boolean = Envelope.valid(w0)

    fun kindOf(w0: Int): Int = Envelope.kind(w0)

    fun flagsOf(w0: Int): Int = Envelope.flags(w0)
}

data class DevToolsRffiFrame(
    val kind: Int,
    val flags: Int = DevToolsRffi.FLAG_NONE,
    val callId: Int = 0,
    val opIdOrStatus: Int = 0,
    val payload: ByteArray = ByteArray(0),
) {
    fun encode(): ByteArray {
        val out = ByteArray(DevToolsRffi.HEADER_BYTES + payload.size)
        Envelope.write(out, WireHeader(kind, flags, callId, opIdOrStatus, payload.size))
        payload.copyInto(out, DevToolsRffi.HEADER_BYTES)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DevToolsRffiFrame) return false
        return kind == other.kind &&
            flags == other.flags &&
            callId == other.callId &&
            opIdOrStatus == other.opIdOrStatus &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = kind
        r = 31 * r + flags
        r = 31 * r + callId
        r = 31 * r + opIdOrStatus
        r = 31 * r + payload.contentHashCode()
        return r
    }

    companion object {
        fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): DevToolsRffiFrame? {
            if (length < DevToolsRffi.HEADER_BYTES || offset < 0 || offset > bytes.size - length) return null
            val header = runCatching { Envelope.read(bytes, offset) }.getOrNull() ?: return null
            if (header.kind !in DevToolsRffi.KIND_ASK..DevToolsRffi.KIND_EVENT) return null
            if (header.payloadBytes > DevToolsRffi.MAX_PAYLOAD_BYTES) return null
            if (length - DevToolsRffi.HEADER_BYTES != header.payloadBytes) return null
            return DevToolsRffiFrame(
                header.kind, header.flags, header.callId, header.opIdOrStatus,
                bytes.copyOfRange(offset + DevToolsRffi.HEADER_BYTES, offset + length),
            )
        }
    }
}

/**
 * Outbound wire priority lanes preventing head-of-line blocking.
 *
 * [Control] (`Ping`, `Describe`, `Auth`, `Command`, `Result`) always preempts [Telemetry]
 * (`Frame`, `Memory`, `Log`, `Port`, `Traffic`), which always preempts [BulkMedia]
 * (`Screen` frames, `Screenshot`, full `Semantics` dumps).
 */
enum class WirePriority {
    Control,
    Telemetry,
    BulkMedia,
}

/**
 * Strict-priority outbound frame scheduler.
 *
 * Guarantees control frames are dispatched before any queued screen/telemetry frames without ever
 * stalling the caller on bulk media backpressure (`BulkMedia` uses `DROP_OLDEST`).
 */
class PriorityWireScheduler<T>(
    controlCapacity: Int = 64,
    telemetryCapacity: Int = 512,
    bulkCapacity: Int = 4,
) {
    private val control = Channel<T>(controlCapacity)
    private val telemetry = Channel<T>(telemetryCapacity, BufferOverflow.DROP_OLDEST)
    private val bulk = Channel<T>(bulkCapacity, BufferOverflow.DROP_OLDEST)

    fun offer(priority: WirePriority, item: T): Boolean = when (priority) {
        WirePriority.Control -> control.trySend(item).isSuccess
        WirePriority.Telemetry -> telemetry.trySend(item).isSuccess
        WirePriority.BulkMedia -> bulk.trySend(item).isSuccess
    }

    suspend fun send(priority: WirePriority, item: T) {
        when (priority) {
            WirePriority.Control -> control.send(item)
            WirePriority.Telemetry -> telemetry.trySend(item)
            WirePriority.BulkMedia -> bulk.trySend(item)
        }
    }

    /**
     * Dequeues the next item honoring strict priority: `Control > Telemetry > BulkMedia`.
     */
    suspend fun receiveNext(): T {
        control.tryReceive().getOrNull()?.let { return it }
        telemetry.tryReceive().getOrNull()?.let { return it }
        bulk.tryReceive().getOrNull()?.let { return it }
        return select {
            control.onReceive { it }
            telemetry.onReceive { it }
            bulk.onReceive { it }
        }
    }

    fun start(scope: CoroutineScope, writer: suspend (T) -> Unit): Job = scope.launch {
        while (isActive) {
            writer(receiveNext())
        }
    }

    fun close() {
        control.close()
        telemetry.close()
        bulk.close()
    }
}

/**
 * Pure-KMP `KIND_CREDIT` flow-control gate for backpressured `RFFI/1` streams.
 *
 * Producers acquire 1 credit before emitting each `KIND_ITEM` and suspend cleanly when the
 * consumer's credit window reaches zero; `KIND_CREDIT` grants replenish the window without
 * blocking the reader loop.
 */
class StreamCreditGate(initialCredits: Int) {
    private val credits = atomic(initialCredits.coerceAtLeast(0))
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val closed = atomic(false)

    val available: Int get() = credits.value

    fun grant(amount: Int) {
        if (amount <= 0 || closed.value) return
        credits.addAndGet(amount)
        wake.trySend(Unit)
    }

    suspend fun acquire(): Boolean {
        while (!closed.value) {
            val current = credits.value
            if (current > 0) {
                if (credits.compareAndSet(current, current - 1)) return true
            } else {
                val received = wake.receiveCatching()
                if (received.isClosed) return false
            }
        }
        return false
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            wake.close()
        }
    }
}

/**
 * One decoded wire packet from a dual-mode [BinaryPeerChannel] (either an `RFFI/1` binary frame or
 * a legacy NDJSON text line).
 */
sealed interface WireMessage {
    data class Text(val text: String) : WireMessage
    data class Binary(val frame: DevToolsRffiFrame) : WireMessage
}

/**
 * Optional binary upgrade for [PeerChannel] implementations carrying native `RFFI/1` frames
 * alongside backward-compatible NDJSON text fallback on a single demultiplexed reader loop.
 */
interface BinaryPeerChannel : PeerChannel {
    val incomingWire: Flow<WireMessage>
    val incomingBinary: Flow<DevToolsRffiFrame>
    suspend fun sendBinary(frame: DevToolsRffiFrame)
}

/**
 * Pure-KMP `RKSTRUCT` Rev 4.1 container + `BlockVerifier` + `RSDLTA01` word-level delta codec.
 *
 * Header layout (64 bytes, 8-byte aligned, bit-identical to `reaktor-struct` `SpecGenerated.kt`):
 * - `0..7`:   magic `"RKSTRUCT"`
 * - `8..9`:   major version (`0`)
 * - `10..11`: minor version (`1`)
 * - `12..15`: features bitmask (`FEAT_CANONICAL_DIGEST = 1`, `FEAT_RS_DELTA = 8`)
 * - `16..23`: total image length (8-byte aligned `i64` LE)
 * - `24..39`: root metadata (`tag: i32` + `payloadLen: i32` + `reserved: i64`)
 * - `40..43`: shapeCount (`u32`)
 * - `44..47`: shapeTableRef (`u32`)
 * - `48..63`: canonical 128-bit SHA-256 digest (computed with bytes `48..63` zeroed)
 * - `64..N`:  8-byte padded payload body
 */
object DevToolsStructBlock {
    val MAGIC: ByteArray = byteArrayOf(82, 75, 83, 84, 82, 85, 67, 84) // RKSTRUCT
    val DELTA_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 76, 84, 65, 48, 49) // RSDLTA01
    const val MAJOR: Int = 0
    const val MINOR: Int = 1
    const val HDR_SIZE: Int = 64
    const val HDR_OFF_FEATURES: Int = 12
    const val HDR_OFF_IMAGE_LEN: Int = 16
    const val HDR_OFF_ROOT_TAG: Int = 24
    const val HDR_OFF_PAYLOAD_LEN: Int = 28
    const val HDR_OFF_DIGEST: Int = 48
    const val FEAT_CANONICAL_DIGEST: Int = 1
    const val FEAT_RS_DELTA: Int = 8

    // Payload kind tags stored in root_any[0..3]
    const val TAG_SCREEN_FRAME: Int = 1
    const val TAG_FRAME_VITAL: Int = 2
    const val TAG_MEMORY_VITAL: Int = 3
    const val TAG_LOG_FACT: Int = 4
    const val TAG_PORT_FACT: Int = 5
    const val TAG_TRAFFIC_FACT: Int = 6
    const val TAG_FFI_CALL: Int = 7
    const val TAG_SEMANTICS_SNAPSHOT: Int = 8
    const val TAG_GRAPH_SHAPE: Int = 9
    const val TAG_BOOKMARK: Int = 10
    const val TAG_FACT_BATCH: Int = 11

    fun wrap(tag: Int, payload: ByteArray, features: Int = FEAT_CANONICAL_DIGEST or FEAT_RS_DELTA): ByteArray {
        val alignedPayload = (payload.size + 7) and 7.inv()
        val total = HDR_SIZE + alignedPayload
        val img = ByteArray(total)
        MAGIC.copyInto(img, 0)
        DevToolsWireLE.putU16(img, 8, MAJOR)
        DevToolsWireLE.putU16(img, 10, MINOR)
        DevToolsWireLE.putI32(img, HDR_OFF_FEATURES, features)
        DevToolsWireLE.putI64(img, HDR_OFF_IMAGE_LEN, total.toLong())
        DevToolsWireLE.putI32(img, HDR_OFF_ROOT_TAG, tag)
        DevToolsWireLE.putI32(img, HDR_OFF_PAYLOAD_LEN, payload.size)
        payload.copyInto(img, HDR_SIZE)
        if ((features and FEAT_CANONICAL_DIGEST) != 0) {
            val digest = DevToolsSha256.blockDigest128(img)
            digest.copyInto(img, HDR_OFF_DIGEST)
        }
        return img
    }

    data class VerifiedBlock(
        val tag: Int,
        val payload: ByteArray,
        val digest128: ByteArray,
    )

    internal data class VerifiedSlice(
        val tag: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
        val digest128: ByteArray,
    )

    /**
     * Zero-copy header + optional digest verification returning a slice into [image].
     */
    internal fun verifySlice(image: ByteArray, verifyDigest: Boolean = true): VerifiedSlice? {
        if (image.size < HDR_SIZE || (image.size and 7) != 0) return null
        for (i in 0 until 8) if (image[i] != MAGIC[i]) return null
        if (DevToolsWireLE.getU16(image, 8) != MAJOR || DevToolsWireLE.getU16(image, 10) != MINOR) return null
        val declaredLen = DevToolsWireLE.getI64(image, HDR_OFF_IMAGE_LEN)
        if (declaredLen != image.size.toLong()) return null
        val payloadLen = DevToolsWireLE.getI32(image, HDR_OFF_PAYLOAD_LEN)
        if (payloadLen < 0 || HDR_SIZE + payloadLen > image.size) return null
        val features = DevToolsWireLE.getI32(image, HDR_OFF_FEATURES)
        val hasDigest = (features and FEAT_CANONICAL_DIGEST) != 0
        val digest = if (hasDigest && verifyDigest) {
            val computed = DevToolsSha256.blockDigest128(image)
            for (i in 0 until 16) {
                if (image[HDR_OFF_DIGEST + i] != computed[i]) return null
            }
            computed
        } else if (hasDigest) {
            image.copyOfRange(HDR_OFF_DIGEST, HDR_SIZE)
        } else {
            ByteArray(0)
        }
        return VerifiedSlice(
            tag = DevToolsWireLE.getI32(image, HDR_OFF_ROOT_TAG),
            payloadOffset = HDR_SIZE,
            payloadLength = payloadLen,
            digest128 = digest,
        )
    }

    /**
     * Verifies an untrusted `RKSTRUCT` Rev 4.1 block before any field is read.
     * Rejects truncated buffers, bad magic, version mismatch, non-8-byte alignment, out-of-bounds
     * payload lengths, and canonical 128-bit SHA-256 digest mismatches.
     */
    fun verify(image: ByteArray, verifyDigest: Boolean = true): VerifiedBlock? {
        val s = verifySlice(image, verifyDigest) ?: return null
        return VerifiedBlock(
            tag = s.tag,
            payload = image.copyOfRange(s.payloadOffset, s.payloadOffset + s.payloadLength),
            digest128 = s.digest128,
        )
    }

    /**
     * Computes a minimal `RSDLTA01` word-aligned delta transforming [oldImage] into [newImage].
     * Returns `null` if sizes differ, header metadata changed, or the delta is not smaller.
     */
    fun diffDelta(oldImage: ByteArray, newImage: ByteArray): ByteArray? =
        LegacyDelta.diff(oldImage, newImage, DevToolsSha256::blockDigest128)?.encode()

    fun applyDelta(baseImage: ByteArray, delta: ByteArray): ByteArray? = runCatching {
        LegacyDelta.decode(delta).apply(baseImage, DevToolsSha256::blockDigest128)
    }.getOrNull()
}

/**
 * Binary hot-path payload codecs encoded inside verified `RKSTRUCT` Rev 4.1 blocks.
 * Eliminates Base64 inflation on screen frames and JSON allocation on high-rate vitals.
 */
object DevToolsBinaryCodecs {

    data class BinaryScreenFrame(
        val sequence: Long,
        val monotonicNanos: Long,
        val widthPixels: Int,
        val heightPixels: Int,
        val imageWidth: Int,
        val imageHeight: Int,
        val density: Float,
        val jpegBytes: ByteArray,
        val treeDigest128: ByteArray = ByteArray(0),
        val perturbed: Boolean = false,
    )

    fun encodeScreenFrame(frame: BinaryScreenFrame, includeDigest: Boolean = true): ByteArray {
        val w = BinaryWriter(64 + frame.jpegBytes.size)
        w.writeI64(frame.sequence)
        w.writeI64(frame.monotonicNanos)
        w.writeI32(frame.widthPixels)
        w.writeI32(frame.heightPixels)
        w.writeI32(frame.imageWidth)
        w.writeI32(frame.imageHeight)
        w.writeF32(frame.density)
        w.writeBool(frame.perturbed)
        w.writeBytes(frame.jpegBytes)
        w.writeBytes(frame.treeDigest128)
        val features = if (includeDigest) {
            DevToolsStructBlock.FEAT_CANONICAL_DIGEST or DevToolsStructBlock.FEAT_RS_DELTA
        } else {
            0
        }
        return DevToolsStructBlock.wrap(DevToolsStructBlock.TAG_SCREEN_FRAME, w.toByteArray(), features)
    }

    fun decodeScreenFrame(blockBytes: ByteArray): BinaryScreenFrame? {
        val slice = DevToolsStructBlock.verifySlice(blockBytes) ?: return null
        if (slice.tag != DevToolsStructBlock.TAG_SCREEN_FRAME) return null
        val r = BinaryReader(blockBytes, slice.payloadOffset, slice.payloadOffset + slice.payloadLength)
        return runCatching {
            BinaryScreenFrame(
                sequence = r.readI64(),
                monotonicNanos = r.readI64(),
                widthPixels = r.readI32(),
                heightPixels = r.readI32(),
                imageWidth = r.readI32(),
                imageHeight = r.readI32(),
                density = r.readF32(),
                perturbed = r.readBool(),
                jpegBytes = r.readBytes(),
                treeDigest128 = r.readBytes(),
            )
        }.getOrNull()
    }

    fun encodeFrameVital(fact: AgentFact.Frame): ByteArray {
        val w = BinaryWriter(40)
        w.writeI64(fact.sequence)
        w.writeI64(fact.monotonicNanos)
        w.writeF64(fact.durationMillis)
        w.writeF64(fact.frameIntervalMillis)
        w.writeBool(fact.jank)
        w.writeBool(fact.perturbed)
        return DevToolsStructBlock.wrap(DevToolsStructBlock.TAG_FRAME_VITAL, w.toByteArray())
    }

    fun decodeFrameVital(blockBytes: ByteArray): AgentFact.Frame? {
        val block = DevToolsStructBlock.verify(blockBytes) ?: return null
        if (block.tag != DevToolsStructBlock.TAG_FRAME_VITAL) return null
        val r = BinaryReader(block.payload)
        return runCatching {
            val seq = r.readI64()
            val nanos = r.readI64()
            val dur = r.readF64()
            val interval = r.readF64()
            val jank = r.readBool()
            val perturbed = r.readBool()
            AgentFact.Frame(seq, nanos, dur, jank, interval, perturbed)
        }.getOrNull()
    }

    fun encodeMemoryVital(fact: AgentFact.Memory): ByteArray {
        val w = BinaryWriter(48)
        w.writeI64(fact.sequence)
        w.writeI64(fact.monotonicNanos)
        w.writeI64(fact.usedBytes)
        w.writeI64(fact.totalBytes)
        w.writeI64(fact.nativeBytes)
        w.writeBool(fact.perturbed)
        return DevToolsStructBlock.wrap(DevToolsStructBlock.TAG_MEMORY_VITAL, w.toByteArray())
    }

    fun decodeMemoryVital(blockBytes: ByteArray): AgentFact.Memory? {
        val block = DevToolsStructBlock.verify(blockBytes) ?: return null
        if (block.tag != DevToolsStructBlock.TAG_MEMORY_VITAL) return null
        val r = BinaryReader(block.payload)
        return runCatching {
            AgentFact.Memory(
                sequence = r.readI64(),
                monotonicNanos = r.readI64(),
                usedBytes = r.readI64(),
                totalBytes = r.readI64(),
                nativeBytes = r.readI64(),
                perturbed = r.readBool(),
            )
        }.getOrNull()
    }

    fun encodeFfiCall(fact: AgentFact.FfiCall): ByteArray {
        val w = BinaryWriter(128)
        w.writeI64(fact.sequence)
        w.writeI64(fact.monotonicNanos)
        w.writeI32(fact.opId)
        w.writeString(fact.service)
        w.writeString(fact.method)
        w.writeString(fact.localityTier)
        w.writeI64(fact.durationNanos)
        w.writeI32(fact.statusCode)
        w.writeI64(fact.requestBytes)
        w.writeI64(fact.responseBytes)
        w.writeNullableString(fact.correlationId)
        w.writeBool(fact.perturbed)
        return DevToolsStructBlock.wrap(DevToolsStructBlock.TAG_FFI_CALL, w.toByteArray())
    }

    fun decodeFfiCall(blockBytes: ByteArray): AgentFact.FfiCall? {
        val block = DevToolsStructBlock.verify(blockBytes) ?: return null
        if (block.tag != DevToolsStructBlock.TAG_FFI_CALL) return null
        val r = BinaryReader(block.payload)
        return runCatching {
            AgentFact.FfiCall(
                sequence = r.readI64(),
                monotonicNanos = r.readI64(),
                opId = r.readI32(),
                service = r.readString(),
                method = r.readString(),
                localityTier = r.readString(),
                durationNanos = r.readI64(),
                statusCode = r.readI32(),
                requestBytes = r.readI64(),
                responseBytes = r.readI64(),
                correlationId = r.readNullableString(),
                perturbed = r.readBool(),
            )
        }.getOrNull()
    }

    fun encodeSemanticsSnapshot(snapshot: SemanticsSnapshot): ByteArray {
        val w = BinaryWriter(256 + snapshot.nodes.size * 64)
        w.writeI64(snapshot.capturedAtNanos)
        w.writeBool(snapshot.truncated)
        w.writeI32(snapshot.nodes.size)
        for (n in snapshot.nodes) {
            w.writeString(n.id)
            w.writeNullableString(n.parentId)
            w.writeI32(n.depth)
            w.writeString(n.role)
            w.writeString(n.text)
            w.writeString(n.contentDescription)
            w.writeString(n.testTag)
            w.writeF32(n.left)
            w.writeF32(n.top)
            w.writeF32(n.right)
            w.writeF32(n.bottom)
            val flags = (if (n.enabled) 1 else 0) or
                (if (n.focused) 2 else 0) or
                (if (n.clickable) 4 else 0) or
                (if (n.scrollable) 8 else 0) or
                (if (n.selected) 16 else 0) or
                (if (n.editable) 32 else 0) or
                (if (n.password) 64 else 0) or
                (if (n.heading) 128 else 0)
            w.writeI32(flags)
            w.writeString(n.graphNodeId)
            w.writeString(n.route)
            w.writeString(n.checked)
            w.writeString(n.value)
            w.writeString(n.source)
            w.writeI32(n.window)
            w.writeI32(n.recompositionCount)
            w.writeI32(n.actions.size)
            for (action in n.actions) w.writeString(action)
        }
        return DevToolsStructBlock.wrap(DevToolsStructBlock.TAG_SEMANTICS_SNAPSHOT, w.toByteArray())
    }

    fun decodeSemanticsSnapshot(blockBytes: ByteArray, verifyDigest: Boolean = true): SemanticsSnapshot? {
        val slice = DevToolsStructBlock.verifySlice(blockBytes, verifyDigest) ?: return null
        if (slice.tag != DevToolsStructBlock.TAG_SEMANTICS_SNAPSHOT) return null
        val r = BinaryReader(blockBytes, slice.payloadOffset, slice.payloadOffset + slice.payloadLength)
        return runCatching {
            val capturedAt = r.readI64()
            val truncated = r.readBool()
            val count = r.readI32()
            require(count in 0..65_536)
            val nodes = ArrayList<SemanticsNodeFact>(count)
            repeat(count) {
                val id = r.readString()
                val parentId = r.readNullableString()
                val depth = r.readI32()
                val role = r.readString()
                val text = r.readString()
                val desc = r.readString()
                val tag = r.readString()
                val left = r.readF32()
                val top = r.readF32()
                val right = r.readF32()
                val bottom = r.readF32()
                val flags = r.readI32()
                val graphNodeId = r.readString()
                val route = r.readString()
                val checked = r.readString()
                val value = r.readString()
                val source = r.readString()
                val window = r.readI32()
                val recomps = r.readI32()
                val actCount = r.readI32()
                require(actCount in 0..256)
                val actions = List(actCount) { r.readString() }
                nodes += SemanticsNodeFact(
                    id = id,
                    parentId = parentId,
                    depth = depth,
                    role = role,
                    text = text,
                    contentDescription = desc,
                    testTag = tag,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    enabled = (flags and 1) != 0,
                    focused = (flags and 2) != 0,
                    clickable = (flags and 4) != 0,
                    scrollable = (flags and 8) != 0,
                    graphNodeId = graphNodeId,
                    route = route,
                    selected = (flags and 16) != 0,
                    checked = checked,
                    editable = (flags and 32) != 0,
                    password = (flags and 64) != 0,
                    heading = (flags and 128) != 0,
                    value = value,
                    actions = actions,
                    source = source,
                    window = window,
                    recompositionCount = recomps,
                )
            }
            SemanticsSnapshot(nodes, truncated, capturedAt)
        }.getOrNull()
    }
}

internal object DevToolsWireLE {
    fun putU16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    fun getU16(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or ((src[off + 1].toInt() and 0xFF) shl 8)

    fun putI32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = (v and 0xFF).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun getI32(src: ByteArray, off: Int): Int =
        (src[off].toInt() and 0xFF) or
            ((src[off + 1].toInt() and 0xFF) shl 8) or
            ((src[off + 2].toInt() and 0xFF) shl 16) or
            ((src[off + 3].toInt() and 0xFF) shl 24)

    fun putI64(dst: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) dst[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
    }

    fun getI64(src: ByteArray, off: Int): Long {
        var acc = 0L
        for (i in 0 until 8) acc = acc or ((src[off + i].toLong() and 0xFFL) shl (i * 8))
        return acc
    }
}

internal class BinaryWriter(initialCap: Int = 128) {
    private var buf = ByteArray(initialCap.coerceAtLeast(16))
    private var pos = 0

    private fun ensure(extra: Int) {
        if (pos + extra <= buf.size) return
        var next = buf.size * 2
        while (next < pos + extra) next *= 2
        buf = buf.copyOf(next)
    }

    fun writeBool(v: Boolean) {
        ensure(1)
        buf[pos++] = if (v) 1 else 0
    }

    fun writeI32(v: Int) {
        ensure(4)
        DevToolsWireLE.putI32(buf, pos, v)
        pos += 4
    }

    fun writeI64(v: Long) {
        ensure(8)
        DevToolsWireLE.putI64(buf, pos, v)
        pos += 8
    }

    fun writeF32(v: Float) = writeI32(v.toRawBits())
    fun writeF64(v: Double) = writeI64(v.toRawBits())

    fun writeBytes(bytes: ByteArray) {
        writeI32(bytes.size)
        ensure(bytes.size)
        bytes.copyInto(buf, pos)
        pos += bytes.size
    }

    fun writeString(s: String) {
        val n = s.length
        var ascii = true
        for (i in 0 until n) {
            if (s[i].code > 0x7F) {
                ascii = false
                break
            }
        }
        if (ascii) {
            writeI32(n)
            ensure(n)
            for (i in 0 until n) buf[pos + i] = s[i].code.toByte()
            pos += n
        } else {
            writeBytes(s.encodeToByteArray())
        }
    }

    fun writeNullableString(s: String?) {
        if (s == null) writeI32(-1) else writeString(s)
    }

    fun toByteArray(): ByteArray = buf.copyOf(pos)
}

internal class BinaryReader(
    private val buf: ByteArray,
    start: Int = 0,
    private val end: Int = buf.size,
) {
    private var pos = start

    fun requireEnd() = require(pos == end)

    private fun requireBytes(n: Int) {
        if (n < 0 || pos > end - n) error("BinaryReader out of bounds: pos=$pos need=$n end=$end")
    }

    fun readBool(): Boolean {
        requireBytes(1)
        return buf[pos++] != 0.toByte()
    }

    fun readI32(): Int {
        requireBytes(4)
        return DevToolsWireLE.getI32(buf, pos).also { pos += 4 }
    }

    fun readI64(): Long {
        requireBytes(8)
        return DevToolsWireLE.getI64(buf, pos).also { pos += 8 }
    }

    fun readF32(): Float = Float.fromBits(readI32())
    fun readF64(): Double = Double.fromBits(readI64())

    fun readBytes(): ByteArray {
        val len = readI32()
        requireBytes(len)
        return buf.copyOfRange(pos, pos + len).also { pos += len }
    }

    fun readString(): String {
        val len = readI32()
        requireBytes(len)
        if (len == 0) return ""
        return buf.decodeToString(pos, pos + len, throwOnInvalidSequence = true).also { pos += len }
    }

    fun readNullableString(): String? {
        val len = readI32()
        if (len == -1) return null
        requireBytes(len)
        if (len == 0) return ""
        return buf.decodeToString(pos, pos + len, throwOnInvalidSequence = true).also { pos += len }
    }
}

internal expect fun devToolsBlockDigest128(image: ByteArray): ByteArray

/**
 * Pure-KMP FIPS 180-4 SHA-256 and RFC 2104 HMAC-SHA256.
 * Used for Rev 4.1 `RKSTRUCT` 128-bit canonical block digests and zero-trust handshake verification.
 */
object DevToolsSha256 {
    fun hash(data: ByteArray): ByteArray = Sha256.digest(data)

    /** Canonical 128-bit digest of an `RKSTRUCT` image with bytes `48..63` treated as zero. */
    fun blockDigest128(image: ByteArray): ByteArray = devToolsBlockDigest128(image)

    internal fun blockDigest128Pure(image: ByteArray): ByteArray {
        val copy = image.copyOf()
        if (copy.size >= DevToolsStructBlock.HDR_SIZE) {
            for (i in DevToolsStructBlock.HDR_OFF_DIGEST until DevToolsStructBlock.HDR_SIZE) {
                copy[i] = 0
            }
        }
        return Sha256.digest(copy).copyOf(16)
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray = Sha256.hmac(key, message)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = Sha256.constantTimeEquals(a, b)
}
