package dev.shibasis.reaktor.conductor.rules

import dev.shibasis.reaktor.conductor.handoff.sha256Hex
import kotlinx.serialization.Serializable

@Serializable
data class VendorRulesManifestEntry(
    val target: VendorRuleTarget,
    val relativePath: String,
    val digest: String,
)

/**
 * Reproducibility receipt for one vendor export: the same promoted facts, cutoff and targets always
 * produce the same [digest], so a checked-in rules file can be re-derived and compared byte for byte.
 */
@Serializable
data class VendorRulesManifest(
    val asOfMillis: Long?,
    val factIds: List<String>,
    val entries: List<VendorRulesManifestEntry>,
    val digest: String,
) {
    init {
        require(digest == digestOf(asOfMillis, factIds, entries)) { "Vendor rules manifest digest mismatch" }
    }

    companion object {
        private const val VERSION: String = "reaktor.conductor.rules.manifest.v1"

        fun of(compiled: RuleCompileOutcome.Compiled): VendorRulesManifest {
            val entries = compiled.artifacts.values.sortedBy { it.target.ordinal }.map { block ->
                VendorRulesManifestEntry(block.target, block.relativePath, block.digest)
            }
            return VendorRulesManifest(
                asOfMillis = compiled.asOfMillis,
                factIds = compiled.includedFactIds,
                entries = entries,
                digest = digestOf(compiled.asOfMillis, compiled.includedFactIds, entries),
            )
        }

        private fun digestOf(
            asOfMillis: Long?,
            factIds: List<String>,
            entries: List<VendorRulesManifestEntry>,
        ): String = sha256Hex(
            buildString {
                append(VERSION).append('\n')
                append("asOf:").append(asOfMillis?.toString() ?: "none").append('\n')
                factIds.forEach { id -> append("fact:").append(id).append('\n') }
                entries.forEach { entry ->
                    append("target:").append(entry.target.name).append('|')
                        .append(entry.relativePath).append('|')
                        .append(entry.digest).append('\n')
                }
            },
        )
    }
}
