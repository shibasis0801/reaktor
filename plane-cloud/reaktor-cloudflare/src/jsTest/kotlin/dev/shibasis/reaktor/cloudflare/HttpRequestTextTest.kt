package dev.shibasis.reaktor.cloudflare

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.text.CharacterCodingException

class HttpRequestTextTest {
    @Test fun decodesSplitMultibyteCharactersAndPreservesTheBomAtTheExactByteLimit() = runTest {
        val text = "\uFEFFA€🤝"
        val bytes = text.encodeToByteArray()
        val request = streamed(
            bytes.copyOfRange(0, 2),
            bytes.copyOfRange(2, 6),
            bytes.copyOfRange(6, 9),
            bytes.copyOfRange(9, bytes.size),
        )
        assertEquals(text, request.text(bytes.size))
        assertFalse(request.body.locked.unsafeCast<Boolean>())
    }

    @Test fun rejectsTheOversizedChunkBeforeDecodingIt() = runTest {
        val request = streamed(byteArrayOf(0xff.toByte()), byteArrayOf(0xff.toByte(), 0xff.toByte()))
        val failure = assertFailsWith<IllegalArgumentException> { request.text(2) }
        assertEquals("Request body exceeds its limit", failure.message)
        assertFalse(request.body.locked.unsafeCast<Boolean>())
    }

    @Test fun rejectsMalformedAndTruncatedUtf8AndReleasesTheReader() = runTest {
        val malformed = streamed(byteArrayOf(0xc2.toByte()), byteArrayOf(0x20))
        val truncated = streamed(byteArrayOf(0xe2.toByte(), 0x82.toByte()))
        for (request in listOf(malformed, truncated)) {
            assertFailsWith<CharacterCodingException> { request.text(2) }
            assertFalse(request.body.locked.unsafeCast<Boolean>())
        }
    }

    @Test fun requestsWithoutBodiesReturnEmptyText() = runTest {
        val raw = js("new Request('https://example.invalid')").unsafeCast<RawWorkerRequest>()
        assertEquals("", CloudflareHttpRequest(raw).text(1))
    }

    private fun streamed(vararg chunks: ByteArray): CloudflareHttpRequest {
        val body = js("new ReadableStream({start(controller) { for (const chunk of chunks) controller.enqueue(new Uint8Array(chunk)); controller.close(); }})")
        val raw = js("new Request('https://example.invalid', {method:'POST', body:body, duplex:'half'})").unsafeCast<RawWorkerRequest>()
        return CloudflareHttpRequest(raw)
    }
}
