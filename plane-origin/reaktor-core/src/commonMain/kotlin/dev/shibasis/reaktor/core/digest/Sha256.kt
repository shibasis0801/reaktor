package dev.shibasis.reaktor.core.digest

/**
 * Synchronous, multiplatform FIPS 180-4 SHA-256 and RFC 2104 HMAC-SHA256 primitives.
 *
 * Uses platform-native acceleration where available (JVM `MessageDigest`) and a zero-dependency
 * pure-Kotlin implementation on portable targets (`android`, `ios`, `js`), ensuring byte-identical
 * digests synchronously across every target without pulling heavy cryptography libraries into
 * higher planes.
 */
object Sha256 {
    const val BLOCK_BYTES: Int = 64
    const val DIGEST_BYTES: Int = 32
    private const val HEX_DIGITS: String = "0123456789abcdef"

    private val K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    /** Streaming SHA-256 accumulator for incremental hashing without concatenating inputs. */
    class Hasher {
        private val h = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        private val block = ByteArray(BLOCK_BYTES)
        private val schedule = IntArray(64)
        private var blockLen = 0
        private var totalBits = 0L

        fun update(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Hasher {
            require(offset >= 0 && length >= 0 && offset + length <= data.size) {
                "Invalid slice offset=$offset length=$length for size=${data.size}"
            }
            if (length == 0) return this
            totalBits += length.toLong() * 8L
            var cursor = 0
            if (blockLen > 0) {
                val take = minOf(length, BLOCK_BYTES - blockLen)
                data.copyInto(block, blockLen, offset, offset + take)
                blockLen += take
                cursor += take
                if (blockLen == BLOCK_BYTES) {
                    compress(block, 0)
                    blockLen = 0
                }
            }
            while (cursor + BLOCK_BYTES <= length) {
                compress(data, offset + cursor)
                cursor += BLOCK_BYTES
            }
            if (cursor < length) {
                blockLen = length - cursor
                data.copyInto(block, 0, offset + cursor, offset + length)
            }
            return this
        }

        fun update(text: String): Hasher = update(text.encodeToByteArray())

        fun digest(): ByteArray {
            block[blockLen++] = 0x80.toByte()
            if (blockLen > 56) {
                block.fill(0, blockLen, BLOCK_BYTES)
                compress(block, 0)
                blockLen = 0
            }
            block.fill(0, blockLen, 56)
            for (i in 0 until 8) {
                block[56 + i] = ((totalBits ushr (56 - i * 8)) and 0xFFL).toByte()
            }
            compress(block, 0)
            val out = ByteArray(DIGEST_BYTES)
            for (i in 0 until 8) {
                val word = h[i]
                out[i * 4] = (word ushr 24).toByte()
                out[i * 4 + 1] = (word ushr 16).toByte()
                out[i * 4 + 2] = (word ushr 8).toByte()
                out[i * 4 + 3] = word.toByte()
            }
            return out
        }

        fun hex(): String = toLowerHex(digest())

        private fun compress(buf: ByteArray, off: Int) {
            for (i in 0 until 16) {
                val j = off + i * 4
                schedule[i] = ((buf[j].toInt() and 0xFF) shl 24) or
                    ((buf[j + 1].toInt() and 0xFF) shl 16) or
                    ((buf[j + 2].toInt() and 0xFF) shl 8) or
                    (buf[j + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = schedule[i - 15].rotateRight(7) xor schedule[i - 15].rotateRight(18) xor (schedule[i - 15] ushr 3)
                val s1 = schedule[i - 2].rotateRight(17) xor schedule[i - 2].rotateRight(19) xor (schedule[i - 2] ushr 10)
                schedule[i] = schedule[i - 16] + s0 + schedule[i - 7] + s1
            }
            var a = h[0]
            var b = h[1]
            var c = h[2]
            var d = h[3]
            var e = h[4]
            var f = h[5]
            var g = h[6]
            var hh = h[7]
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + K[i] + schedule[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                hh = g
                g = f
                f = e
                e = d + t1
                d = c
                c = b
                b = a
                a = t1 + t2
            }
            h[0] += a
            h[1] += b
            h[2] += c
            h[3] += d
            h[4] += e
            h[5] += f
            h[6] += g
            h[7] += hh
        }
    }

    fun digest(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid slice offset=$offset length=$length for size=${data.size}"
        }
        return platformSha256(data, offset, length)
    }

    fun digest(text: String): ByteArray = digest(text.encodeToByteArray())

    fun hex(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): String =
        toLowerHex(digest(data, offset, length))

    fun hex(text: String): String = hex(text.encodeToByteArray())

    fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val blockKey = ByteArray(BLOCK_BYTES)
        val normalized = if (key.size > BLOCK_BYTES) digest(key) else key
        normalized.copyInto(blockKey)
        val innerPad = ByteArray(BLOCK_BYTES) { i -> (blockKey[i].toInt() xor 0x36).toByte() }
        val outerPad = ByteArray(BLOCK_BYTES) { i -> (blockKey[i].toInt() xor 0x5c).toByte() }
        val inner = Hasher().update(innerPad).update(message).digest()
        return Hasher().update(outerPad).update(inner).digest()
    }

    fun hmacHex(key: ByteArray, message: ByteArray): String = toLowerHex(hmac(key, message))

    fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[value ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
        }
        return chars.concatToString()
    }

    fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean {
        if (left.size != right.size) return false
        var diff = 0
        for (i in left.indices) {
            diff = diff or (left[i].toInt() xor right[i].toInt())
        }
        return diff == 0
    }

    fun constantTimeEquals(left: String, right: String): Boolean =
        constantTimeEquals(left.encodeToByteArray(), right.encodeToByteArray())

    internal fun softwareDigest(data: ByteArray, offset: Int, length: Int): ByteArray =
        Hasher().update(data, offset, length).digest()
}

internal expect fun platformSha256(data: ByteArray, offset: Int, length: Int): ByteArray
