package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.runBlocking
import java.security.SecureRandom

private val csprng by lazy { SecureRandom() }

internal actual fun secureRandomBytes(length: Int): ByteArray = readJvmEntropy(length) { csprng.nextBytes(it) }

internal fun readJvmEntropy(length: Int, fill: (ByteArray) -> Unit): ByteArray {
    require(length > 0) { "Entropy length must be positive: $length" }
    val bytes = ByteArray(length)
    runCatching { fill(bytes) }.onFailure { failure ->
        throw EntropyUnavailableException("JVM SecureRandom failed to produce entropy", failure)
    }
    return bytes
}

internal actual fun verifyEd25519SignatureSync(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
): Boolean = runBlocking { verifyEd25519Signature(publicKey, message, signature) }
