package dev.shibasis.reaktor.crypto

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DigestsTest {
    @Test
    fun sha256HexMatchesStandardTestVector() = runTest {
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(expected, crypto().sha256Hex("abc"))
        assertEquals(expected, crypto().sha256Hex("abc".encodeToByteArray()))
    }
}
