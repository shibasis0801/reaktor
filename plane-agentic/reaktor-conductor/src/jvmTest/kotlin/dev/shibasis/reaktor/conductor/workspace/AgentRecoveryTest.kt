package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import java.nio.file.Files
import kotlin.test.*

class AgentRecoveryTest {
    @Test fun completedStagesSurviveFailureAndAreNotInvokedAgain() = runBlocking {
        val agent = AgentSpec(AgentId("worker"), "Worker", RuntimeKind.Echo, "")
        var checkpoint: ProtocolCheckpoint? = null
        val calls = mutableListOf<String>()
        val runtime = EchoRuntime { request ->
            val step = if (request.prompt.contains("SECOND")) "second" else "first"
            calls += step
            if (step == "second") throw CancellationException("owner exited")
            "$step result"
        }
        val protocol = Protocol.Pipeline(listOf(Stage(agent.id, "FIRST"), Stage(agent.id, "SECOND")))
        val conductor = Conductor(mapOf(RuntimeKind.Echo to runtime))
        val thread = ThreadDocument(ThreadId("task"), "Recovery", listOf(agent))
        assertFailsWith<CancellationException> { conductor.run(thread, "work", protocol, ".", onProgress = { checkpoint = it }) }
        assertEquals(1, checkpoint?.completed?.size)
        assertEquals(1, checkpoint?.inFlight?.size)
        val saved = assertNotNull(checkpoint)
        val refusal = assertFailsWith<PlaybookWorkUnreported> {
            conductor.run(thread, "work", protocol, ".", resumeFrom = saved)
        }
        assertEquals(saved.unreportedWork.keys, refusal.runIds)
        assertEquals(listOf("first", "second"), calls)
        assertEquals(1, saved.thread.events.count { it.kind == EventKind.Prompt })
        assertEquals("first result", saved.completed.values.single().text)
    }

