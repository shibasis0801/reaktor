package dev.shibasis.reaktor.devtools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Developer / team signing key used by desktop workbenches and CLIs to authenticate against
 * [DevToolsMode.ReleaseSafe] agents and sign wake requests.
 *
 * The private key MUST live outside the mobile app binary (for example in a private workspace
 * `config/devtools/release-devtools.key.json` file or `~/.reaktor/devtools/release-devtools.key.json`).
 * Only the corresponding 32-byte public key is embedded in release apps.
 */
data class DevToolsSigningKey(
    val keyId: String,
    val algorithm: String = AuthPublicKey.Ed25519,
    val privateKeyBytes: ByteArray,
    val publicKeyBytes: ByteArray = ByteArray(0),
) {
    /** Signs a per-connection [CarrierFrame.AuthChallenge] for [AgentAttachment]. */
    fun signChallenge(challenge: CarrierFrame.AuthChallenge): CarrierFrame.AuthResponse {
        val payload = DevToolsAuthenticator.canonicalChallengePayload(challenge).encodeToByteArray()
        return CarrierFrame.AuthResponse(
            keyId = keyId,
            signatureHex = signBytes(payload).toHex(),
        )
    }

    /** Signs a time-bounded wake request for [applicationId] at [timestampMillis]. */
    fun signWake(applicationId: String, timestampMillis: Long = System.currentTimeMillis()): SignedWakeToken {
        val payload = DevToolsAuthenticator.canonicalWakePayload(applicationId, timestampMillis).encodeToByteArray()
        return SignedWakeToken(
            applicationId = applicationId,
            timestampMillis = timestampMillis,
            keyId = keyId,
            signatureHex = signBytes(payload).toHex(),
        )
    }

    fun signBytes(message: ByteArray): ByteArray = when (algorithm.lowercase()) {
        AuthPublicKey.Ed25519 -> {
            val pkcs8 = if (privateKeyBytes.size == 32) Ed25519Pkcs8Prefix + privateKeyBytes else privateKeyBytes
            val key = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(key)
            signer.update(message)
            signer.sign()
        }
        AuthPublicKey.HmacSha256 -> DevToolsSha256.hmacSha256(privateKeyBytes, message)
        else -> error("Unsupported DevTools signing algorithm: $algorithm")
    }

    fun asPublicKey(): AuthPublicKey? =
        publicKeyBytes.takeIf { it.isNotEmpty() }?.let { AuthPublicKey(keyId, algorithm, it) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DevToolsSigningKey) return false
        return keyId == other.keyId &&
            algorithm == other.algorithm &&
            privateKeyBytes.contentEquals(other.privateKeyBytes) &&
            publicKeyBytes.contentEquals(other.publicKeyBytes)
    }

    override fun hashCode(): Int {
        var r = keyId.hashCode()
        r = 31 * r + algorithm.hashCode()
        r = 31 * r + privateKeyBytes.contentHashCode()
        r = 31 * r + publicKeyBytes.contentHashCode()
        return r
    }

    override fun toString(): String = "DevToolsSigningKey(keyId=$keyId, algorithm=$algorithm)"

    companion object {
        const val EnvKeyFile: String = "REAKTOR_DEVTOOLS_KEY_FILE"
        const val DefaultRelativeKeyPath: String = "config/devtools/release-devtools.key.json"
        const val DefaultRelativePubPath: String = "config/devtools/release-devtools.pub.json"

        // RFC 8410 PKCS#8 DER header for a raw 32-byte Ed25519 private key seed
        private val Ed25519Pkcs8Prefix = byteArrayOf(
            0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
            0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        )

        private val keyJson = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class KeyFilePayload(
            val keyId: String,
            val algorithm: String = AuthPublicKey.Ed25519,
            val privateKeyHex: String,
            val publicKeyHex: String = "",
        )

        fun loadFromFile(file: File): DevToolsSigningKey {
            val parsed = keyJson.decodeFromString<KeyFilePayload>(file.readText())
            val priv = parsed.privateKeyHex.trim().fromHexOrNull()
                ?: error("Invalid privateKeyHex in ${file.name}")
            val pub = parsed.publicKeyHex.trim().takeIf { it.isNotEmpty() }?.fromHexOrNull() ?: ByteArray(0)
            return DevToolsSigningKey(
                keyId = parsed.keyId.trim(),
                algorithm = parsed.algorithm.trim().ifEmpty { AuthPublicKey.Ed25519 },
                privateKeyBytes = priv,
                publicKeyBytes = pub,
            )
        }

        /**
         * Discovers a team/developer signing key file without hardcoding machine paths:
         * 1. Explicit [EnvKeyFile] environment variable
         * 2. Walking upward (up to 4 parents) from each directory in [searchRoots] looking for [DefaultRelativeKeyPath]
         * 3. User home fallback `~/.reaktor/devtools/release-devtools.key.json`
         */
        fun discover(
            searchRoots: List<File> = listOfNotNull(
                System.getProperty("user.dir")?.let(::File),
            ),
            envKeyFile: String? = System.getenv(EnvKeyFile),
            homeDir: File? = System.getProperty("user.home")?.let(::File),
        ): DevToolsSigningKey? = discoverFile(searchRoots, envKeyFile, homeDir)?.let { file ->
            runCatching { loadFromFile(file) }.getOrNull()
        }

        fun discoverFile(
            searchRoots: List<File> = listOfNotNull(
                System.getProperty("user.dir")?.let(::File),
            ),
            envKeyFile: String? = System.getenv(EnvKeyFile),
            homeDir: File? = System.getProperty("user.home")?.let(::File),
        ): File? {
            if (!envKeyFile.isNullOrBlank()) {
                val explicit = File(envKeyFile)
                if (explicit.isFile) return explicit
            }
            for (root in searchRoots) {
                var current: File? = runCatching { root.canonicalFile }.getOrDefault(root)
                var depth = 0
                while (current != null && depth <= 4) {
                    val candidate = File(current, DefaultRelativeKeyPath)
                    if (candidate.isFile) return candidate
                    current = current.parentFile
                    depth++
                }
            }
            if (homeDir != null) {
                val userKey = File(homeDir, ".reaktor/devtools/release-devtools.key.json")
                if (userKey.isFile) return userKey
            }
            return null
        }
    }
}

/** Signed wake payload emitted by [DevToolsSigningKey.signWake] for Android broadcast or iOS URL wake. */
data class SignedWakeToken(
    val applicationId: String,
    val timestampMillis: Long,
    val keyId: String,
    val signatureHex: String,
) {
    fun toDeepLink(scheme: String): String =
        "$scheme://devtools/wake?ts=$timestampMillis&keyId=$keyId&sig=$signatureHex"
}
