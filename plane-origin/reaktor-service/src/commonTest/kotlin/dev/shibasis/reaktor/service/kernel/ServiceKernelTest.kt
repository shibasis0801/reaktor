package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.failureOf
import dev.shibasis.reaktor.service.contract.fnv1a32
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ServiceKernelTest {
    private val pure = ServiceKernel.select(KernelBackend.PureKotlin)
    private val selected = ServiceKernel.select()

    @Test
    fun knownTextsHashToTheFnvReferenceValues() {
        assertEquals(0x811C9DC5u, fnv1a32(""))
        assertEquals(0xE40C292Cu, fnv1a32("a"))
        assertEquals(0xBF9CF968u, fnv1a32("foobar"))
    }

    @Test
    fun aStringHashesAsItsUtf8Bytes() {
        TEXTS.forEach { text ->
            val bytes = text.encodeToByteArray()
            assertContentEquals(bytes, text.utf8(), text)
            listOf(pure, selected).forEach { core -> assertEquals(core.opId(bytes), core.opId(text), text) }
        }
    }

    @Test
    fun asciiIdsMatchTheOlderUtf16Hash() {
        val random = Random(seed = 0x5E2C)
        repeat(times = 500) {
            val text = CharArray(random.nextInt(0, 40)) { Char(random.nextInt(0x20, 0x7F)) }.concatToString()
            assertEquals(utf16Fnv(text), fnv1a32(text), text)
        }
    }

    @Test
    fun aLoneSurrogateHashesAsTheReplacementCharacter() {
        assertEquals(fnv1a32("a�b"), fnv1a32("a\uD800b"))
        assertEquals(fnv1a32("�"), fnv1a32("\uDC00"))
        assertEquals(fnv1a32("x�"), fnv1a32("x\uD83D"))
        assertEquals(fnv1a32("��"), fnv1a32("\uDC00\uD800"))
        assertContentEquals(bytes(0xEF, 0xBF, 0xBD), "\uD800".utf8())
        assertEquals(pure.opId("\uD83D"), selected.opId("\uD83D"))
    }

    @Test
    fun malformedUtf8HasNoId() {
        MALFORMED.forEach { malformed ->
            assertFailsWith<IllegalArgumentException> { pure.opId(malformed) }
            assertFailsWith<IllegalArgumentException> { selected.opId(malformed) }
        }
        assertEquals(pure.opId(bytes(0xF4, 0x8F, 0xBF, 0xBF)), selected.opId(bytes(0xF4, 0x8F, 0xBF, 0xBF)))
    }

    @Test
    fun statusesClassifyAsTheSpecSays() {
        val expected = mapOf(
            204 to CallOutcome.Success,
            404 to CallOutcome.Rejection,
            408 to CallOutcome.Failure,
            429 to CallOutcome.Failure,
            501 to CallOutcome.Failure,
            503 to CallOutcome.Failure,
            500 to CallOutcome.Unknown,
            -1 to CallOutcome.Unknown,
        )
        expected.forEach { (status, outcome) -> assertEquals(outcome, selected.classify(status), "$status") }
        assertIs<Unavailable>(failureOf(503, null, "probe"))
        assertIs<Unavailable>(failureOf(408, null, "probe"))
        assertIs<Rejected>(failureOf(404, null, "probe"))
        assertIs<OutcomeUnknown>(failureOf(500, null, "probe"))
        assertIs<OutcomeUnknown>(failureOf(204, null, "probe"))
    }

    @Test
    fun onlyUnavailableAndUnknownCallsMayRepeat() {
        listOf(pure, selected).forEach { core ->
            assertTrue(core.mayRetry(FailureKind.Unavailable, 503, notExecuted = true, retriable = false))
            assertFalse(core.mayRetry(FailureKind.Unavailable, 501, notExecuted = true, retriable = true))
            assertFalse(core.mayRetry(FailureKind.Unavailable, 503, notExecuted = false, retriable = false))
            assertTrue(core.mayRetry(FailureKind.OutcomeUnknown, 504, notExecuted = false, retriable = true))
            assertFalse(core.mayRetry(FailureKind.OutcomeUnknown, 504, notExecuted = true, retriable = false))
            assertFalse(core.mayRetry(FailureKind.Rejected, 409, notExecuted = true, retriable = true))
            assertFalse(core.mayRetry(FailureKind.ContractDrift, 502, notExecuted = true, retriable = true))
        }
    }

    @Test
    fun aReadExposureAdmitsExactlyTheRetriableEffects() {
        Effect.entries.forEach { effect -> assertEquals(effect.retriable, McpExposure.Read.admits(effect), "$effect") }
    }

    @Test
    fun visibilityFollowsTheExposure() {
        val seen = McpExposure.entries.flatMap { exposure -> Effect.entries.map { exposure.visibility(it) } }
        assertEquals(15, seen.count { it == McpVisibility.Refused })
        assertEquals(9, seen.count { it == McpVisibility.Callable })
        assertEquals(12, seen.count { it == McpVisibility.Confirmed })
        assertEquals(12, seen.count { it == McpVisibility.Unlisted })
        assertEquals(McpVisibility.Refused, McpExposure.Act.visibility(Effect.CredentialWrite))
        assertEquals(McpVisibility.Callable, McpExposure.Act.visibility(Effect.SourceWrite))
    }

    private companion object {
        val TEXTS = listOf(
            "",
            "logs.tail",
            "test.fast.echo@1/ping",
            "café@1/menü",
            "日本語@3/検索",
            "chat@1/send 😀",
            "\u0080߿ࠀ퟿￿𐀀􏿿",
        )

        val MALFORMED = listOf(
            bytes(0xC0, 0x80),
            bytes(0xE0, 0x9F, 0xBF),
            bytes(0xED, 0xA0, 0x80),
            bytes(0xF4, 0x90, 0x80, 0x80),
            bytes(0xF5, 0x80, 0x80, 0x80),
            bytes(0x80),
            bytes(0xE2, 0x82),
            bytes(0xC2, 0x41),
        )

        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        fun utf16Fnv(text: String): UInt =
            text.fold(0x811C9DC5u) { hash, char -> (hash xor char.code.toUInt()) * 0x01000193u }
    }
}
