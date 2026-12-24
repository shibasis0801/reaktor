package dev.shibasis.reaktor.core.digest

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sha256Test {
    @Test
    fun matchesNistFips180Vectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hex("abc"),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
    }

    @Test
    fun streamingHasherMatchesOneShotAndSoftwareDigestAcrossBoundaries() {
        val sizes = listOf(0, 1, 55, 56, 57, 63, 64, 65, 128, 1024)
        for (size in sizes) {
            val payload = ByteArray(size) { ((it * 31 + 7) and 0xFF).toByte() }
            val expected = Sha256.digest(payload)
            val software = Sha256.softwareDigest(payload, 0, payload.size)
            assertContentEquals(expected, software, "software mismatch for size=$size")

            val hasher = Sha256.Hasher()
            var offset = 0
            var step = 1
            while (offset < payload.size) {
                val len = minOf(step, payload.size - offset)
                hasher.update(payload, offset, len)
                offset += len
                step = (step * 3) % 71 + 1
            }
            assertContentEquals(expected, hasher.digest(), "streaming mismatch for size=$size")
        }
    }

    @Test
    fun matchesRfc4231HmacSha256Vectors() {
        // RFC 4231 Test Case 1
        val key1 = ByteArray(20) { 0x0b }
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            Sha256.hmacHex(key1, "Hi There".encodeToByteArray()),
        )
        // RFC 4231 Test Case 2
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            Sha256.hmacHex("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()),
        )
        // RFC 4231 Test Case 6 (key longer than 64-byte block size)
        val longKey = ByteArray(131) { 0xaa.toByte() }
        assertEquals(
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
            Sha256.hmacHex(
                longKey,
                "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray(),
            ),
        )
    }

    @Test
    fun constantTimeEqualsChecksBytesAndStrings() {
        assertTrue(Sha256.constantTimeEquals("abc", "abc"))
        assertFalse(Sha256.constantTimeEquals("abc", "abd"))
        assertFalse(Sha256.constantTimeEquals("abc", "ab"))
    }
}
