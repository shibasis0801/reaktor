package dev.shibasis.reaktor.security

internal actual object SecurityEngineFactory {
    actual fun create(policy: EnginePolicy, suite: MlsCipherSuiteId): SecurityEngine =
        WasmSecurityEngine.create(policy, suite)
    actual fun restore(snapshot: ByteArray, policy: EnginePolicy): SecurityEngine =
        WasmSecurityEngine.restore(snapshot, policy)
    actual fun keyRing(encoded: ByteArray, policy: EnginePolicy): EngineKeyRing =
        WasmSecurityEngine.keyRing(encoded, policy)
    actual fun sealAttachment(plaintext: ByteArray): SealedAttachment =
        WasmSecurityEngine.sealAttachment(plaintext)
    actual fun openAttachment(key: ByteArray, digest: ByteArray, ciphertext: ByteArray): ByteArray =
        WasmSecurityEngine.openAttachment(key, digest, ciphertext)
    actual fun storageKey(): ByteArray =
        WasmSecurityEngine.storageKey()
    actual fun sealStorage(key: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        WasmSecurityEngine.sealStorage(key, aad, plaintext)
    actual fun openStorage(key: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray =
        WasmSecurityEngine.openStorage(key, aad, ciphertext)
}
