package dev.shibasis.reaktor.struct.crypto

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.StructSpec

object Sha256 {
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

    private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

    private class State {
        val h = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        val block = ByteArray(64)
        var blockLen = 0
        var totalBits = 0L
        val w = IntArray(64)

        fun compress(p: ByteArray, off: Int) {
            for (i in 0 until 16) {
                val j = off + i * 4
                w[i] = ((p[j].toInt() and 0xFF) shl 24) or
                    ((p[j + 1].toInt() and 0xFF) shl 16) or
                    ((p[j + 2].toInt() and 0xFF) shl 8) or
                    (p[j + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = rotr(w[i - 15], 7) xor rotr(w[i - 15], 18) xor (w[i - 15] ushr 3)
                val s1 = rotr(w[i - 2], 17) xor rotr(w[i - 2], 19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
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
                val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + K[i] + w[i]
                val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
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

        fun update(data: ByteArray, off: Int, len: Int) {
            totalBits += len.toLong() * 8L
            var i = 0
            if (blockLen > 0) {
                val take = minOf(len, 64 - blockLen)
                data.copyInto(block, blockLen, off, off + take)
                blockLen += take
                i += take
                if (blockLen == 64) {
                    compress(block, 0)
                    blockLen = 0
                }
            }
            while (i + 64 <= len) {
                compress(data, off + i)
                i += 64
            }
            if (i < len) {
                blockLen = len - i
                data.copyInto(block, 0, off + i, off + len)
            }
        }

        fun digest(): ByteArray {
            block[blockLen++] = 0x80.toByte()
            if (blockLen > 56) {
                block.fill(0, blockLen, 64)
                compress(block, 0)
                blockLen = 0
            }
            block.fill(0, blockLen, 56)
            for (i in 0 until 8) {
                block[56 + i] = ((totalBits ushr (56 - i * 8)) and 0xFFL).toByte()
            }
            compress(block, 0)
            val out = ByteArray(32)
            for (i in 0 until 8) {
                out[i * 4 + 0] = ((h[i] ushr 24) and 0xFF).toByte()
                out[i * 4 + 1] = ((h[i] ushr 16) and 0xFF).toByte()
                out[i * 4 + 2] = ((h[i] ushr 8) and 0xFF).toByte()
                out[i * 4 + 3] = (h[i] and 0xFF).toByte()
            }
            return out
        }
    }

    fun hash(data: ByteArray, off: Int = 0, len: Int = data.size - off): ByteArray =
        platformSha256(data, off, len)

    internal fun softwareHash(data: ByteArray, off: Int = 0, len: Int = data.size - off): ByteArray {
        val st = State()
        st.update(data, off, len)
        return st.digest()
    }

    fun hex(data: ByteArray, off: Int = 0, len: Int = data.size - off): String {
        val d = hash(data, off, len)
        val hex = "0123456789abcdef"
        val chars = CharArray(64)
        for (i in 0 until 32) {
            val v = d[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return chars.concatToString()
    }

    fun u64Le(data: ByteArray): Long = LittleEndianOps.getI64(hash(data), 0)

    fun blockDigest128(image: ByteArray, len: Int = image.size): ByteArray =
        platformBlockDigest128(image, len)

    internal fun softwareBlockDigest128(image: ByteArray, len: Int = image.size): ByteArray {
        val st = State()
        val zeros = ByteArray(16)
        if (len >= StructSpec.HDR_SIZE_BYTES) {
            st.update(image, 0, StructSpec.HDR_OFF_DIGEST)
            st.update(zeros, 0, 16)
            if (len > StructSpec.HDR_SIZE_BYTES) {
                st.update(image, StructSpec.HDR_SIZE_BYTES, len - StructSpec.HDR_SIZE_BYTES)
            }
        } else {
            st.update(image, 0, len)
        }
        return st.digest().copyOfRange(0, 16)
    }
}

internal expect fun platformSha256(data: ByteArray, off: Int, len: Int): ByteArray
internal expect fun platformBlockDigest128(image: ByteArray, len: Int): ByteArray
