package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DigestParityTest {
    @Test
    fun synchronousAndPortableDigestsUseTheSameBytes() = runTest {
        val content = ByteArray(8_193) { it.toByte() }
        assertEquals(JvmDigests.sha256Hex(content), crypto().sha256Hex(content))
        assertEquals(JvmDigests.sha512Hex(content), crypto().sha512Hex(content))
        val text = "prefix\u0000π日本"
        assertEquals(JvmDigests.sha256Hex(text), crypto().sha256Hex(text))
    }
}
