package dev.shibasis.reaktor.devtools

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault

@OptIn(ExperimentalForeignApi::class)
internal actual fun secureRandomBytes(length: Int): ByteArray {
    require(length > 0) { "Entropy length must be positive: $length" }
    val out = ByteArray(length)
    val status = out.usePinned { pinned ->
        SecRandomCopyBytes(kSecRandomDefault, length.toULong(), pinned.addressOf(0))
    }
    if (status != errSecSuccess) {
        throw EntropyUnavailableException("Darwin SecRandomCopyBytes failed with status $status")
    }
    return out
}

/**
 * Darwin verifier hook; apps can optionally override Ed25519 verification before falling back to
 * `reaktor-crypto`'s CryptoKit Ed25519 verifier.
 */
object DarwinEd25519Bridge {
    var verifier: ((publicKey: ByteArray, message: ByteArray, signature: ByteArray) -> Boolean)? = null
}

internal actual fun verifyEd25519SignatureSync(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
): Boolean = DarwinEd25519Bridge.verifier?.invoke(publicKey, message, signature)
    ?: runBlocking { verifyEd25519Signature(publicKey, message, signature) }
