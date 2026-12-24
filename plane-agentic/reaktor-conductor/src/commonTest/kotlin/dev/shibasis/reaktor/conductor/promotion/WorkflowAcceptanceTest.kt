package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class WorkflowAcceptanceTest {
    private val digest = "sha256:" + "d".repeat(64)
    private val person = BoardActor(BoardActorKind.Person, "maintainer")
    private val acceptedAt = 1_765_400_000_000L

    private fun observation(runId: String, extra: Boolean = false) = WorkflowObservation(
        workflowKey = "release-notes",
        runId = runId,
        steps = buildList {
            add(ObservedStep("collect", "git", listOf("log", "--oneline", "{{range}}"), 0, digest))
            add(ObservedStep("render", "pandoc", listOf("-o", "{{out}}"), 0, digest))
            if (extra) add(ObservedStep("lint", "markdownlint", listOf("{{out}}"), 0, digest))
        },
        parameters = listOf(
            ParameterSchema("range", ParameterType.StringValue),
            ParameterSchema("out", ParameterType.PathValue),
        ),
        observedAtEpochMillis = acceptedAt,
    )

    private fun promoted(promoter: WorkflowPromoter, prefix: String = "r", extra: Boolean = false): PromotedWorkflow {
        promoter.observe(observation("$prefix-1", extra))
        promoter.observe(observation("$prefix-2", extra))
        return assertIs<PromotionDecision.Promoted>(promoter.observe(observation("$prefix-3", extra))).workflow
    }

    @Test
    fun onlyAPersonAcceptsTheExactReviewedVersion() {
        val promoter = WorkflowPromoter()
        assertIs<PromotionDecision.Rejected>(promoter.accept("release-notes", person, acceptedAt, "0".repeat(64)))
        val workflow = promoted(promoter)
        assertNull(promoter.acceptedWorkflow("release-notes"))

        val agent = BoardActor(BoardActorKind.Agent, "codex")
        assertIs<PromotionDecision.Rejected>(
            promoter.accept("release-notes", agent, acceptedAt, workflow.contentDigest),
        )
        assertIs<PromotionDecision.Rejected>(promoter.accept("release-notes", person, acceptedAt, "0".repeat(64)))
        assertNull(promoter.acceptedWorkflow("release-notes"))

        val accepted = assertIs<PromotionDecision.Accepted>(
            promoter.accept("release-notes", person, acceptedAt, workflow.contentDigest),
        ).accepted
        assertEquals(workflow, accepted.workflow)
        assertEquals(person, accepted.acceptance.by)
        assertEquals(accepted, promoter.acceptedWorkflow("release-notes"))
        assertEquals(
            accepted,
            assertIs<PromotionDecision.Accepted>(
                promoter.accept("release-notes", person, acceptedAt + 1, workflow.contentDigest),
            ).accepted,
        )
    }

    @Test
    fun restoredLedgerRunsTheAcceptedWorkflowWithZeroModelCalls() {
        val original = WorkflowPromoter()
        val workflow = promoted(original)
        original.accept("release-notes", person, acceptedAt, workflow.contentDigest)
        val ledger = original.snapshot()

        val restored = WorkflowPromoter(ledger = ledger)
        assertEquals(ledger, restored.snapshot())
        val accepted = requireNotNull(restored.acceptedWorkflow("release-notes"))
        val calls = mutableListOf<List<String>>()
        val outcome = assertIs<WorkflowExecutionOutcome.Completed>(
            accepted.run(mapOf("range" to "v1..v2", "out" to "notes.md")) { id, command, args ->
                calls += listOf(command) + args
                StepExecutionReceipt(id, command, args, 0, digest)
            },
        )
        assertEquals(0, outcome.tokensUsed)
        assertEquals(listOf(listOf("git", "log", "--oneline", "v1..v2"), listOf("pandoc", "-o", "notes.md")), calls)
        assertEquals(PromotionPhase.Promoted, restored.phaseOf("release-notes"))
    }

    @Test
    fun driftRevokesAcceptanceAndRePromotionNeedsAFreshOne() {
        val promoter = WorkflowPromoter()
        val v1 = promoted(promoter)
        promoter.accept("release-notes", person, acceptedAt, v1.contentDigest)

        assertIs<PromotionDecision.Demoted>(promoter.observe(observation("drift", extra = true)))
        assertNull(promoter.acceptedWorkflow("release-notes"))

        val v2 = promoted(promoter, prefix = "next", extra = true)
        assertEquals(2, v2.version)
        assertNull(promoter.acceptedWorkflow("release-notes"))
        assertIs<PromotionDecision.Rejected>(promoter.accept("release-notes", person, acceptedAt, v1.contentDigest))
        assertIs<PromotionDecision.Accepted>(promoter.accept("release-notes", person, acceptedAt, v2.contentDigest))

        promoter.recordRuntimeDrift("release-notes", "pandoc exited 1")
        assertNull(promoter.acceptedWorkflow("release-notes"))
        assertNull(promoter.snapshot().entries.single().acceptance)
    }

    @Test
    fun ledgerRejectsInconsistentEntries() {
        val promoter = WorkflowPromoter()
        val workflow = promoted(promoter)
        val entry = promoter.snapshot().entries.single()
        assertFailsWith<IllegalArgumentException> { entry.copy(phase = PromotionPhase.Candidate) }
        assertFailsWith<IllegalArgumentException> { entry.copy(schemaFingerprint = "f".repeat(64)) }
        assertFailsWith<IllegalArgumentException> {
            entry.copy(acceptance = WorkflowAcceptance(person, acceptedAt, workflow.version, "0".repeat(64)))
        }
        assertFailsWith<IllegalArgumentException> { PromotionLedger(listOf(entry, entry)) }
        assertFailsWith<IllegalArgumentException> {
            WorkflowAcceptance(BoardActor(BoardActorKind.Agent, "codex"), acceptedAt, 1, workflow.contentDigest)
        }
    }
}
