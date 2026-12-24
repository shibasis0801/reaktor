package dev.shibasis.reaktor.conductor.rules

import dev.shibasis.reaktor.conductor.handoff.sha256Hex
import dev.shibasis.reaktor.conductor.memory.MemoryFact
import dev.shibasis.reaktor.conductor.memory.MemoryReviewState
import dev.shibasis.reaktor.conductor.memory.MemoryStatus
import kotlinx.serialization.Serializable

@Serializable
enum class VendorRuleTarget(val relativePath: String) {
    AgentsMd("AGENTS.md"),
    ClaudeMd("CLAUDE.md"),
    GeminiRules(".gemini/rules/reaktor-memory.md"),
}

@Serializable
data class RuleLeakPolicy(
    val forbiddenTokens: Set<String> = emptySet(),
    val forbiddenPrefixes: Set<String> = DEFAULT_FORBIDDEN_PREFIXES,
) {
    fun firstViolation(text: String): String? {
        val lower = text.lowercase()
        val matchedToken = forbiddenTokens.firstOrNull { token ->
            token.isNotBlank() && lower.contains(token.lowercase())
        }
        if (matchedToken != null) return "Contains forbidden token '$matchedToken'"
        val matchedPrefix = forbiddenPrefixes.firstOrNull { prefix ->
            prefix.isNotBlank() && lower.contains(prefix.lowercase())
        }
        if (matchedPrefix != null) return "Contains private host or path marker '$matchedPrefix'"
        return null
    }

    companion object {
        private const val USER_HOME_SEGMENT: String = "users"

        val DEFAULT_FORBIDDEN_PREFIXES: Set<String> = setOf(
            "/$USER_HOME_SEGMENT/",
            "/home/",
            "c:\\$USER_HOME_SEGMENT\\",
            "file:///$USER_HOME_SEGMENT/",
            "192.168.",
            "10.0.",
            ".local:",
            ".internal/",
        )
    }
}

@Serializable
data class CompiledRuleBlock(
    val target: VendorRuleTarget,
    val relativePath: String,
    val content: String,
    val digest: String,
)

sealed interface RuleCompileOutcome {
    data class Compiled(
        val artifacts: Map<VendorRuleTarget, CompiledRuleBlock>,
        val includedFactIds: List<String>,
        val skippedUnreviewedIds: List<String>,
        val skippedExpiredIds: List<String> = emptyList(),
        val asOfMillis: Long? = null,
    ) : RuleCompileOutcome {
        val manifest: VendorRulesManifest
            get() = VendorRulesManifest.of(this)
    }

    data class BlockedByLeak(
        val factId: String,
        val violation: String,
    ) : RuleCompileOutcome
}

/**
 * Deterministic compiler projecting exclusively live, kept [MemoryReviewState.Promoted] facts into portable
 * rule blocks for `AGENTS.md`, `CLAUDE.md`, and `.gemini/rules/reaktor-memory.md`. Expiry is judged
 * against the explicit [asOfMillis] so the same inputs always yield the same bytes.
 */
object VendorRulesCompiler {
    const val START_MARKER: String = "<!-- reaktor-rules:start -->"
    const val END_MARKER: String = "<!-- reaktor-rules:end -->"

    fun compile(
        facts: List<MemoryFact>,
        targets: Set<VendorRuleTarget> = VendorRuleTarget.entries.toSet(),
        leakPolicy: RuleLeakPolicy = RuleLeakPolicy(),
        asOfMillis: Long? = null,
    ): RuleCompileOutcome {
        require(targets.isNotEmpty()) { "At least one VendorRuleTarget is required" }
        require(facts.map(MemoryFact::id).distinct().size == facts.size) { "Duplicate memory fact ids" }
        val (reviewed, skipped) = facts.partition { fact ->
            fact.reviewState == MemoryReviewState.Promoted && fact.reviewedBy != null &&
                fact.status == MemoryStatus.Kept
        }
        val (eligible, expired) = reviewed.partition { fact -> asOfMillis == null || fact.isLiveAt(asOfMillis) }
        val ordered = eligible.sortedWith(compareByDescending(MemoryFact::importance).thenBy(MemoryFact::id))
        for (fact in ordered) {
            val leak = findLeak(fact, leakPolicy)
            if (leak != null) return RuleCompileOutcome.BlockedByLeak(factId = fact.id, violation = leak)
        }
        val artifacts = targets.sortedBy(VendorRuleTarget::ordinal).associateWith { target ->
            renderTarget(target, ordered)
        }
        return RuleCompileOutcome.Compiled(
            artifacts = artifacts,
            includedFactIds = ordered.map(MemoryFact::id),
            skippedUnreviewedIds = skipped.map(MemoryFact::id).sorted(),
            skippedExpiredIds = expired.map(MemoryFact::id).sorted(),
            asOfMillis = asOfMillis,
        )
    }

