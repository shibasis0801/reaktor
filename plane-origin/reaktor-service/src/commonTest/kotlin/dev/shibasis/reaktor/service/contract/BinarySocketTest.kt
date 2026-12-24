package dev.shibasis.reaktor.service.contract

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel as Buffer

private const val INT = "int"

private object IntCodec : BinaryCodec<Int> {
    override fun encode(value: Int): ByteArray =
        ByteArray(Int.SIZE_BYTES) { at -> (value ushr (Byte.SIZE_BITS * at)).toByte() }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): Int =
        (0 until Int.SIZE_BYTES).fold(0) { word, at ->
            word or ((bytes[offset + at].toInt() and 0xFF) shl (Byte.SIZE_BITS * at))
        }
}

private open class Numbers : Service("test.binary.numbers") {
    open val double by binaryCall(IntCodec, IntCodec, effect = Effect.ReadOnly)
    open val broken by binaryCall(IntCodec, IntCodec, effect = Effect.ReadOnly)
    open val countdown by binaryStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val fading by binaryStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val endless by binaryStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val sum by binaryClientStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val refusedSum by binaryClientStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val squares by binaryBidiStreamCompiled(IntCodec, IntCodec, INT, INT)
    open val refusedSquares by binaryBidiStreamCompiled(IntCodec, IntCodec, INT, INT)
    val textCall by call<Int, Int>(effect = Effect.ReadOnly)
    val textStream by stream<Int, Int>()
    val textSum by clientStream<Int, Int>()
    val textSquares by bidiStream<Int, Int>()
}

private class NumbersServer : Numbers() {
    val endlessCancelled = CompletableDeferred<Unit>()

    override val double = super.double.handle { it * 2 }
    override val broken = super.broken.handle { error("broken on purpose: $it") }
    override val countdown = super.countdown.handle { from -> (from downTo 1).asFlow() }
    override val fading = super.fading.handle { from ->
        flow {
            emit(from)
            error("faded after $from")
        }
    }
    override val endless = super.endless.handle { from ->
        flow {
            emit(from)
            try {
                awaitCancellation()
            } finally {
                endlessCancelled.complete(Unit)
            }
        }
    }
    override val sum = super.sum.handle { numbers -> numbers.fold(0) { total, n -> total + n } }
    override val refusedSum = super.refusedSum.handle { error("no sums today") }
    override val squares = super.squares.handle { numbers -> numbers.map { it * it } }
    override val refusedSquares = super.refusedSquares.handle { flow<Int> { error("no squares today") } }
}

private class Strangers : Service("test.binary.strangers") {
    val ghost by binaryCall(IntCodec, IntCodec, effect = Effect.ReadOnly)
}

/** Joins a [BinarySocketLink] to a [BinarySocketSession] in memory; every frame crosses as its encoded bytes. */
private class BinaryLoopback(services: List<Service>, scope: CoroutineScope) : BinarySocketTransport {
    private val toClient = Buffer<ByteArray>(Buffer.UNLIMITED)
    private val session = BinarySocketSession(services, scope) { toClient.send(it) }
    private val connected = MutableStateFlow(1)

    override val incomingBinary: Flow<ByteArray> = toClient.receiveAsFlow()
    override val connection: StateFlow<Int> = connected.asStateFlow()

    override suspend fun sendBinary(bytes: ByteArray) = session.receiveBinary(bytes)
}

private data class SentFrame(val kind: Int, val callId: Int, val status: Int)

private fun sentFrame(bytes: ByteArray): SentFrame =
    checkNotNull(WsRffiWire.decode(bytes)).let { SentFrame(it.kind, it.callId, it.word2) }

class BinarySocketTest {
    private fun <S : Service> TestScope.client(service: S, server: Service = NumbersServer()): S =
        service over BinarySocketLink(BinaryLoopback(listOf(server), backgroundScope), backgroundScope)

    @Test
    fun aCallCrossesAsBinaryFrames() = runTest {
        assertEquals(42, client(Numbers()).double(21))
    }

