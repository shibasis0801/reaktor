package dev.shibasis.reaktor.remote.protocol

internal object WireBytes {
    fun checkRange(bytes: ByteArray, offset: Int, length: Int) {
        require(length >= 0 && offset >= 0 && offset <= bytes.size - length) { "Invalid wire slice" }
    }

    fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)

    fun i32(bytes: ByteArray, offset: Int): Int =
        u16(bytes, offset) or (u16(bytes, offset + 2) shl 16)

    fun u32(bytes: ByteArray, offset: Int): Long = i32(bytes, offset).toLong() and 0xFFFFFFFFL

    fun i64(bytes: ByteArray, offset: Int): Long = u32(bytes, offset) or (u32(bytes, offset + 4) shl 32)

    fun put16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    fun put32(bytes: ByteArray, offset: Int, value: Int) {
        put16(bytes, offset, value)
        put16(bytes, offset + 2, value ushr 16)
    }

    fun put64(bytes: ByteArray, offset: Int, value: Long) {
        put32(bytes, offset, value.toInt())
        put32(bytes, offset + 4, (value ushr 32).toInt())
    }
}
