package dev.shibasis.reaktor.conductor.rules

import dev.shibasis.reaktor.conductor.memory.EvidenceTier
import dev.shibasis.reaktor.conductor.memory.MemoryFact
import dev.shibasis.reaktor.conductor.memory.MemoryKind
import dev.shibasis.reaktor.conductor.memory.MemoryProvenance
import dev.shibasis.reaktor.conductor.memory.MemoryReviewState
import dev.shibasis.reaktor.conductor.memory.MemoryScope
import dev.shibasis.reaktor.conductor.memory.MemoryScopeKind
import dev.shibasis.reaktor.conductor.memory.MemoryStatus
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class VendorRulesManifestTest {
    private val reviewer = BoardActor(BoardActorKind.Person, "maintainer")
    private val recorded = 1_765_390_000_000L

    private fun rule(hexChar: Char, title: String, expiresAt: Long? = null, status: MemoryStatus = MemoryStatus.Kept) =
        MemoryFact(
            id = hexChar.toString().repeat(64),
            scope = MemoryScope(MemoryScopeKind.Repository, "reaktor"),
            kind = MemoryKind.Gotcha,
            title = title,
            text = "$title applies",
            links = emptyList(),
            provenance = listOf(
                MemoryProvenance(
                    agent = "agent:codex",
                    source = "verify:jvmTest",
                    sourceDate = recorded,
                    sourceRevision = "abc123",
                    evidenceTier = EvidenceTier.VerifiedReceipt,
                ),
            ),
            status = status,
            revision = 3,
            recordedAt = recorded,
            updatedAt = recorded,
            reviewedBy = reviewer,
            reviewState = MemoryReviewState.Promoted,
            expiresAt = expiresAt,
        )

    @Test
    fun expiredAndRetiredRulesAreSkippedAgainstAnExplicitCutoff() {
        val live = rule('a', "Live rule")
        val expiring = rule('b', "Expiring rule", expiresAt = recorded + 1_000)
        val retired = rule('c', "Retired rule", status = MemoryStatus.Retired)

        val before = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(listOf(retired, expiring, live), asOfMillis = recorded + 999),
        )
        assertEquals(listOf(live.id, expiring.id), before.includedFactIds)
        assertEquals(listOf(retired.id), before.skippedUnreviewedIds)
        assertTrue(before.skippedExpiredIds.isEmpty())
        assertTrue("expires=${recorded + 1_000}" in before.artifacts.getValue(VendorRuleTarget.AgentsMd).content)

        val after = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(listOf(live, expiring, retired), asOfMillis = recorded + 1_000),
        )
        assertEquals(listOf(live.id), after.includedFactIds)
        assertEquals(listOf(expiring.id), after.skippedExpiredIds)
        assertFalse("Expiring rule" in after.artifacts.getValue(VendorRuleTarget.ClaudeMd).content)
        assertFalse("Retired rule" in after.artifacts.getValue(VendorRuleTarget.ClaudeMd).content)
    }

    @Test
    fun manifestIsReproducibleAndPinsEveryTargetDigest() {
        val facts = listOf(rule('a', "First"), rule('b', "Second"))
        val first = assertIs<RuleCompileOutcome.Compiled>(VendorRulesCompiler.compile(facts, asOfMillis = recorded))
        val second = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(facts.reversed(), asOfMillis = recorded),
        )
        assertEquals(first.manifest, second.manifest)
        assertEquals(64, first.manifest.digest.length)
        assertEquals(VendorRuleTarget.entries, first.manifest.entries.map(VendorRulesManifestEntry::target))
        assertEquals(
            first.artifacts.values.map(CompiledRuleBlock::digest),
            first.manifest.entries.map(VendorRulesManifestEntry::digest),
        )

        val later = assertIs<RuleCompileOutcome.Compiled>(VendorRulesCompiler.compile(facts, asOfMillis = recorded + 1))
        assertNotEquals(first.manifest.digest, later.manifest.digest)
        assertFailsWith<IllegalArgumentException> { first.manifest.copy(factIds = listOf(facts[0].id)) }
        assertFailsWith<IllegalArgumentException> { VendorRulesCompiler.compile(facts + facts[0]) }
    }
}