    @Test
    fun aFailingHandlerAnswersARejection() = runTest {
        val failure = assertFailsWith<Rejected> { client(Numbers()).broken(1) }
        assertTrue("status=${WsRffiWire.ERR_REJECTED}" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun anOperationTheServerLacksIsRefused() = runTest {
        val failure = assertFailsWith<Rejected> { client(Strangers()).ghost(1) }
        assertTrue("status=${WsRffiWire.ERR_UNKNOWN_OP}" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aStreamDeliversEveryItemThenEnds() = runTest {
        assertEquals(listOf(3, 2, 1), client(Numbers()).countdown(3).toList())
    }

    @Test
    fun aStreamThatFailsEndsInARejectionAfterItsItems() = runTest {
        val seen = mutableListOf<Int>()
        val failure = assertFailsWith<Rejected> { client(Numbers()).fading(7).collect { seen += it } }
        assertEquals(listOf(7), seen)
        assertTrue("status=${WsRffiWire.ERR_REJECTED}" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aClientStreamSendsEveryRequestBeforeItIsAnswered() = runTest {
        assertEquals(10, client(Numbers()).sum(flowOf(1, 2, 3, 4)))
        val failure = assertFailsWith<Rejected> { client(Numbers()).refusedSum(flowOf(1)) }
        assertTrue("status=${WsRffiWire.ERR_REJECTED}" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aBidiStreamAnswersEveryRequest() = runTest {
        assertEquals(listOf(1, 4, 9), client(Numbers()).squares(flowOf(1, 2, 3)).toList())
        val failure = assertFailsWith<Rejected> { client(Numbers()).refusedSquares(flowOf(1)).toList() }
        assertTrue("status=${WsRffiWire.ERR_REJECTED}" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun leavingAStreamEarlyCancelsItOnTheServer() = runTest {
        val server = NumbersServer()
        assertEquals(5, client(Numbers(), server).endless(5).first())
        withTimeout(5.seconds) { server.endlessCancelled.await() }
    }

    @Test
    fun theSessionAnswersPingsAndIgnoresWhatIsNotAFrame() = runTest {
        val sent = mutableListOf<ByteArray>()
        val session = BinarySocketSession(listOf(NumbersServer()), backgroundScope) { sent += it }
        session.receiveBinary(byteArrayOf(1, 2, 3))
        session.receiveBinary(WsRffiWire.encode(WsRffiWire.KIND_PING, 0, 7, 0))
        assertEquals(listOf(SentFrame(WsRffiWire.KIND_PONG, 7, 0)), sent.map(::sentFrame))
    }

    @Test
    fun theSessionRefusesWhatItCannotCarryAsBinary() = runTest {
        val server = NumbersServer()
        val sent = mutableListOf<ByteArray>()
        val session = BinarySocketSession(listOf(server), backgroundScope) { sent += it }
        val opened = listOf(
            WsRffiWire.KIND_ASK to server.textCall.opId,
            WsRffiWire.KIND_ASK to server.countdown.opId,
            WsRffiWire.KIND_ASK to UNKNOWN_OP,
            WsRffiWire.KIND_OPEN to server.double.opId,
            WsRffiWire.KIND_OPEN to server.textStream.opId,
            WsRffiWire.KIND_OPEN to server.textSum.opId,
            WsRffiWire.KIND_OPEN to server.textSquares.opId,
        )
        opened.forEachIndexed { callId, (kind, opId) ->
            session.receiveBinary(WsRffiWire.encode(kind, 0, callId, opId.toInt()))
        }
        assertEquals(REFUSALS, sent.map(::sentFrame))
    }

    private companion object {
        const val UNKNOWN_OP = 0x7A11u

        val REFUSALS = listOf(
            SentFrame(WsRffiWire.KIND_ANSWER, 0, WsRffiWire.ERR_UNKNOWN_OP),
            SentFrame(WsRffiWire.KIND_ANSWER, 1, WsRffiWire.ERR_UNKNOWN_OP),
            SentFrame(WsRffiWire.KIND_ANSWER, 2, WsRffiWire.ERR_UNKNOWN_OP),
            SentFrame(WsRffiWire.KIND_END, 3, WsRffiWire.ERR_UNKNOWN_OP),
            SentFrame(WsRffiWire.KIND_END, 4, WsRffiWire.ERR_CONTRACT_DRIFT),
            SentFrame(WsRffiWire.KIND_ANSWER, 5, WsRffiWire.ERR_CONTRACT_DRIFT),
            SentFrame(WsRffiWire.KIND_END, 6, WsRffiWire.ERR_CONTRACT_DRIFT),
        )
    }
}