    @Test fun uncertainNativeWorkRequiresReviewAndQueuedTurnsSurviveRecovery() = runBlocking {
        val root = Files.createTempDirectory("agent-recovery-root").toFile()
        val data = Files.createTempDirectory("agent-recovery-data")
        val started = CompletableDeferred<Unit>()
        val waiting = object : AgentRuntime {
            override val kind = RuntimeKind.Echo
            override fun run(request: AgentRequest) = flow<AgentEvent> {
                emit(AgentEvent.Activity(request.agent.id, AgentActivityItem("effect", ActivityKind.Tool, "External operation", ActivityStatus.Started)))
                started.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            val owner = fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to waiting), background = true)
            val run = owner.submit(AgentSubmission("interrupted", RuntimeKind.Echo, "original"))
            withTimeout(10000) { started.await() }
            owner.queue(run.id, AgentSubmission("followup", RuntimeKind.Echo, "queued", run.threadId))
            owner.suspendAndClose()
            var calls = 0
            fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { calls++; "done" }), background = true).use { reopened ->
                reopened.recoverInBackground()
                withTimeout(10000) { while (reopened.get(run.id).recovery == AgentRecovery.Pending) delay(20) }
                assertEquals(AgentRecovery.NeedsReview, reopened.get(run.id).recovery)
                assertEquals(0, calls)
                assertEquals("waiting", reopened.queueItems(run.threadId).single().state)
                assertFailsWith<IllegalArgumentException> {
                    reopened.submit(AgentSubmission("overwrite", RuntimeKind.Echo, "new turn", run.threadId))
                }
                val retained = assertNotNull(reopened.checkpoint(run.id))
                val workId = retained.unreportedWork.keys.single()
                reopened.resume(run.id)
                withTimeout(10000) { while (reopened.get(run.id).status == AgentRunStatus.Running) delay(20) }
                assertEquals(AgentRunStatus.Failed, reopened.get(run.id).status)
                assertContains(reopened.get(run.id).failure.orEmpty(), workId)
                assertEquals(retained, reopened.checkpoint(run.id))
                assertEquals(2, reopened.get(run.id).attempt)
                assertEquals(0, calls)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); data.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun crashAfterStageCheckpointRecoversWithoutCallingTheHarnessAgain() = runBlocking {
        val root = Files.createTempDirectory("completed-stage-root").toFile()
        val data = Files.createTempDirectory("completed-stage-data")
        try {
            val completed = fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { "saved answer" }), background = true).use { owner ->
                val run = owner.submit(AgentSubmission("checkpoint", RuntimeKind.Echo, "work"))
                withTimeout(10000) { while (owner.get(run.id).status == AgentRunStatus.Running) delay(20) }
                owner.get(run.id)
            }
            atomicWrite(data.resolve("recent.json"), "[]")
            atomicWrite(data.resolve("runs/${completed.id}.json"), ConductorJson.encodeToString(AgentRunRecord.serializer(), completed.copy(status = AgentRunStatus.Running)))
            fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { error("Completed stage must be reused") }), background = true).use { owner ->
                owner.recoverInBackground()
                withTimeout(10000) { while (owner.get(completed.id).recovery != AgentRecovery.None) delay(20) }
                assertEquals(AgentRunStatus.Completed, owner.get(completed.id).status)
                assertEquals("saved answer", owner.get(completed.id).output)
                assertEquals(1, owner.transcript(completed.threadId).events.count { it.kind == EventKind.Prompt })
                assertEquals(AgentRunStatus.Completed, owner.cancel(completed.id).status, "A late stop must not overwrite a terminal receipt")
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); data.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun stoppingATaskPreventsRestartRecovery() = runBlocking {
        val root = Files.createTempDirectory("agent-stop-root").toFile()
        val data = Files.createTempDirectory("agent-stop-data")
        val started = CompletableDeferred<Unit>()
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Echo
            override fun run(request: AgentRequest) = flow<AgentEvent> { started.complete(Unit); awaitCancellation() }
        }
        try {
            val runId = fixtureWorkspace(root, data, mapOf(runtime.kind to runtime), background = true).use { owner ->
                val run = owner.submit(AgentSubmission("cancel", runtime.kind, "work"))
                withTimeout(10000) { started.await() }
                owner.cancel(run.id)
                run.id
            }
            fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { error("Must not restart") }), background = true).use { owner ->
                owner.recoverInBackground()
                assertEquals(AgentRunStatus.Interrupted, owner.get(runId).status)
                assertEquals(AgentRecovery.None, owner.get(runId).recovery)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); data.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun closingAfterAProviderResultKeepsTheTerminalReceipt() = runBlocking {
        for (background in listOf(false, true)) {
            val root = Files.createTempDirectory("finishing-owner-root").toFile()
            val data = Files.createTempDirectory("finishing-owner-data")
            val finished = CompletableDeferred<Unit>()
            val runtime = object : AgentRuntime {
                override val kind = RuntimeKind.Echo
                override fun run(request: AgentRequest) = flow {
                    emit(AgentEvent.Started(request.agent.id, null))
                    emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "saved answer", true)))
                    finished.complete(Unit)
                    delay(250)
                }
            }
            try {
                val owner = fixtureWorkspace(root, data, mapOf(runtime.kind to runtime), background = background)
                val run = owner.submit(AgentSubmission("finishing", runtime.kind, "work"))
                withTimeout(10000) { finished.await() }
                if (background) owner.suspendAndClose() else owner.close()
                fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { error("A finished result must not run again") }), background = background).use { reopened ->
                    reopened.recoverInBackground()
                    assertEquals(AgentRunStatus.Completed, reopened.get(run.id).status)
                    assertEquals(AgentRecovery.None, reopened.get(run.id).recovery)
                    assertEquals("saved answer", reopened.get(run.id).output)
                    assertEquals(1, reopened.transcript(run.threadId).events.count { it.kind == EventKind.Proposal })
                }
            } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); data.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
        }
    }

    @Test fun historicalReconciliationClassifiesRunsWithoutReplayAndIsIdempotent() = runBlocking {
        val root = Files.createTempDirectory("reconcile-root").toFile()
        val data = Files.createTempDirectory("reconcile-data")
        try {
            val completedId = "a".repeat(64)
            val failedId = "b".repeat(64)
            val now = System.currentTimeMillis()
            val completedLeaseLost = AgentRunRecord(
                id = completedId,
                threadId = "thread-a",
                provider = RuntimeKind.Codex,
                requestFingerprint = "fp-a",
                title = "Completed participant with lost lease",
                allowWrites = true,
                status = AgentRunStatus.Failed,
                revision = 3,
                startedAt = now - 10_000,
                updatedAt = now - 5_000,
                output = "",
                failure = "Playbook Work did not produce a result for step-1",
                participants = mapOf(
                    "codex" to AgentParticipantRun(
                        provider = RuntimeKind.Codex,
                        status = AgentRunStatus.Completed,
                        output = "Verified patch summary",
                    ),
                ),
            )
            val failedLeaseLost = AgentRunRecord(
                id = failedId,
                threadId = "thread-b",
                provider = RuntimeKind.ClaudeCode,
                requestFingerprint = "fp-b",
                title = "Failed participant with lost lease",
                allowWrites = false,
                status = AgentRunStatus.Failed,
                revision = 2,
                startedAt = now - 9_000,
                updatedAt = now - 4_000,
                failure = "Playbook Work did not produce a result for step-1",
                participants = mapOf(
                    "claudecode" to AgentParticipantRun(
                        provider = RuntimeKind.ClaudeCode,
                        status = AgentRunStatus.Failed,
                        output = "Provider timed out",
                    ),
                ),
            )
            atomicWrite(data.resolve("runs/$completedId.json"), ConductorJson.encodeToString(AgentRunRecord.serializer(), completedLeaseLost))
            atomicWrite(data.resolve("runs/$failedId.json"), ConductorJson.encodeToString(AgentRunRecord.serializer(), failedLeaseLost))
            atomicWrite(data.resolve("recent.json"), """["$completedId","$failedId"]""")

            var providerCalls = 0
            fixtureWorkspace(root, data, mapOf(RuntimeKind.Echo to EchoRuntime { providerCalls++; "never" }), background = false).use { ws ->
                val inventory = ws.inventoryHistoricalRuns(listOf(completedId, failedId)).associateBy { it.runId }
                val first = assertNotNull(inventory[completedId])
                val second = assertNotNull(inventory[failedId])
                assertEquals(HistoricalRunClassification.ParticipantCompletedLeaseLost, first.classification)
                assertTrue(first.uncertainEffects)
                assertTrue(first.hasSavedOutput)
                assertEquals(HistoricalRunClassification.ParticipantFailedLeaseLost, second.classification)
                assertFalse(second.uncertainEffects)

                assertFailsWith<IllegalArgumentException> { ws.reconcileHistoricalRun(completedId, expectedRevision = 999) }

                val rec1 = ws.reconcileHistoricalRun(completedId, expectedRevision = 3)
                assertTrue(rec1.changed)
                assertEquals(AgentRecovery.NeedsReview, rec1.record.recovery)
                assertEquals("lease_lost", rec1.record.commitOutcome)
                assertEquals("Verified patch summary", rec1.record.output)

                val rec1Again = ws.reconcileHistoricalRun(completedId, expectedRevision = rec1.record.revision)
                assertFalse(rec1Again.changed)
                assertEquals(rec1.record.revision, rec1Again.record.revision)

                val rec2 = ws.reconcileHistoricalRun(failedId, expectedRevision = 2)
                assertTrue(rec2.changed)
                assertEquals(AgentRecovery.NeedsReview, rec2.record.recovery)
                assertEquals(AgentRunStatus.Failed, rec2.record.status)
                assertEquals(0, providerCalls)
            }
        } finally {
            root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
            data.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        }
    }
}
