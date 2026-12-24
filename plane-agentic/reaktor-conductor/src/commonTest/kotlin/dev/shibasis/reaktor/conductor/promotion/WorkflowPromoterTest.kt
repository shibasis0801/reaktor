package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.state.assertValid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkflowPromoterTest {
    private val digest = "sha256:" + "c".repeat(64)

    private val schema = listOf(
        ParameterSchema("module", ParameterType.StringValue, required = true, pattern = "^:[a-z0-9-]+$"),
        ParameterSchema("targetDir", ParameterType.PathValue, required = true),
    )

    private fun observation(
        runId: String,
        exitCode: Int = 0,
        steps: List<ObservedStep> = listOf(
            ObservedStep("test", "./gradlew", listOf("{{module}}:jvmTest"), exitCode, digest),
            ObservedStep(
                stepId = "style",
                command = "./gradlew",
                argumentTemplates = listOf("{{module}}:verifyStyleStructure", "--dir", "{{targetDir}}"),
                exitCode = 0,
                receiptDigest = digest,
            ),
        ),
        params: List<ParameterSchema> = schema,
    ): WorkflowObservation = WorkflowObservation(
        workflowKey = "verify-module",
        runId = runId,
        steps = steps,
        parameters = params,
        observedAtEpochMillis = 1_765_390_000_000L,
    )

    @Test
    fun promotionLifecycleStateMachineIsValidAndMinimal() {
        val exploration = PromotionLifecycle.assertValid()
        assertEquals(
            listOf(PromotionLifecycle.qualify, PromotionLifecycle.verify, PromotionLifecycle.promote),
            exploration.shortestPath(PromotionPhase.Promoted)?.map { it.move },
        )
        assertEquals(
            listOf(PromotionLifecycle.qualify, PromotionLifecycle.demote),
            exploration.shortestPath(PromotionPhase.Demoted)?.map { it.move },
        )
    }

    @Test
    fun promotesStableVerifiedSequenceToZeroTokenExecutableAndStandaloneScripts() {
        val promoter = WorkflowPromoter(PromotionPolicy(minObservations = 3, minSteps = 2))

        val first = assertIs<PromotionDecision.Recorded>(promoter.observe(observation("run-1")))
        assertEquals(PromotionPhase.Observed, first.phase)
        assertNull(promoter.activeWorkflow("verify-module"))

        val second = assertIs<PromotionDecision.Recorded>(promoter.observe(observation("run-2")))
        assertEquals(PromotionPhase.Candidate, second.phase)
        assertNull(promoter.activeWorkflow("verify-module"))

        val promoted = assertIs<PromotionDecision.Promoted>(promoter.observe(observation("run-3"))).workflow
        assertEquals(PromotionPhase.Promoted, promoter.phaseOf("verify-module"))
        assertEquals(1, promoted.version)
        assertEquals(0, promoted.tokensPerExecution)
        assertEquals(promoted, promoter.activeWorkflow("verify-module"))

        val inputs = mapOf("module" to ":reaktor-conductor", "targetDir" to "reaktor/plane-agentic")
        val invocations = mutableListOf<Pair<String, List<String>>>()
        val outcome = assertIs<WorkflowExecutionOutcome.Completed>(
            promoted.execute(inputs) { id, cmd, args ->
                invocations += cmd to args
                StepExecutionReceipt(id, cmd, args, exitCode = 0, stdoutDigest = digest)
            },
        )
        assertEquals(0, outcome.tokensUsed)
        assertEquals(2, invocations.size)
        assertEquals(listOf(":reaktor-conductor:jvmTest"), invocations[0].second)
        assertEquals(
            listOf(":reaktor-conductor:verifyStyleStructure", "--dir", "reaktor/plane-agentic"),
            invocations[1].second,
        )

        val shell = promoted.exportAsShellScript()
        assertTrue(shell.startsWith("#!/usr/bin/env sh"))
        assertTrue("set -eu" in shell)
        assertFalse("hangar" in shell.lowercase())
        assertTrue("\${module}" in shell)

        val kotlinScript = promoted.exportAsKotlinScript()
        assertTrue("ProcessBuilder" in kotlinScript)
        assertFalse("hangar" in kotlinScript.lowercase())
    }

    @Test
    fun schemaDriftAndFailuresDemoteCleanlyAndAllowRePromotionWithIncrementedVersion() {
        val promoter = WorkflowPromoter(PromotionPolicy(minObservations = 3, minSteps = 2))
        promoter.observe(observation("r1"))
        promoter.observe(observation("r2"))
        val v1 = assertIs<PromotionDecision.Promoted>(promoter.observe(observation("r3"))).workflow

        val driftOutcome = assertIs<WorkflowExecutionOutcome.SchemaDrift>(
            v1.execute(mapOf("module" to "bad module", "targetDir" to "../escape")) { id, cmd, args ->
                StepExecutionReceipt(id, cmd, args, exitCode = 0, stdoutDigest = digest)
            },
        )
        assertEquals(0, driftOutcome.tokensUsed)
        assertEquals(2, driftOutcome.violations.size)

        val stepFailed = assertIs<WorkflowExecutionOutcome.StepFailed>(
            v1.execute(mapOf("module" to ":reaktor-conductor", "targetDir" to "reaktor")) { id, cmd, args ->
                StepExecutionReceipt(id, cmd, args, exitCode = 2, stdoutDigest = digest)
            },
        )
        assertEquals("test", stepFailed.failedStepId)
        assertEquals(0, stepFailed.tokensUsed)

        val driftedSteps = listOf(
            ObservedStep("test", "./gradlew", listOf("{{module}}:jvmTest"), 0, digest),
            ObservedStep("extra", "./gradlew", listOf("{{module}}:check"), 0, digest),
        )
        val demoted = assertIs<PromotionDecision.Demoted>(
            promoter.observe(observation("r4", steps = driftedSteps)),
        )
        assertEquals(PromotionPhase.Promoted, demoted.previousPhase)
        assertEquals(PromotionPhase.Demoted, promoter.phaseOf("verify-module"))
        assertNull(promoter.activeWorkflow("verify-module"))

        assertEquals(
            PromotionPhase.Observed,
            assertIs<PromotionDecision.Recorded>(promoter.observe(observation("r5", steps = driftedSteps))).phase,
        )
        assertEquals(
            PromotionPhase.Candidate,
            assertIs<PromotionDecision.Recorded>(promoter.observe(observation("r6", steps = driftedSteps))).phase,
        )
        val v2Decision = assertIs<PromotionDecision.Promoted>(promoter.observe(observation("r7", steps = driftedSteps)))
        assertEquals(2, v2Decision.workflow.version)
        assertEquals(0, v2Decision.workflow.tokensPerExecution)

        val runtimeDrift = assertIs<PromotionDecision.Demoted>(
            promoter.recordRuntimeDrift("verify-module", "Exit code 2 on step test"),
        )
        assertEquals(PromotionPhase.Promoted, runtimeDrift.previousPhase)
        assertEquals(PromotionPhase.Demoted, promoter.phaseOf("verify-module"))
    }
}
