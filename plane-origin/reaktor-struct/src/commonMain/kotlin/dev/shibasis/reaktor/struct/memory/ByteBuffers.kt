package dev.shibasis.reaktor.struct.memory

internal fun alignUpInt(v: Int, a: Int): Int = (v + (a - 1)) and (a - 1).inv()
internal fun alignUpLong(v: Long, a: Long): Long = (v + (a - 1L)) and (a - 1L).inv()

internal fun alignToPow2(a: Int): Int {
    var p = 0
    while ((1 shl p) < a && p < 6) p++
    return p
}

/**
 * Zero-allocation unsigned UTF-8 lexicographical comparison directly over UTF-16 [String]s.
 * Exact for all valid Unicode strings: UTF-8 byte order equals Unicode scalar order, which
 * matches UTF-16 code-unit order except that surrogates (`0xD800..0xDFFF`, encoding U+10000+)
 * sort after `0xE000..0xFFFF`.
 */
fun compareUnsignedUtf8(a: String, b: String): Int {
    val n = minOf(a.length, b.length)
    for (i in 0 until n) {
        val ca = a[i].code
        val cb = b[i].code
        if (ca != cb) {
            val ka = if (ca in 0xD800..0xDFFF) ca + 0x2800 else ca
            val kb = if (cb in 0xD800..0xDFFF) cb + 0x2800 else cb
            return ka - kb
        }
    }
    return a.length - b.length
}

internal fun bytesAllZero(buf: ByteArray, off: Int, len: Int): Boolean {
    var i = 0
    while (i < len) {
        if (buf[off + i].toInt() != 0) return false
        i++
    }
    return true
}

internal class ByteArrayBuilder(initialCap: Int = 128) {
    private var buf = ByteArray(maxOf(16, initialCap))
    private var len = 0

    private fun ensure(add: Int) {
        if (len + add <= buf.size) return
        var cap = buf.size
        while (cap < len + add) cap *= 2
        buf = buf.copyOf(cap)
    }

    fun appendU8(v: Int) {
        ensure(1)
        buf[len++] = (v and 0xFF).toByte()
    }
    fun appendU16(v: Int) {
        ensure(2)
        LittleEndianOps.putU16(buf, len, v)
        len += 2
    }
    fun appendI32(v: Int) {
        ensure(4)
        LittleEndianOps.putI32(buf, len, v)
        len += 4
    }
    fun appendBytes(b: ByteArray) {
        ensure(b.size)
        b.copyInto(buf, len)
        len += b.size
    }
    fun toByteArray(): ByteArray = buf.copyOf(len)
}
