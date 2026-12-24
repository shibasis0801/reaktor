package dev.shibasis.reaktor.ffi.tier2

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier2.ring.CLIENT_OWNER
import dev.shibasis.reaktor.ffi.tier2.ring.Descriptor
import dev.shibasis.reaktor.ffi.tier2.ring.Doorbells
import dev.shibasis.reaktor.ffi.tier2.ring.Mapping
import dev.shibasis.reaktor.ffi.tier2.ring.Publication
import dev.shibasis.reaktor.ffi.tier2.ring.REQUEST_CONTROL
import dev.shibasis.reaktor.ffi.tier2.ring.RESPONSE_CONTROL
import dev.shibasis.reaktor.ffi.tier2.ring.SERVER_OWNER
import dev.shibasis.reaktor.ffi.tier2.ring.atomicInt
import dev.shibasis.reaktor.ffi.tier2.ring.atomicLong
import dev.shibasis.reaktor.ffi.tier2.ring.wide
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** V2 has one publisher per direction. Concurrent callers queue under their original monotonic budget. */
class ShmRingRegion private constructor(private val mapping: Mapping) : AutoCloseable {
    val path: Path get() = mapping.path
    val seg: MemorySegment get() = mapping.segment
    val isCreator: Boolean get() = mapping.creator
    val identity: ByteArray get() = mapping.identity
    val ringEntries = mapping.geometry.entries
    val ringMask = mapping.geometry.mask
    val ringReqOff = mapping.geometry.requests
    val ringRespOff = mapping.geometry.answers
    val reqArenaOff = mapping.geometry.input
    val respArenaOff = mapping.geometry.output
    val arenaHalfBytes = mapping.geometry.half

    private val bells = Doorbells(seg, seg.get(wide, 48L))
    private val requests = Publication(mapping, REQUEST_CONTROL, ringReqOff, bells)
    private val responses = Publication(mapping, RESPONSE_CONTROL, ringRespOff, bells)
    private val client = ReentrantLock(true)
    private val server = ReentrantLock()
    private var lease: Lease? = null

    var nativeDoorbellWake: ((MemorySegment) -> Unit)?
        get() = bells.nativeWake
        set(value) { bells.nativeWake = value }

    var nativeDoorbellWait: ((MemorySegment, Int, Int) -> Unit)?
        get() = bells.nativeWait
        set(value) { bells.nativeWait = value }

    @Volatile
    var timeout: Duration = DefaultTimeout

    /** Duplicate an unlinked channel. The new mapping remains usable after its creator closes. */
    fun attachAnonymous(expectedIdentity: ByteArray): ShmRingRegion =
        ShmRingRegion(mapping.duplicate(expectedIdentity))

    fun callRaw(
        opId: Int,
        reqBytes: ByteArray,
        reqOff: Int,
        reqLen: Int,
        respDst: ByteArray,
        respOff: Int,
        respCap: Int,
        spinIters: Int = 4096,
        timeout: Duration = this.timeout,
    ): Int {
        require(reqLen >= 0 && reqOff in 0..reqBytes.size - reqLen)
        require(respCap >= 0 && respOff in 0..respDst.size - respCap)
        require(spinIters >= 0)
        if (timeout <= Duration.ZERO) return -RffiProtocol.ERR_DEADLINE_PRE_SEND
        if (reqLen > arenaHalfBytes) return -RffiProtocol.ERR_BUFFER_TOO_SMALL
        val until = deadline(timeout)
        if (client.isHeldByCurrentThread || server.isHeldByCurrentThread) return -RffiProtocol.ERR_BACKPRESSURED
        if (!client.tryLock(until - System.nanoTime(), TimeUnit.NANOSECONDS)) return -RffiProtocol.ERR_DEADLINE_PRE_SEND
        try {
            if (lease != null || !mapping.claim(CLIENT_OWNER)) return -RffiProtocol.ERR_BACKPRESSURED
            val offset = requests.reserve(reqLen, spinIters, until)
            if (offset < 0) return -RffiProtocol.ERR_DEADLINE_PRE_SEND
            MemorySegment.copy(reqBytes, reqOff, seg, ValueLayout.JAVA_BYTE, reqArenaOff + offset, reqLen)
            val answer = exchange(opId, offset, reqLen, spinIters, until)
            if (answer.code != RffiProtocol.OK) return -answer.code
            try {
                if (answer.length > respCap) return -RffiProtocol.ERR_BUFFER_TOO_SMALL
                MemorySegment.copy(
                    seg, ValueLayout.JAVA_BYTE, respArenaOff + answer.offset, respDst, respOff, answer.length,
                )
                return answer.length
            } finally {
                responses.retire()
            }
        } finally {
            client.unlock()
        }
    }

