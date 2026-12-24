package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.crypto.Utf8Validator
import kotlin.test.Test
import kotlin.test.assertEquals

class CryptoAndUtf8Test {

    @Test
    fun sha256AndUtf8MatchRfcVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc".encodeToByteArray()),
        )
        val validUtf8 = "Hello ✓ 🚀 ASCII".encodeToByteArray()
        assertEquals(-1, Utf8Validator.findInvalidOffset(validUtf8, 0, validUtf8.size))
        assertEquals(0, Utf8Validator.findInvalidOffset(byteArrayOf(0xC0.toByte(), 0xAF.toByte()), 0, 2))
        assertEquals(
            2,
            Utf8Validator.findInvalidOffset(
                byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
                0,
                5,
            ),
        )
    }
}
