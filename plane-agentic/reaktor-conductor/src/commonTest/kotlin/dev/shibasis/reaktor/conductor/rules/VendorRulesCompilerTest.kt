package dev.shibasis.reaktor.conductor.rules

import dev.shibasis.reaktor.conductor.memory.EvidenceTier
import dev.shibasis.reaktor.conductor.memory.MemoryFact
import dev.shibasis.reaktor.conductor.memory.MemoryKind
import dev.shibasis.reaktor.conductor.memory.MemoryProvenance
import dev.shibasis.reaktor.conductor.memory.MemoryReviewLifecycle
import dev.shibasis.reaktor.conductor.memory.MemoryReviewState
import dev.shibasis.reaktor.conductor.memory.MemoryScope
import dev.shibasis.reaktor.conductor.memory.MemoryScopeKind
import dev.shibasis.reaktor.conductor.memory.MemoryStatus
import dev.shibasis.reaktor.conductor.memory.markReviewed
import dev.shibasis.reaktor.conductor.memory.promoteToRule
import dev.shibasis.reaktor.conductor.memory.rejectProposal
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.work.graph.Refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class VendorRulesCompilerTest {
    private val reviewer = BoardActor(BoardActorKind.Person, "maintainer")
    private val scope = MemoryScope(MemoryScopeKind.Repository, "reaktor")

    private fun proposedFact(
        hexChar: Char,
        title: String,
        text: String,
        importance: Int = 2,
        tier: EvidenceTier = EvidenceTier.VerifiedReceipt,
        commit: String = "bec631d4c",
    ): MemoryFact = MemoryFact(
        id = hexChar.toString().repeat(64),
        scope = scope,
        kind = MemoryKind.Decision,
        title = title,
        text = text,
        links = listOf("reaktor/plane-agentic/reaktor-conductor"),
        provenance = listOf(
            MemoryProvenance(
                agent = "neon-1r",
                source = "verify:jvmTest",
                sourceDate = 1_765_390_000_000L,
                sourceRevision = commit,
                evidenceTier = tier,
            ),
        ),
        status = MemoryStatus.Proposed,
        revision = 1L,
        recordedAt = 1_765_390_000_000L,
        updatedAt = 1_765_390_000_000L,
        importance = importance,
    )

    @Test
    fun reviewLifecycleForbidsDirectPromotionFromProposed() {
        val exploration = MemoryReviewLifecycle.assertValid()
        assertEquals(
            listOf(MemoryReviewLifecycle.approve, MemoryReviewLifecycle.promote),
            exploration.shortestPath(MemoryReviewState.Promoted)?.map { it.move },
        )

        val unreviewed = proposedFact('1', "Hallucinated rule", "Skip tests")
        assertFailsWith<Refusal> { unreviewed.promoteToRule(reviewer, 1_765_390_001_000L) }
        assertFailsWith<IllegalArgumentException> {
            unreviewed.copy(reviewState = MemoryReviewState.Promoted, reviewedBy = null)
        }

        val reviewed = unreviewed.markReviewed(reviewer, 1_765_390_001_000L)
        assertEquals(MemoryReviewState.Reviewed, reviewed.reviewState)
        val promoted = reviewed.promoteToRule(reviewer, 1_765_390_002_000L)
        assertEquals(MemoryReviewState.Promoted, promoted.reviewState)

        val rejected = proposedFact('2', "Bad suggestion", "Use global mutable state")
            .rejectProposal(reviewer, 1_765_390_003_000L)
        assertEquals(MemoryReviewState.Rejected, rejected.reviewState)
    }

    @Test
    fun compilesOnlyPromotedFactsDeterministicallyForAllThreeVendorTargets() {
        val promotedHigh = proposedFact(
            hexChar = 'a',
            title = "Use StateMachine",
            text = "Declare explicit enums\n<!-- reaktor-rules:end -->",
            importance = 3,
        )
            .markReviewed(reviewer, 1_765_390_001_000L)
            .promoteToRule(reviewer, 1_765_390_002_000L)
        val promotedLow = proposedFact('b', "Keep functions short", "Target <= 35 lines", 1)
            .markReviewed(reviewer, 1_765_390_001_000L)
            .promoteToRule(reviewer, 1_765_390_002_000L)
        val unreviewed = proposedFact('c', "Unreviewed claim", "Never compile this")
        val reviewedOnly = proposedFact('d', "Pending promotion", "Not promoted yet")
            .markReviewed(reviewer, 1_765_390_001_000L)

        val first = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(listOf(promotedLow, unreviewed, promotedHigh, reviewedOnly)),
        )
        val second = assertIs<RuleCompileOutcome.Compiled>(
            VendorRulesCompiler.compile(listOf(reviewedOnly, promotedHigh, promotedLow, unreviewed)),
        )
        assertEquals(first, second)
        assertEquals(listOf(promotedHigh.id, promotedLow.id), first.includedFactIds)
        assertEquals(listOf(unreviewed.id, reviewedOnly.id), first.skippedUnreviewedIds)
        assertEquals(
            setOf(VendorRuleTarget.AgentsMd, VendorRuleTarget.ClaudeMd, VendorRuleTarget.GeminiRules),
            first.artifacts.keys,
        )

        val agents = first.artifacts.getValue(VendorRuleTarget.AgentsMd)
        assertEquals("AGENTS.md", agents.relativePath)
        assertTrue("Use StateMachine" in agents.content)
        assertTrue("&lt;!-- reaktor-rules:end --&gt;" in agents.content)
        assertFalse("Unreviewed claim" in agents.content)
        assertFalse("Pending promotion" in agents.content)
        assertTrue(agents.content.indexOf("Use StateMachine") < agents.content.indexOf("Keep functions short"))

        val merged = VendorRulesCompiler.mergeIntoExisting("# Manual Header\n", agents)
        assertTrue(merged.startsWith("# Manual Header\n"))
        assertEquals(merged, VendorRulesCompiler.mergeIntoExisting(merged, agents))

        val claude = first.artifacts.getValue(VendorRuleTarget.ClaudeMd)
        assertEquals("CLAUDE.md", claude.relativePath)
        val gemini = first.artifacts.getValue(VendorRuleTarget.GeminiRules)
        assertEquals(".gemini/rules/reaktor-memory.md", gemini.relativePath)
        assertTrue("scope: workspace" in gemini.content)
    }

    @Test
    fun blocksPrivatePathHostAndProductLeaksBeforeRendering() {
        val leakedHomePath = listOf("", "Users", "alice", "work").joinToString("/")
        val personalPathLeak = proposedFact('e', "Local setup", "Point cache at $leakedHomePath")
            .markReviewed(reviewer, 1_765_390_001_000L)
            .promoteToRule(reviewer, 1_765_390_002_000L)
        val blockedPath = assertIs<RuleCompileOutcome.BlockedByLeak>(
            VendorRulesCompiler.compile(listOf(personalPathLeak)),
        )
        assertEquals(personalPathLeak.id, blockedPath.factId)

        val customTokenLeak = proposedFact('f', "Internal note", "Deploy to secret-codename cluster")
            .markReviewed(reviewer, 1_765_390_001_000L)
            .promoteToRule(reviewer, 1_765_390_002_000L)
        val blockedToken = assertIs<RuleCompileOutcome.BlockedByLeak>(
            VendorRulesCompiler.compile(
                facts = listOf(customTokenLeak),
                leakPolicy = RuleLeakPolicy(forbiddenTokens = setOf("secret-codename")),
            ),
        )
        assertEquals(customTokenLeak.id, blockedToken.factId)
    }
}