    private fun exchange(op: Int, offset: Long, length: Int, spins: Int, until: Long): Descriptor {
        val left = until - System.nanoTime()
        if (left <= 0) return failure(RffiProtocol.ERR_DEADLINE_PRE_SEND)
        val expires = utcNanos() + left
        var id = atomicInt.getAndAdd(seg, 44L, 1) as Int
        if (id == 0) id = atomicInt.getAndAdd(seg, 44L, 1) as Int
        requests.publish(Descriptor(id, op, RffiProtocol.KIND_ASK, length, offset, expires))
        while (until - System.nanoTime() > 0) {
            val response = responses.peek(spins, until) ?: break
            if (!responses.valid(response) || response.kind != RffiProtocol.KIND_ANSWER || response.code < 0) {
                responses.retire()
                return failure(RffiProtocol.ERR_CONTRACT_DRIFT)
            }
            if (response.callId == id && response.expires == expires) {
                if (until - System.nanoTime() <= 0L) {
                    responses.retire()
                    break
                }
                if (response.code != RffiProtocol.OK) responses.retire()
                return response
            }
            responses.retire()
            if (response.expires > utcNanos() && id - response.callId <= 0) {
                return failure(RffiProtocol.ERR_CONTRACT_DRIFT)
            }
        }
        return failure(RffiProtocol.ERR_TIMEOUT)
    }

    internal fun waitForRequest() {
        server.withLock { requests.peek(0, deadline(2.milliseconds)) }
    }

    /** Retire only after a private snapshot, and before handler admission so a replacement cannot replay it. */
    fun serveOnce(
        spinIters: Int = 1024,
        handler: (opId: Int, reqSeg: MemorySegment, reqLen: Int, respSeg: MemorySegment, respCap: Int) -> Int,
    ): Int {
        if (server.isHeldByCurrentThread || !server.tryLock()) return -RffiProtocol.ERR_BACKPRESSURED
        try {
            if (!mapping.claim(SERVER_OWNER)) return -RffiProtocol.ERR_BACKPRESSURED
            val request = requests.peek(spinIters, System.nanoTime()) ?: return 0
            val valid = requests.valid(request) && request.kind == RffiProtocol.KIND_ASK
            val input = snapshot(request, valid)
            if (valid && input == null) return 1
            val room = if (valid) arenaHalfBytes else 0
            val until = if (valid) System.nanoTime() + (request.expires - utcNanos()).coerceIn(0L, budget(timeout))
            else deadline(timeout)
            val offset = responses.reserve(room, spinIters, until)
            if (offset < 0) return -RffiProtocol.ERR_TIMEOUT
            val result = if (input == null) {
                -RffiProtocol.ERR_CONTRACT_DRIFT
            } else {
                dispatch(request, input, offset, handler)
            }
            if (valid && request.expires <= utcNanos()) return 1
            val code = if (result < 0) -result else RffiProtocol.OK
            responses.publish(
                Descriptor(request.callId, code, RffiProtocol.KIND_ANSWER, maxOf(0, result), offset, request.expires),
            )
            return 1
        } finally {
            server.unlock()
        }
    }

    private fun snapshot(request: Descriptor, valid: Boolean): MemorySegment? = try {
        if (valid && request.expires > utcNanos()) {
            val source = seg.asSlice(reqArenaOff + request.offset, request.length.toLong())
            MemorySegment.ofArray(source.toArray(ValueLayout.JAVA_BYTE)).asReadOnly()
        } else {
            null
        }
    } finally {
        requests.retire()
    }

    private fun dispatch(
        request: Descriptor,
        input: MemorySegment,
        offset: Long,
        handler: (Int, MemorySegment, Int, MemorySegment, Int) -> Int,
    ): Int {
        if (request.expires <= utcNanos()) return -RffiProtocol.ERR_TIMEOUT
        val room = arenaHalfBytes - offset.toInt()
        return try {
            Arena.ofConfined().use { lifetime ->
                val output = view(respArenaOff + offset, room, lifetime)
                when (val count = handler(request.code, input, request.length, output, room)) {
                    Int.MIN_VALUE -> -RffiProtocol.ERR_REJECTED
                    in 0..room -> count
                    else -> if (count < 0) count else -RffiProtocol.ERR_BUFFER_TOO_SMALL
                }
            }
        } catch (_: IndexOutOfBoundsException) {
            -RffiProtocol.ERR_BUFFER_TOO_SMALL
        } catch (_: Exception) {
            -RffiProtocol.ERR_REJECTED
        }
    }

