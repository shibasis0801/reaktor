package dev.shibasis.reaktor.code

import kotlinx.serialization.Serializable

/**
 * Qualification strength of code evidence, ordered strictly as `Parsed < Resolved < Compiled`.
 *
 * Planning and automated code edits MUST refuse [Parsed] evidence unless upgraded to [Resolved]
 * or [Compiled] bound to the exact candidate digest.
 */
@Serializable
enum class EvidenceTier {
    Parsed,
    Resolved,
    Compiled,
    ;

    val qualifiedForPlanning: Boolean get() = this >= Resolved

    fun satisfies(minimum: EvidenceTier): Boolean = this >= minimum
}

@Serializable
data class CodeEvidence(
    val tier: EvidenceTier,
    val provider: String,
    val candidateDigest: String,
    val layerKey: String = "",
    val compiler: String = "",
) {
    init {
        require(provider.isNotBlank() && provider.length <= 256) { "Evidence provider must be non-blank" }
        require(SHA256_HEX_REGEX.matches(candidateDigest)) {
            "Evidence candidateDigest must be a 64-char lowercase SHA-256 hex digest"
        }
        require(layerKey.isEmpty() || SHA256_HEX_REGEX.matches(layerKey)) {
            "Evidence layerKey must be empty or a 64-char lowercase SHA-256 hex digest"
        }
    }

    fun requireQualifiedForPlanning(
        expectedCandidateDigest: String? = null,
        minimum: EvidenceTier = EvidenceTier.Resolved,
    ) {
        require(minimum.qualifiedForPlanning) {
            "Minimum planning evidence tier must be at least Resolved; received $minimum"
        }
        require(tier.satisfies(minimum)) {
            "Planning requires $minimum or stronger evidence; received $tier from $provider"
        }
        if (expectedCandidateDigest != null) {
            require(candidateDigest == expectedCandidateDigest) {
                "Stale code evidence: candidate digest mismatch ($candidateDigest != $expectedCandidateDigest)"
            }
        }
    }

    fun sealTag(): String = buildString {
        append(tier.name).append('|').append(provider).append('|').append(candidateDigest)
        if (layerKey.isNotEmpty()) append('|').append(layerKey)
    }
}
