package dev.shibasis.reaktor.crypto

private const val HEX_CHARS = "0123456789abcdef"

/** Encodes raw bytes as lowercase hexadecimal. */
fun ByteArray.toLowerHex(): String {
    val chars = CharArray(size * 2)
    for (index in indices) {
        val unsigned = this[index].toInt() and BYTE_MASK
        chars[index * 2] = HEX_CHARS[unsigned ushr HEX_SHIFT]
        chars[index * 2 + 1] = HEX_CHARS[unsigned and NIBBLE_MASK]
    }
    return chars.concatToString()
}

/** Computes lowercase hex SHA-256 over [bytes]. */
suspend fun Crypto.sha256Hex(bytes: ByteArray): String = sha256(bytes).toLowerHex()

/** Computes lowercase hex SHA-256 over UTF-8 [text]. */
suspend fun Crypto.sha256Hex(text: String): String = sha256(text.encodeToByteArray()).toLowerHex()

/** Computes lowercase hex SHA-512 over [bytes]. */
suspend fun Crypto.sha512Hex(bytes: ByteArray): String = sha512(bytes).toLowerHex()

/** Computes lowercase hex SHA-512 over UTF-8 [text]. */
suspend fun Crypto.sha512Hex(text: String): String = sha512(text.encodeToByteArray()).toLowerHex()

private const val BYTE_MASK: Int = 0xFF
private const val NIBBLE_MASK: Int = 0x0F
private const val HEX_SHIFT: Int = 4
