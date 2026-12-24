package dev.shibasis.reaktor.code

import dev.shibasis.reaktor.core.digest.Sha256
import kotlinx.serialization.Serializable

/**
 * Inputs defining a deterministic ABI-keyed index layer.
 *
 * Downstream layers depend on upstream modules solely via [upstreamAbiDigests], so body-only edits
 * in an upstream module keep downstream [LayerKey] values unchanged while public ABI edits cascade.
 */
@Serializable
data class LayerKeyInput(
    val provider: String,
    val toolchainDigest: String,
    val platformFamily: String,
    val target: String,
    val moduleSpecWithoutSources: String,
    val sourceDigests: Map<String, String>,
    val upstreamAbiDigests: List<String> = emptyList(),
) {
    init {
        require(provider.isNotBlank() && provider.length <= 256) { "Layer provider must be non-blank" }
        require(SHA256_HEX_REGEX.matches(toolchainDigest)) { "toolchainDigest must be a 64-char SHA-256 hex digest" }
        require(platformFamily.isNotBlank() && platformFamily.length <= 64) { "platformFamily must be non-blank" }
        require(target.isNotBlank() && target.length <= 1024) { "target must be non-blank" }
        require(sourceDigests.values.all { SHA256_HEX_REGEX.matches(it) }) {
            "All sourceDigests must be 64-char lowercase SHA-256 hex digests"
        }
        require(upstreamAbiDigests.all { SHA256_HEX_REGEX.matches(it) }) {
            "All upstreamAbiDigests must be 64-char lowercase SHA-256 hex digests"
        }
    }
}

@Serializable
data class LayerKey(val hex: String) {
    init {
        require(SHA256_HEX_REGEX.matches(hex)) { "LayerKey must be a 64-char lowercase SHA-256 hex digest" }
    }

    override fun toString(): String = hex

    companion object {
        private const val SCHEMA_TAG = "reaktor-layer-key-v1"
        private const val ABI_TAG = "reaktor-module-abi-v1"

        fun compute(input: LayerKeyInput): LayerKey {
            val fields = ArrayList<String>(8 + input.sourceDigests.size * 2 + input.upstreamAbiDigests.size)
            fields.add(SCHEMA_TAG)
            fields.add(input.provider)
            fields.add(input.toolchainDigest)
            fields.add(input.platformFamily)
            fields.add(input.target)
            fields.add(input.moduleSpecWithoutSources)
            val sortedSources = input.sourceDigests.entries.sortedBy { it.key }
            fields.add("sources:${sortedSources.size}")
            for ((path, digest) in sortedSources) {
                fields.add(path)
                fields.add(digest)
            }
            val sortedAbis = input.upstreamAbiDigests.sorted()
            fields.add("upstreamAbis:${sortedAbis.size}")
            for (abi in sortedAbis) {
                fields.add(abi)
            }
            return LayerKey(lengthPrefixedSha256Hex(fields))
        }

        /**
         * Computes a deterministic public-ABI digest from exported declarations alone.
         * Implementation-body changes do not alter this digest.
         */
        fun computeModuleAbiDigest(moduleId: String, exportedSignatures: Iterable<String>): String {
            require(moduleId.isNotBlank()) { "moduleId must be non-blank" }
            val normalized = exportedSignatures
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
            return lengthPrefixedSha256Hex(listOf(ABI_TAG, moduleId) + normalized)
        }
    }
}

internal val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

internal fun sha256Bytes(input: ByteArray): ByteArray = Sha256.digest(input)

internal fun sha256Hex(input: ByteArray): String = Sha256.hex(input)

internal fun sha256Hex(text: String): String = Sha256.hex(text)

internal fun sha256Prefix64(text: String): Long {
    val digest = Sha256.digest(text)
    var bits = 0L
    for (i in 0 until 8) {
        bits = (bits shl 8) or (digest[i].toLong() and 0xFFL)
    }
    return bits
}

internal fun lengthPrefixedSha256Hex(fields: Iterable<String>): String {
    val encoded = buildString {
        for (field in fields) {
            append(field.length).append(':').append(field).append('\u0000')
        }
    }
    return Sha256.hex(encoded)
}

internal fun toLowerHex(bytes: ByteArray): String = Sha256.toLowerHex(bytes)
