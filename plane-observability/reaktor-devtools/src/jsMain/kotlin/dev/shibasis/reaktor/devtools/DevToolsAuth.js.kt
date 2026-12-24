package dev.shibasis.reaktor.devtools

internal actual fun secureRandomBytes(length: Int): ByteArray {
    require(length > 0) { "Entropy length must be positive: $length" }
    return runCatching {
        val crypto = js("globalThis.crypto")
        check(crypto != null && jsTypeOf(crypto.getRandomValues) == "function") {
            "Web Crypto getRandomValues is unavailable"
        }
        val out = ByteArray(length)
        val arr = js("new Uint8Array(length)")
        crypto.getRandomValues(arr)
        for (i in 0 until length) out[i] = (arr[i] as Int).toByte()
        out
    }.getOrElse { failure ->
        throw EntropyUnavailableException("Web Crypto getRandomValues failed", failure)
    }
}

/**
 * Browser WebCrypto Ed25519 verification is asynchronous; callers on JS use suspending
 * [DevToolsAuthenticator.verify] or [DevToolsAuthenticator.verifyWakeAsync].
 */
internal actual fun verifyEd25519SignatureSync(
    publicKey: ByteArray,
    message: ByteArray,
    signature: ByteArray,
): Boolean = false
