package dev.shibasis.reaktor.core.digest

import java.security.MessageDigest

internal actual fun platformSha256(data: ByteArray, offset: Int, length: Int): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(data, offset, length)
    return md.digest()
}
