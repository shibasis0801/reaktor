package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.PlaybookRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaybookProtocolTest {
    private val first = AgentSpec(AgentId("first"), "First", RuntimeKind.Echo, "Answer.")
    private val second = AgentSpec(AgentId("second"), "Second", RuntimeKind.Echo, "Answer.")
    private val fixture = ThreadDocument(ThreadId("test"), "Test", listOf(first, second))

    @Test
    fun councilPersistsTheDelegationsAndTheJoinWithTheOldCausalShape() = runTest {
        val prompts = mutableListOf<String>()
        val results = mutableListOf<ProtocolCheckpoint>()
        val sut = Conductor(mapOf(RuntimeKind.Echo to EchoRuntime {
            prompts += it.prompt
            "${it.agent.id.value} answers"
        }))
        val result = sut.run(fixture, "Decide", Protocol.Council(), ".", onProgress = { results += it })
        val ledger = PlaybookRun.restore(results.last().playbooks.getValue("root"))
        val events = result.added
        assertEquals(listOf(EventKind.Prompt, EventKind.Proposal, EventKind.Proposal, EventKind.Critique,
            EventKind.Critique, EventKind.Synthesis), events.map(ThreadEvent::kind))
        assertEquals(events.subList(3, 5).map(ThreadEvent::id), result.answer?.parents)
        assertTrue(prompts.take(2).none { it.contains(" answers") })
        assertEquals(listOf("2:Critique:first", "2:Critique:second"), ledger.dependencies("3:Synthesis:first"))
        for (step in ledger.template.steps) {
            assertEquals(State.DISCHARGED, ledger.state(step.key).state)
            assertNotNull(ledger.receipt(step.key))
        }
        assertFalse(ledger.ready().any())
    }

    @Test
    fun plannedProtocolKeepsPlannerAndFollowupReceiptsInDifferentScopes() = runTest {
        val planner = EchoRuntime { request ->
            if (request.prompt.contains("Design the team")) """{"agents":[],"protocol":{"type":"ask","agent":"second"}}"""
            else "Followup"
        }
        var checkpoint: ProtocolCheckpoint? = null
        val result = Conductor(mapOf(RuntimeKind.Echo to planner)).run(fixture, "Decide", Protocol.Planned(first.id), ".",
            onProgress = { checkpoint = it })
        assertEquals(listOf(EventKind.Prompt, EventKind.Note, EventKind.Proposal), result.added.map(ThreadEvent::kind))
        val runs = requireNotNull(checkpoint).playbooks
        assertEquals(setOf("root", "planned"), runs.keys)
        assertTrue(runs.values.all { PlaybookRun.restore(it).finished() })
    }

    private val resumable = Protocol.Graph(WorkflowDefinition("review", "Review", listOf(first), listOf(
        WorkflowStage("check", "Check", action = WorkflowAction.Check, checkId = "check"),
        WorkflowStage("report", "Report", action = WorkflowAction.Check, checkId = "report"),
    ), listOf(WorkflowEdge("check", "report"))))

    private fun persisted(checkpoint: ProtocolCheckpoint): ProtocolCheckpoint =
        ConductorJson.decodeFromString(ProtocolCheckpoint.serializer(),
            ConductorJson.encodeToString(ProtocolCheckpoint.serializer(), checkpoint))

    @Test
    fun restartWithUnreportedWorkKeepsItsIdAndNeverDispatchesItAgain() = runTest {
        var checkpoint: ProtocolCheckpoint? = null
        val calls = mutableListOf<String>()
        assertFailsWith<CancellationException> {
            Conductor(emptyMap()).run(fixture, "Review", resumable, ".", onProgress = { checkpoint = it }, runCheck = {
                calls += it.id
                val saved = assertNotNull(checkpoint)
                assertEquals(setOf("check"), saved.unreportedWork.values.toSet())
                assertEquals(setOf("check"), saved.inFlight)
                throw CancellationException("Process exited after dispatch")
            })
        }

        val saved = persisted(assertNotNull(checkpoint))
        val refusal = assertFailsWith<PlaybookWorkUnreported> {
            Conductor(emptyMap()).run(fixture, "Review", resumable, ".", resumeFrom = saved,
                onProgress = { error("The uncertain checkpoint must stay available") }, runCheck = {
                    calls += it.id
                    WorkflowCheckResult(true, "unexpected dispatch", "replacement")
                })
        }
        assertEquals(saved.unreportedWork.keys, refusal.runIds)
        val legacy = persisted(saved.copy(unreportedWork = emptyMap()))
        val legacyRefusal = assertFailsWith<IllegalStateException> {
            Conductor(emptyMap()).run(fixture, "Review", resumable, ".", resumeFrom = legacy, runCheck = {
                calls += it.id
                WorkflowCheckResult(true, "unexpected dispatch", "replacement")
            })
        }
        assertContains(legacyRefusal.message.orEmpty(), "previous checkpoint")
        assertEquals(listOf("check"), calls)
    }

    @Test
    fun restartAfterAReportRunsOnlyTheNowReadyStep() = runTest {
        var checkpoint: ProtocolCheckpoint? = null
        val calls = mutableListOf<String>()
        val check: suspend (WorkflowStage) -> WorkflowCheckResult = {
            calls += it.id
            WorkflowCheckResult(true, "passed", "receipt-${it.id}")
        }
        assertFailsWith<CancellationException> {
            Conductor(emptyMap()).run(fixture, "Review", resumable, ".", onProgress = {
                checkpoint = it
                if (it.workflow.stages["check"]?.status == WorkflowStageStatus.Completed)
                    throw CancellationException("Process exited after recording the report")
            }, runCheck = check)
        }

        val saved = persisted(assertNotNull(checkpoint))
        assertTrue(saved.unreportedWork.isEmpty())
        val firstReceipt = assertNotNull(PlaybookRun.restore(saved.playbooks.getValue("root")).receipt("check"))
        val rerun = Conductor(emptyMap()).run(fixture, "Review", resumable, ".", resumeFrom = saved,
            onProgress = { checkpoint = it }, runCheck = check)
        val finished = assertNotNull(checkpoint)
        val graph = PlaybookRun.restore(finished.playbooks.getValue("root"))
        assertEquals(firstReceipt, graph.receipt("check"))
        assertNotNull(graph.receipt("report"))
        assertEquals("receipt-report", finished.workflow.stages.getValue("report").receiptId)
        assertEquals(listOf("check", "report"), calls)
        assertTrue(finished.unreportedWork.isEmpty())
        assertEquals(1, rerun.thread.events.count { it.kind == EventKind.Prompt })
    }

    @Test
    fun aForkRetainsCheckResultsAndRequiresFreshApproval() = runTest {
        val workflow = Protocol.Graph(WorkflowDefinition("release", "Release", listOf(first), listOf(
            WorkflowStage("build", "Build", action = WorkflowAction.Check, checkId = "build"),
            WorkflowStage("review", "Review", action = WorkflowAction.Gate),
            WorkflowStage("publish", "Publish", action = WorkflowAction.Gate),
        ), listOf(WorkflowEdge("build", "review"), WorkflowEdge("review", "publish"))))
        val checks = mutableListOf<String>()
        val check: suspend (WorkflowStage) -> WorkflowCheckResult = {
            checks += it.id
            WorkflowCheckResult(true, "passed", "build-receipt")
        }
        val conductor = Conductor(emptyMap())
        var checkpoint: ProtocolCheckpoint? = null
        assertEquals("review", assertFailsWith<WorkflowPaused> {
            conductor.run(fixture, "Release", workflow, ".", executionPrefix = "original",
                onProgress = { checkpoint = it }, runCheck = check)
        }.stageId)

        val waiting = assertNotNull(checkpoint)
        assertEquals("publish", assertFailsWith<WorkflowPaused> {
            conductor.run(fixture, "Release", workflow, ".", executionPrefix = "original",
                resumeFrom = waiting.copy(workflow = waiting.workflow.copy(approvedGates = setOf("review"))),
                onProgress = { checkpoint = it }, runCheck = check)
        }.stageId)

        val approved = assertNotNull(checkpoint)
        val seed = approved.copy(workflow = WorkflowProgress(approved.workflow.stages - "publish"))
        val restarted = mutableListOf<ProtocolCheckpoint>()
        assertEquals("review", assertFailsWith<WorkflowPaused> {
            conductor.run(fixture, "Release", workflow, ".", executionPrefix = "fork",
                resumeFrom = seed, onProgress = { restarted += it }, runCheck = check)
        }.stageId)
        assertEquals(setOf("build"), restarted.first().workflow.stages.keys)
        assertEquals(listOf("build"), checks)
        val fork = restarted.last()
        assertEquals("fork", fork.playbookExecutionPrefix)
        assertEquals("build-receipt", fork.workflow.stages.getValue("build").receiptId)
        assertEquals(State.ACTIVE, PlaybookRun.restore(fork.playbooks.getValue("root")).state("review").state)
    }
}
