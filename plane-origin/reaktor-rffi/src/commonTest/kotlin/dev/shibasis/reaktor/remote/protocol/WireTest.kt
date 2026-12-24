package dev.shibasis.reaktor.remote.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class WireTest {
    @Test
    fun helloMatchesLiteralVectorAndCanArriveOneByteAtATime() {
        val epoch = 0x0102030405060708L
        val hello = Hello(epoch = epoch, authScheme = AuthScheme.MTLS, contracts = listOf(ServiceContract(9, 10)))
        val payload = hello.encode()
        val frame = RffiFrame(RffiHeader(RffiProtocol.KIND_HANDSHAKE, 0, 0, 0, 80), payload)
        val expected = vector(
            "52461800 00000000 00000000 50000000",
            "52464831 01004000 01010101 04000000 ff00000000000000",
            "00000001 00000400 40000000 40000000 0807060504030201",
            "01000000 000000000000000000000000 0900000000000000 0a00000000000000",
        )
        assertContentEquals(expected, RffiFrameEncoder().encode(frame))
        val decoder = RffiFrameDecoder()
        for (index in 0 until expected.lastIndex) {
            assertEquals(emptyList(), decoder.feed(expected, index, 1))
        }
        val decoded = decoder.feed(expected, expected.lastIndex, 1).single()
        assertContentEquals(payload, decoded.payload)
        assertEquals(epoch, Hello.decode(decoded.payload).epoch)
        assertEquals(0, decoder.bufferedBytes)
    }

    @Test
    fun frameAndControlsMatchLiteralVectors() {
        val credit = Credit(0x10203040)
        val goAway = GoAway(0x01020304, RffiProtocol.ERR_FENCED, 0x1020304050607080L)
        assertContentEquals(vector("40302010 00000000"), credit.encode())
        assertContentEquals(vector("04030201 6a000000 8070605040302010"), goAway.encode())
        assertEquals(credit, Credit.decode(credit.encode()))
        assertEquals(goAway, GoAway.decode(goAway.encode()))
        val frame = RffiFrame(
            RffiHeader(RffiProtocol.KIND_ASK, RffiProtocol.FLAG_EXT or RffiProtocol.FLAG_HAS_DEADLINE, 7, 9, 9),
            vector("2a00000000000000 99"),
        )
        assertEquals(42L, frame.deadlineMillis)
        assertContentEquals(
            vector("52461184 07000000 09000000 09000000 2a00000000000000 99"),
            RffiFrameEncoder().encode(frame),
        )
        assertEquals(listOf(1, 105, 106, 204, 302), statusCodes())
    }

    @Test
    fun decoderRejectsUnauthenticatedOversizedAndRepeatedHeaders() {
        val decoder = RffiFrameDecoder()
        assertFailsWith<IllegalArgumentException> { decoder.feed(vector("52461100 01000000 00000000 00000000")) }
        decoder.reset()
        assertFailsWith<IllegalArgumentException> { decoder.feed(vector("52461800 00000000 00000000 f10f0000")) }
        assertEquals(0, decoder.bufferedBytes)
        decoder.reset()
        val hello = RffiFrameEncoder().encode(RffiSession().start())
        assertEquals(1, decoder.feed(hello).size)
        assertFailsWith<IllegalArgumentException> { decoder.feed(vector("52461100 01000000 00000000 00000000")) }
        decoder.reset()
        decoder.feed(hello)
        decoder.authenticate(maxFrameBytes = 64)
        assertFailsWith<IllegalArgumentException> { decoder.feed(vector("52461100 01000000 00000000 31000000")) }
        decoder.reset()
        decoder.feed(hello)
        decoder.authenticate()
        assertFailsWith<IllegalArgumentException> { decoder.feed(hello) }
    }

    @Test
    fun malformedHelloAndCreditAreRejected() {
        val tooMany = List(252) { ServiceContract(it.toLong(), 17) }
        assertFailsWith<IllegalArgumentException> { Hello(contracts = tooMany) }
        val hello = Hello().encode()
        assertFailsWith<IllegalArgumentException> { Hello.decode(hello.copyOf().also { it[52] = 1 }) }
        assertFailsWith<IllegalArgumentException> { Hello.decode(hello.copyOf().also { it[48] = 127 }) }
        assertFailsWith<IllegalArgumentException> { Credit.decode(vector("01000000 01000000")) }
        assertFailsWith<IllegalArgumentException> { Credit.decode(vector("00000000 00000000")) }
        val session = RffiSession()
        val malformed = vector("52461800 00000000 00000000 40000000") + hello.also { it[0] = 0 }
        assertIs<SessionEvent.Rejected>(session.feed(malformed).single())
    }

    private fun statusCodes(): List<Int> = listOf(
        RffiProtocol.OK_NOT_MODIFIED,
        RffiProtocol.ERR_COMPACTED,
        RffiProtocol.ERR_FENCED,
        RffiProtocol.ERR_BUFFER_TOO_SMALL,
        RffiProtocol.ERR_DISCONNECTED,
    )

    private fun vector(vararg hex: String): ByteArray =
        hex.joinToString("").filterNot(Char::isWhitespace).hexToByteArray()
}
