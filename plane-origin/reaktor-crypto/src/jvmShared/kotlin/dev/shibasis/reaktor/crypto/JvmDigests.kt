package dev.shibasis.reaktor.crypto

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Synchronous SHA-256 helpers for JVM/Android code replacing copy-pasted
 * `MessageDigest.getInstance("SHA-256")` + hex-formatting loops.
 */
object JvmDigests {
    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance(SHA_256).digest(bytes)

    fun sha256Hex(bytes: ByteArray): String =
        sha256(bytes).toLowerHex()

    fun sha256Hex(text: String): String =
        sha256Hex(text.encodeToByteArray())

    fun sha512(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance(SHA_512).digest(bytes)

    fun sha512Hex(bytes: ByteArray): String =
        sha512(bytes).toLowerHex()

    fun sha512Hex(text: String): String =
        sha512Hex(text.encodeToByteArray())

    fun sha256Hex(file: Path): String {
        val digest = MessageDigest.getInstance(SHA_256)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        Files.newInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toLowerHex()
    }

    private const val SHA_256 = "SHA-256"
    private const val SHA_512 = "SHA-512"
    private const val STREAM_BUFFER_BYTES = 8_192
}
