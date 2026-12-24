package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class DurableWorkflowPromoterTest {
    private val receipt = "sha256:" + "a".repeat(64)
    private val person = BoardActor(BoardActorKind.Person, "maintainer")

    private fun observation(runId: String) = WorkflowObservation(
        workflowKey = "greet",
        runId = runId,
        steps = listOf(
            ObservedStep("hello", "printf", listOf("%s", "{{name}}"), 0, receipt),
            ObservedStep("done", "printf", listOf("done"), 0, receipt),
        ),
        parameters = listOf(ParameterSchema("name", ParameterType.StringValue, pattern = "[a-z]+")),
        observedAtEpochMillis = 1_765_400_000_000L,
    )

    private fun inTemp(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("durable-promotion")
        try {
            block(directory)
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun acceptedWorkflowSurvivesRestartAndRunsAsPlainProcesses() = inTemp { directory ->
        val ledgerPath = directory.resolve("state/promotion.json")
        val first = DurableWorkflowPromoter(PromotionLedgerFile(ledgerPath))
        first.observe(observation("r1"))
        first.observe(observation("r2"))
        val workflow = assertIs<PromotionDecision.Promoted>(first.observe(observation("r3"))).workflow
        assertIs<PromotionDecision.Accepted>(first.accept("greet", person, 1_765_400_000_001L, workflow.contentDigest))
        val bytes = Files.readAllBytes(ledgerPath)

        val reopened = DurableWorkflowPromoter(PromotionLedgerFile(ledgerPath))
        assertEquals(first.snapshot(), reopened.snapshot())
        val accepted = assertNotNull(reopened.acceptedWorkflow("greet"))

        val workspace = Files.createDirectories(directory.resolve("workspace"))
        val outcome = assertIs<WorkflowExecutionOutcome.Completed>(
            accepted.run(mapOf("name" to "reaktor"), ProcessStepRunner(workspace)),
        )
        assertEquals(0, outcome.tokensUsed)
        assertEquals(listOf(0, 0), outcome.receipts.map(StepExecutionReceipt::exitCode))
        assertEquals("sha256:" + sha256("reaktor"), outcome.receipts.first().stdoutDigest)
        assertEquals(listOf("%s", "reaktor"), outcome.receipts.first().resolvedArgs)

        assertIs<WorkflowExecutionOutcome.SchemaDrift>(
            accepted.run(mapOf("name" to "Bad Name"), ProcessStepRunner(workspace)),
        )
        PromotionLedgerFile(ledgerPath).write(reopened.snapshot())
        assertContentEquals(bytes, Files.readAllBytes(ledgerPath))
    }

    @Test
    fun runtimeDriftIsDurableAndFailedStepsReportTheirExit() = inTemp { directory ->
        val ledgerPath = directory.resolve("promotion.json")
        val promoter = DurableWorkflowPromoter(PromotionLedgerFile(ledgerPath))
        listOf("a", "b", "c").forEach { promoter.observe(observation(it)) }
        val workspace = Files.createDirectories(directory.resolve("workspace"))
        val failing = ProcessStepRunner(workspace)("fail", "sh", listOf("-c", "exit 3"))
        assertEquals(3, failing.exitCode)

        assertIs<PromotionDecision.Demoted>(promoter.recordRuntimeDrift("greet", "exit ${failing.exitCode}"))
        val reopened = DurableWorkflowPromoter(PromotionLedgerFile(ledgerPath))
        assertEquals(PromotionPhase.Demoted, reopened.phaseOf("greet"))
        assertEquals(null, reopened.activeWorkflow("greet"))
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
