package dev.shibasis.reaktor.struct.crypto

internal actual fun platformSha256(data: ByteArray, off: Int, len: Int): ByteArray =
    Sha256.softwareHash(data, off, len)

internal actual fun platformBlockDigest128(image: ByteArray, len: Int): ByteArray =
    Sha256.softwareBlockDigest128(image, len)
