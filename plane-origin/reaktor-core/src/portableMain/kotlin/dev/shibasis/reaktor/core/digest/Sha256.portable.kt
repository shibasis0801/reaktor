package dev.shibasis.reaktor.core.digest

internal actual fun platformSha256(data: ByteArray, offset: Int, length: Int): ByteArray =
    Sha256.softwareDigest(data, offset, length)