    fun mergeIntoExisting(existingContent: String, block: CompiledRuleBlock): String {
        val start = existingContent.indexOf(START_MARKER)
        val end = existingContent.indexOf(END_MARKER)
        val noMarkers = start == -1 && end == -1
        val validSinglePair = start >= 0 &&
            end >= start &&
            existingContent.lastIndexOf(START_MARKER) == start &&
            existingContent.lastIndexOf(END_MARKER) == end
        require(noMarkers || validSinglePair) {
            "Existing rules file has malformed reaktor-rules markers"
        }
        val managed = extractManagedSlice(block.content)
        if (start == -1) {
            val prefix = if (existingContent.isEmpty() || existingContent.endsWith("\n")) {
                existingContent
            } else {
                "$existingContent\n"
            }
            return "$prefix$managed\n"
        }
        return existingContent.substring(0, start) + managed + existingContent.substring(end + END_MARKER.length)
    }

    private fun extractManagedSlice(rendered: String): String {
        val start = rendered.indexOf(START_MARKER)
        val end = rendered.indexOf(END_MARKER)
        return if (start >= 0 && end >= start) rendered.substring(start, end + END_MARKER.length) else rendered
    }

    private fun findLeak(fact: MemoryFact, leakPolicy: RuleLeakPolicy): String? {
        val fields = buildList {
            add(fact.title)
            add(fact.text)
            addAll(fact.links)
            fact.provenance.forEach { entry ->
                add(entry.source)
                entry.sourceRevision?.let(::add)
            }
        }
        return fields.firstNotNullOfOrNull(leakPolicy::firstViolation)
    }

    private fun renderTarget(target: VendorRuleTarget, facts: List<MemoryFact>): CompiledRuleBlock {
        val header = when (target) {
            VendorRuleTarget.AgentsMd -> "# Reviewed Agent Rules\n\n"
            VendorRuleTarget.ClaudeMd -> "# Claude Reviewed Project Rules\n\n"
            VendorRuleTarget.GeminiRules -> "---\nscope: workspace\nsource: reaktor-memory\n---\n\n"
        }
        val body = buildString {
            append(header)
            append(START_MARKER).append('\n')
            append("## Promoted Memory Facts\n")
            if (facts.isEmpty()) {
                append("\n_No promoted rules._\n")
            } else {
                facts.forEach { fact -> appendFact(this, fact) }
            }
            append(END_MARKER).append('\n')
        }
        return CompiledRuleBlock(
            target = target,
            relativePath = target.relativePath,
            content = body,
            digest = sha256Hex(body),
        )
    }

    private fun appendFact(out: StringBuilder, fact: MemoryFact) {
        val reviewer = fact.reviewedBy?.name.orEmpty()
        val primary = fact.provenance.first()
        val commit = primary.sourceRevision ?: "unpinned"
        out.append("\n### ")
            .append(escapeHtml(fact.title.replace('\n', ' ').trim()))
            .append(" (`")
            .append(fact.kind.name)
            .append("`, P")
            .append(fact.importance)
            .append(")\n")
        fact.text.trim().lineSequence().forEach { line ->
            out.append("- ").append(escapeHtml(line.trim())).append('\n')
        }
        out.append("_Provenance: tier=")
            .append(primary.evidenceTier.name)
            .append(", commit=")
            .append(escapeHtml(commit))
            .append(", reviewer=")
            .append(escapeHtml(reviewer))
            .append(", fact=")
            .append(fact.id.take(12))
        fact.expiresAt?.let { expiry -> out.append(", expires=").append(expiry) }
        out.append("_\n")
    }

    private fun escapeHtml(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
