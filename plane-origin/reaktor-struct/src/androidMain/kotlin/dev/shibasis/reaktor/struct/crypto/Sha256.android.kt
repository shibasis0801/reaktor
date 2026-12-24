package dev.shibasis.reaktor.struct.crypto

import dev.shibasis.reaktor.struct.spec.StructSpec
import java.security.MessageDigest

private val ZERO_16 = ByteArray(16)

private val SHA256_CACHE: ThreadLocal<MessageDigest> = ThreadLocal.withInitial {
    MessageDigest.getInstance("SHA-256")
}

private fun threadDigest(): MessageDigest = SHA256_CACHE.get()!!.apply { reset() }

internal actual fun platformSha256(data: ByteArray, off: Int, len: Int): ByteArray {
    val md = threadDigest()
    if (len > 0) md.update(data, off, len)
    return md.digest()
}

internal actual fun platformBlockDigest128(image: ByteArray, len: Int): ByteArray {
    val md = threadDigest()
    if (len >= StructSpec.HDR_SIZE_BYTES) {
        md.update(image, 0, StructSpec.HDR_OFF_DIGEST)
        md.update(ZERO_16, 0, 16)
        if (len > StructSpec.HDR_SIZE_BYTES) {
            md.update(image, StructSpec.HDR_SIZE_BYTES, len - StructSpec.HDR_SIZE_BYTES)
        }
    } else if (len > 0) {
        md.update(image, 0, len)
    }
    return md.digest().copyOfRange(0, 16)
}