    private sealed class Lease(val token: Long, val arena: Arena = Arena.ofShared()) {
        class Loan(token: Long, val size: Int) : Lease(token)
        class Borrow(token: Long) : Lease(token)
    }

    private fun view(offset: Long, length: Int, arena: Arena): MemorySegment =
        seg.asSlice(offset, length.toLong()).reinterpret(length.toLong(), arena, null)

    /** The first component is an opaque generation. Submission revokes the writable view. */
    fun loanRequestSlice(reqLen: Int): Pair<Long, MemorySegment> = client.withLock {
        require(reqLen in 0..arenaHalfBytes)
        check(lease == null && mapping.claim(CLIENT_OWNER))
        val offset = requests.reserve(reqLen, 0, System.nanoTime())
        check(offset >= 0L) { "No contiguous SHM space" }
        val generation = atomicLong.getAcquire(seg, 192L) as Long
        check(generation in 0L until 0xffffffffL)
        atomicLong.setRelease(seg, 192L, generation + 1L)
        val token = ((generation + 1L) shl 32) or offset
        val loan = Lease.Loan(token, reqLen)
        lease = loan
        token to view(reqArenaOff + offset, reqLen, loan.arena)
    }

    /** The read-only view pins the ring head until [release] or channel close. */
    fun submitAndBorrow(
        opId: Int,
        reqOff: Long,
        reqLen: Int,
        spinIters: Int = 8192,
        timeout: Duration = this.timeout,
    ): MemorySegment = client.withLock {
        require(spinIters >= 0 && !server.isHeldByCurrentThread)
        val loan = lease
        require(loan is Lease.Loan && loan.token == reqOff && loan.size == reqLen)
        loan.arena.close()
        lease = null
        check(mapping.claim(CLIENT_OWNER))
        val answer = exchange(opId, reqOff and 0xffffffffL, reqLen, spinIters, deadline(timeout))
        if (answer.code != RffiProtocol.OK) throw RffiProtocol.toCallFailure(answer.code, "shm#$opId")
        val borrow = Lease.Borrow(reqOff)
        lease = borrow
        view(respArenaOff + answer.offset, answer.length, borrow.arena).asReadOnly()
    }

    fun release(token: Long) = client.withLock {
        val held = lease
        require(held != null && held.token == token) { "Stale SHM lease" }
        held.arena.close()
        if (held is Lease.Borrow) responses.retire()
        lease = null
    }

    override fun close() = close(unlink = isCreator)

    fun close(unlink: Boolean) {
        check(!server.isHeldByCurrentThread && !client.isHeldByCurrentThread)
        server.withLock {
            client.withLock {
                lease?.let { release(it.token) }
                mapping.close(unlink)
            }
        }
    }

    companion object {
        val DefaultTimeout: Duration = 30.seconds
        private fun failure(code: Int) = Descriptor(0, code, -1, 0, 0, 0)
        private fun budget(timeout: Duration) = timeout.inWholeNanoseconds.coerceIn(0L, Long.MAX_VALUE / 4)
        private fun deadline(timeout: Duration) = System.nanoTime() + budget(timeout)
        private fun utcNanos() = Instant.now().let { it.epochSecond * 1_000_000_000L + it.nano }
        internal fun borrowed(address: MemorySegment, size: Long) = ShmRingRegion(Mapping.borrowed(address, size))

        fun resolvePath(name: String): Path = Mapping.resolve(name)

        fun create(name: String, ringEntriesPow2: Int = 256, arenaBytes: Int = 4 * 1024 * 1024): ShmRingRegion =
            ShmRingRegion(Mapping.create(name, ringEntriesPow2, arenaBytes))

        fun createAnonymous(ringEntriesPow2: Int = 256, arenaBytes: Int = 4 * 1024 * 1024): ShmRingRegion =
            ShmRingRegion(Mapping.create(null, ringEntriesPow2, arenaBytes))

        fun attach(name: String, expectedIdentity: ByteArray? = null): ShmRingRegion =
            ShmRingRegion(Mapping.attach(name, expectedIdentity))
    }
}
