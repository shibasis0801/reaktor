package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidate
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidateCheck
import dev.shibasis.reaktor.conductor.workspace.board.AgentFinding
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.conductor.workspace.board.AgentTaskEvidence
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.execution.CoordinatorMessage
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphRuntime
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphScope
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktrees
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphText
import dev.shibasis.reaktor.conductor.workspace.team.shape
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class TaskGraphRuntimeTest {
    private class Scripted(override val kind: RuntimeKind, private val replies: List<String>) : AgentRuntime {
        val requests = CopyOnWriteArrayList<AgentRequest>()
        val failing = AtomicBoolean(false)
        val liveUsage = CopyOnWriteArrayList<AgentUsage>()
        @Volatile var limit: AgentUsageLimit? = null
        var onRun: suspend (AgentRequest, Int) -> Unit = { request, number ->
            if (request.agent.tools.allowWrites) File(request.workingDirectory, "Source.kt").writeText("val attempt = $number\n")
        }
        override fun run(request: AgentRequest) = flow {
            requests += request
            val session = ProviderSession(kind, "${kind.name}-${requests.size}")
            emit(AgentEvent.Started(request.agent.id, session))
            val failed = failing.get()
            val limited = limit
            if (!failed) onRun(request, requests.size)
            liveUsage.forEach { emit(AgentEvent.Usage(request.agent.id, it)) }
            val candidate = Regex("\"candidate\":\\s*\"([a-f0-9]{64})\"").find(request.prompt)?.groupValues?.get(1).orEmpty()
            val reply = if (failed) "" else replies[minOf(requests.size, replies.size) - 1].replace("{{candidate}}", candidate)
            val text = if (request.agent.tools.allowWrites && !reply.startsWith("{")) buildJsonObject {
                put("summary", reply); putJsonArray("unverified") { add("Fixture has no build declaration; native checks were not run.") }
            }.toString() else reply
            emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, text, !failed && limited == null, failure = if (limited != null) "Provider usage limit" else if (failed) "The build broke" else null,
                session = session, usage = AgentUsage(inputTokens = 100, outputTokens = 20), usageLimit = limited)))
        }
    }


    @Test fun supersedingEitherNativeProviderJoinsTheOldTurnBeforeStartingItsReplacement() {
        listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode).forEach { provider ->
            val writer = Scripted(provider, listOf("Earlier result", "Replacement result"))
            val stopping = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val stopped = AtomicBoolean(false)
            writer.onRun = { request, number ->
                if (number == 1) {
                    try { started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                    finally {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            stopping.complete(Unit)
                            release.await()
                            stopped.set(true)
                        }
                    }
                } else {
                    assertTrue(stopped.get(), "Replacement started before the old native turn joined")
                    File(request.workingDirectory, "Source.kt").writeText("val replacement = true\n")
                }
            }
            workspace(if (provider == RuntimeKind.Codex) writer else Scripted(RuntimeKind.Codex, listOf("Unused")),
                if (provider == RuntimeKind.ClaudeCode) writer else Scripted(RuntimeKind.ClaudeCode, listOf("Unused"))) { connection, _, _ ->
                try {
                    val proposed = connection.proposeTaskGraph(TaskGraphDraft("Live edit", tasks = listOf(
                        TaskGraphOp.Add("Write", key = "write", seat = TaskSeat(provider, access = TaskAccess.Write)),
                        TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("write"))))), person)
                    connection.startTaskGraph(proposed.graph.id, proposed.graph.revision, person)
                    withTimeout(10_000) { started.await() }
                    val before = connection.taskGraph(proposed.graph.id)
                    val task = before.task("Write")
                    connection.patchTaskGraph(proposed.graph.id, TaskGraphPatch(
                        listOf(TaskGraphOp.Update(task.id, acceptance = listOf("Use the revised contract"))),
                        "Replace the active attempt", before.graph.revision, TaskEditResolution.Rerun), person)
                    withTimeout(10_000) { stopping.await() }
                    delay(150)
                    assertEquals(1, writer.requests.size)
                    assertNull(connection.taskGraph(proposed.graph.id).task("Write").graph?.outcome)
                    release.complete(Unit)
                    val done = connection.until(proposed.graph.id) { it.task("Accept").graph?.state == TaskState.Waiting }
                    assertEquals(2, writer.requests.size)
                    assertEquals(2, done.task("Write").graph?.attempt)
                    assertEquals("Replacement result", done.task("Write").graph?.outcome?.summary)
                    assertEquals(1, done.graph.changes.last { it.before.isNotEmpty() }.before.first { it.id == task.id }.graph?.attempt)
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test fun eitherProviderCanHandOffTheSameOwnedCheckoutAfterItsNativeTurnStops() {
        listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode).forEach { provider ->
            val nextProvider = if (provider == RuntimeKind.Codex) RuntimeKind.ClaudeCode else RuntimeKind.Codex
            val writer = Scripted(provider, listOf("Earlier result"))
            val replacement = Scripted(nextProvider, listOf("Replacement result"))
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val stopping = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val stopped = AtomicBoolean(false)
            writer.onRun = { request, _ ->
                File(request.workingDirectory, "Source.kt").writeText("val prior = true\n")
                try { started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    stopping.complete(Unit); release.await(); stopped.set(true)
                } }
            }
            replacement.onRun = { request, _ ->
                assertTrue(stopped.get())
                assertEquals(writer.requests.single().workingDirectory, request.workingDirectory)
                assertEquals("val prior = true\n", File(request.workingDirectory, "Source.kt").readText())
                assertContains(request.prompt, "Handoff from earlier attempt 1")
                File(request.workingDirectory, "Source.kt").appendText("val replacement = true\n")
            }
            workspace(if (provider == RuntimeKind.Codex) writer else replacement,
                if (provider == RuntimeKind.ClaudeCode) writer else replacement) { connection, _, _ ->
                try {
                    val proposal = connection.proposeTaskGraph(TaskGraphDraft("Provider handoff", tasks = listOf(
                        TaskGraphOp.Add("Write", key = "write", seat = TaskSeat(provider, access = TaskAccess.Write)),
                        TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("write"))))), person)
                    connection.startTaskGraph(proposal.graph.id, proposal.graph.revision, person)
                    withTimeout(10_000) { started.await() }
                    val before = connection.taskGraph(proposal.graph.id)
                    val task = before.task("Write")
                    val tree = requireNotNull(task.graph?.worktreeId)
                    connection.patchTaskGraph(proposal.graph.id, TaskGraphPatch(
                        listOf(TaskGraphOp.Seat(task.id, TaskSeat(nextProvider, access = TaskAccess.Write))),
                        "Continue with the other provider", before.graph.revision, TaskEditResolution.Rerun), person)
                    withTimeout(10_000) { stopping.await() }
                    delay(100)
                    assertTrue(replacement.requests.isEmpty())
                    release.complete(Unit)
                    val done = connection.until(proposal.graph.id) { it.task("Accept").graph?.state == TaskState.Waiting }
                    val current = requireNotNull(done.task("Write").graph)
                    assertEquals(tree, current.worktreeId)
                    assertEquals(2, current.attempt)
                    assertEquals("Replacement result", current.outcome?.summary)
                    assertEquals(nextProvider.kind, current.resolvedSeat?.seat?.agent)
                    assertEquals(tree, done.graph.changes.last { it.before.isNotEmpty() }.before.first { it.id == task.id }.graph?.worktreeId)
                } finally { release.complete(Unit) }
            }
        }
    }

    @Test fun nativeDecisionWritersCarryExplicitGapsIntoTheirHandoff() {
        listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode).forEach { provider ->
            val writer = Scripted(provider, listOf("""{"verdict":"pass","summary":"Implemented","unverified":["Physical-device acceptance unavailable."]}"""))
            workspace(if (provider == RuntimeKind.Codex) writer else Scripted(RuntimeKind.Codex, listOf("Unused")),
                if (provider == RuntimeKind.ClaudeCode) writer else Scripted(RuntimeKind.ClaudeCode, listOf("Unused"))) { connection, _, _ ->
                val proposed = connection.proposeTaskGraph(TaskGraphDraft("Native finish", tasks = listOf(
                    TaskGraphOp.Add("Write", key = "write", contract = WorkflowContract.Decision, seat = TaskSeat(provider, access = TaskAccess.Write)),
                    TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("write", TaskCondition.Pass))))), person)
                connection.startTaskGraph(proposed.graph.id, proposed.graph.revision, person)
                val view = connection.until(proposed.graph.id) { it.task("Accept").graph?.state == TaskState.Waiting }
                val task = view.task("Write")
                assertEquals("pass", task.graph?.outcome?.verdict)
                assertEquals(listOf("Physical-device acceptance unavailable."), task.graph?.outcome?.unverified)
                assertTrue(view.handoffs.getValue(task.id).openIssues.any { "Physical-device" in it })
                assertTrue("verdict" in writer.requests.single().outputSchema.toString())
                assertFalse("Review read-only" in writer.requests.single().prompt)
                assertContains(writer.requests.single().prompt, "finding-id: reason")
            }
        }
    }

    @Test fun bothNativeWritersHoldDependentsUntilCandidateEvidenceOrExplicitGapsAreRecorded() {
        listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode).forEach { provider ->
            val writer = Scripted(provider, listOf("""{"verdict":"pass","summary":"Implemented; tests passed","unverified":[]}"""))
            val reviewer = Scripted(if (provider == RuntimeKind.Codex) RuntimeKind.ClaudeCode else RuntimeKind.Codex,
                listOf("""{"verdict":"pass","summary":"Reviewed","candidate":"{{candidate}}","findings":[]}"""))
            lateinit var owner: AgentWorkspace
            workspace(if (provider == RuntimeKind.Codex) writer else reviewer, if (provider == RuntimeKind.ClaudeCode) writer else reviewer,
                onOwner = { owner = it }) { connection, _, _ ->
                val proposed = connection.proposeTaskGraph(TaskGraphDraft("Finish gate", tasks = listOf(
                    TaskGraphOp.Add("Write", key = "write", contract = if (provider == RuntimeKind.Codex) WorkflowContract.Decision else WorkflowContract.Text,
                        seat = TaskSeat(provider, access = TaskAccess.Write)),
                    TaskGraphOp.Add("Review", key = "review", contract = WorkflowContract.Decision, seat = TaskSeat(reviewer.kind),
                        dependsOn = listOf(TaskDependency("write"))),
                    TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("review", TaskCondition.Pass))))), person)
                connection.startTaskGraph(proposed.graph.id, proposed.graph.revision, person)
                val held = connection.until(proposed.graph.id) { it.task("Write").graph?.state == TaskState.Waiting }
                val task = held.task("Write")
                val outcome = requireNotNull(task.graph?.outcome)
                val candidate = requireNotNull(outcome.candidateId)
                assertTrue(outcome.questions.any { "Finish gate" in it })
                assertTrue(reviewer.requests.isEmpty())
                assertTrue("unverified" in writer.requests.single().outputSchema.toString())
                assertEquals(AgentRunStatus.Completed, owner.get(requireNotNull(task.graph?.runId)).status)
                assertFailsWith<IllegalStateException> { connection.reportTaskGraph(proposed.graph.id, task.id, TaskReport.Succeeded,
                    outcome.copy(checks = listOf(TaskCheckResult("self-reported", true, "Passed"))), person) }
                assertFailsWith<IllegalStateException> { connection.reportTaskGraph(proposed.graph.id, task.id, TaskReport.Succeeded,
                    outcome.copy(candidateId = "foreign", unverified = listOf("Checks unavailable")), person) }
                val finish = if (provider == RuntimeKind.Codex) {
                    owner.evidence.check(task.id, AgentCandidateCheck("unit", candidate,
                        CheckResult(listOf("unit"), CheckOutcome.Passed, revision = candidate, coverage = CheckCoverage.Complete), "kernel"))
                    val source = File(owner.taskEvidence(task.id).candidates.single { it.id == candidate }.workspaceRoot, "Source.kt")
                    val original = source.readText()
                    source.appendText("val changedAfterCheck = true\n")
                    assertFailsWith<IllegalStateException> { connection.reportTaskGraph(proposed.graph.id, task.id, TaskReport.Succeeded, outcome, person) }
                    source.writeText(original)
                    outcome.copy(questions = emptyList())
                } else outcome.copy(questions = emptyList(), unverified = listOf("Device acceptance was not verified; no device is attached."))
                connection.reportTaskGraph(proposed.graph.id, task.id, TaskReport.Succeeded, finish, person)
                val done = connection.until(proposed.graph.id) { it.task("Accept").graph?.state == TaskState.Waiting }
                assertEquals(TaskState.Succeeded, done.task("Write").graph?.state)
                assertEquals(1, reviewer.requests.size)
                if (provider == RuntimeKind.ClaudeCode) {
                    assertTrue("Device acceptance" in reviewer.requests.single().prompt)
                    assertTrue(done.summaries.getValue(task.id).limitations.any { "Device acceptance" in it })
                }
            }
        }
    }

    @Test fun closingRuntimeJoinsGraphWritersAndCannotRecreateScopes() = runBlocking {
        val root = Files.createTempDirectory("taskgraph-close-root").toFile()
        val data = Files.createTempDirectory("taskgraph-close-data")
        val dependencies = koinApplication {}
        val graph = Graph(dependencyAdapter = KoinDependencyAdapter(dependencies))
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            AgentWorkspace(root, data, emptyMap()).use { workspace ->
                val runtime = TaskGraphRuntime(workspace, graph)
                val proposed = workspace.board.propose(TaskGraphDraft("Close", tasks = listOf(
                    TaskGraphOp.Add("Accept", kind = TaskKind.Gate))), person)
                workspace.board.start(proposed.graph.id, person)
                runtime.sync()
                val scope = graph.owned.single()
                val started = kotlinx.coroutines.CompletableDeferred<Unit>()
                val stopping = kotlinx.coroutines.CompletableDeferred<Unit>()
                val writer = scope.coroutineScope.launch {
                    try { started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                    finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        stopping.complete(Unit)
                        release.await()
                        Files.writeString(data.resolve("writer-stopped"), "Stopped before close returned")
                    } }
                }
                try {
                    withTimeout(10_000) { started.await() }
                    val closing = async(kotlinx.coroutines.Dispatchers.IO) { runtime.close() }
                    withTimeout(10_000) { stopping.await() }
                    assertNull(kotlinx.coroutines.withTimeoutOrNull(250) { closing.await(); true },
                        "Close returned while a graph writer could still persist")
                    release.complete(Unit)
                    withTimeout(10_000) { closing.await() }
                    assertTrue(writer.isCompleted)
                    assertTrue(Files.isRegularFile(data.resolve("writer-stopped")))
                    runtime.sync()
                    assertTrue(graph.owned.isEmpty(), "A closed runtime recreated its graph scope")
                } finally {
                    release.complete(Unit)
                    withTimeout(10_000) { writer.join() }
                    runtime.close()
                }
            }
        } finally {
            release.complete(Unit)
            graph.close()
            withTimeout(10_000) { graph.coroutineScope.coroutineContext[kotlinx.coroutines.Job]?.join() }
            dependencies.close()
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    private val person = BoardActor(BoardActorKind.Person, "owner")
    private val temporary = File(System.getProperty("java.io.tmpdir"))

    private fun draft() = TaskGraphDraft("Parser", "Parse the sample", listOf(
        TaskGraphOp.Add("Build the parser", key = "build", scope = listOf(":engine"), seat = TaskSeat(RuntimeKind.Codex, access = TaskAccess.Write)),
        TaskGraphOp.Add("Review the parser", key = "review", seat = TaskSeat(RuntimeKind.ClaudeCode), contract = WorkflowContract.Decision, dependsOn = listOf(TaskDependency("build"))),
        TaskGraphOp.Add("Land it", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("review", TaskCondition.Pass))),
    ))

    private suspend fun AgentWorkspaceConnection.until(id: String, test: (TaskGraphView) -> Boolean): TaskGraphView = withTimeout(30_000) {
        var view = taskGraph(id)
        while (!test(view)) { delay(25); view = taskGraph(id) }
        view
    }

    private fun TaskGraphView.task(title: String) = tasks.single { it.title == title }

    private fun workspace(codex: Scripted, claude: Scripted,
        workflowCheck: (suspend (AgentWorkspace, String, WorkflowStage) -> WorkflowCheckResult)? = null,
        onOwner: (AgentWorkspace) -> Unit = {},
        body: suspend (AgentWorkspaceConnection, File, AgentWorktrees) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("taskgraph-root").toFile()
        val data = Files.createTempDirectory("taskgraph-data")
        try {
            File(root, "Source.kt").writeText("val baseline = 1\n")
            listOf(listOf("init", "--quiet"), listOf("add", "."),
                listOf("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost", "commit", "--quiet", "-m", "Baseline")).forEach { args ->
                val process = ProcessBuilder(listOf("git", "-C", root.path) + args).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { output }
            }
            lateinit var workspace: AgentWorkspace
            val check: (suspend (String, String, WorkflowStage) -> WorkflowCheckResult)? = workflowCheck?.let { callback ->
                { task, _, stage -> callback(workspace, task, stage) }
            }
            AgentWorkspaceConnection.open(root, data, mapOf(codex.kind to codex, claude.kind to claude),
                extraTools = { workspace = it; onOwner(it); emptyList() }, workflowCheck = check).use {
                body(it, root, AgentWorktrees(root, data.resolve("worktrees"), LocalAgentArtifacts(data.resolve("artifacts"))))
            }
        }
        finally { root.deleteTreeSafely(within = temporary); data.toFile().deleteTreeSafely(within = temporary) }
    }



    private fun interrupted(body: suspend (AgentWorkspaceConnection, AgentWorkspace, File, AgentRunRecord, Scripted, Scripted) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("taskgraph-recovery-root").toFile()
        val data = Files.createTempDirectory("taskgraph-recovery-data")
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val waiting = object : AgentRuntime {
            override val kind = RuntimeKind.Codex
            override fun run(request: AgentRequest) = flow<AgentEvent> {
                emit(AgentEvent.Started(request.agent.id, ProviderSession(kind, "interrupted-native")))
                File(request.workingDirectory, "Source.kt").writeText("val incomplete = 1\n")
                File(request.workingDirectory, "Untracked.kt").writeText("val retained = true\n")
                emit(AgentEvent.Activity(request.agent.id, AgentActivityItem("uncertain", ActivityKind.Tool, "Unrecorded external operation", ActivityStatus.Started)))
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        fun git(vararg args: String): String {
            val process = ProcessBuilder(listOf("git", "-C", root.path) + args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            return output.trim()
        }
        try {
            File(root, "Source.kt").writeText("val baseline = 1\n")
            git("init", "--quiet"); git("add", ".")
            git("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost", "commit", "--quiet", "-m", "Baseline")
            File(root, "Source.kt").writeText("val staged = 2\n"); git("add", "Source.kt")
            File(root, "Source.kt").writeText("val primary = 3\n")
            val index = Files.readAllBytes(root.toPath().resolve(".git/index"))
            val claude = Scripted(RuntimeKind.ClaudeCode, listOf("{\"verdict\":\"pass\",\"summary\":\"Reviewed retained work\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
            lateinit var original: AgentRunRecord
            lateinit var firstOwner: AgentWorkspace
            AgentWorkspaceConnection.open(root, data, mapOf(waiting.kind to waiting, claude.kind to claude), background = true,
                extraTools = { firstOwner = it; emptyList() }).use { first ->
                val proposed = first.proposeTaskGraph(draft(), person)
                first.startTaskGraph("G1", proposed.graph.revision, person)
                withTimeout(10000) { started.await() }
                val running = first.until("G1") { it.task("Build the parser").graph?.runId != null }
                original = first.get(running.task("Build the parser").graph!!.runId!!)
                firstOwner.queue(original.id, AgentSubmission("queued", RuntimeKind.Codex, "Retain this follow-up", original.threadId))
            }
            val codex = Scripted(RuntimeKind.Codex, listOf("Repaired after interruption"))
            lateinit var owner: AgentWorkspace
            AgentWorkspaceConnection.open(root, data, mapOf(codex.kind to codex, claude.kind to claude), background = true,
                extraTools = { owner = it; emptyList() }).use { connection ->
                val held = connection.until("G1") { it.task("Build the parser").graph?.recovery == AgentRecovery.NeedsReview }
                assertEquals(TaskState.Waiting, held.task("Build the parser").graph?.state)
                assertEquals(AgentRunStatus.Interrupted, owner.get(original.id).status)
                assertTrue(codex.requests.isEmpty())
                assertTrue(claude.requests.isEmpty())
                assertEquals("waiting", owner.queueItems(original.threadId).single().state)
                body(connection, owner, root, original, codex, claude)
                assertEquals("Retain this follow-up", owner.queueItems(original.threadId).single().submission.prompt)
                assertContentEquals(index, Files.readAllBytes(root.toPath().resolve(".git/index")))
                assertEquals("val primary = 3\n", File(root, "Source.kt").readText())
            }
        } finally {
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    @Test fun interruptedAttemptRequiresTheDisplayedPersonRevisionAndRetriesInTheSameCheckout() = interrupted { connection, owner, _, original, codex, _ ->
        val held = connection.taskGraph("G1")
        val task = held.task("Build the parser")
        val plan = task.graph!!
        assertFailsWith<Exception> { owner.resume(original.id, owner.get(original.id).revision) }
        assertFailsWith<Exception> { connection.patchTaskGraph("G1", TaskGraphPatch(listOf(TaskGraphOp.Retry(task.id)), "bypass"), person) }
        assertFailsWith<Exception> { connection.reportTaskGraph("G1", task.id, TaskReport.Succeeded, TaskOutcome(summary = "bypass"), person) }
        assertFailsWith<Exception> { connection.recoverTaskGraph("G1", task.id, held.graph.revision, plan.attempt, TaskRecoveryAction.Retry, BoardActor(BoardActorKind.Agent, "codex")) }
        assertFailsWith<Exception> { connection.recoverTaskGraph("G1", task.id, held.graph.revision - 1, plan.attempt, TaskRecoveryAction.Retry, person) }
        assertFailsWith<Exception> { connection.recoverTaskGraph("G1", task.id, held.graph.revision, plan.attempt + 1, TaskRecoveryAction.Retry, person) }
        assertEquals(held, connection.taskGraph("G1"))
        codex.onRun = { request, _ ->
            assertEquals("val incomplete = 1\n", File(request.workingDirectory, "Source.kt").readText())
            assertTrue(File(request.workingDirectory, "Untracked.kt").exists())
        }
        connection.recoverTaskGraph("G1", task.id, held.graph.revision, plan.attempt, TaskRecoveryAction.Retry, person)
        val done = connection.until("G1") { it.task("Land it").graph?.state == TaskState.Waiting }
        assertEquals(2, done.task("Build the parser").graph?.attempt)
        assertEquals(plan.worktreeId, done.task("Build the parser").graph?.worktreeId)
        assertEquals(setOf(1, 2), done.task("Build the parser").graph?.workAttempts?.values?.toSet())
        assertEquals(AgentRunStatus.Interrupted, owner.get(original.id).status)
        assertEquals(AgentRecovery.None, owner.get(original.id).recovery)
    }

    @Test fun keepingInterruptedWorkCapturesTheExactCandidateForIndependentReviewWithoutWaivingChecks() = interrupted { connection, owner, _, original, codex, claude ->
        val held = connection.taskGraph("G1")
        val task = held.task("Build the parser")
        connection.recoverTaskGraph("G1", task.id, held.graph.revision, task.graph!!.attempt, TaskRecoveryAction.KeepWork, person)
        val reviewed = connection.until("G1") { it.task("Land it").graph?.state == TaskState.Waiting }
        val kept = reviewed.task("Build the parser")
        val candidate = owner.evidence.get(task.id).candidates.single { it.id == kept.graph?.outcome?.candidateId }
        assertTrue(candidate.complete)
        assertEquals(candidate.id, kept.graph?.outcome?.candidateId)
        assertEquals(candidate.id, reviewed.task("Review the parser").graph?.outcome?.candidateId)
        assertEquals("pass", reviewed.task("Review the parser").graph?.outcome?.verdict)
        assertTrue(codex.requests.isEmpty())
        assertEquals(1, claude.requests.size)
        assertEquals(AgentRunStatus.Interrupted, owner.get(original.id).status)
        assertNull(owner.evidence.get(task.id).acceptedCandidate)
        assertFailsWith<Exception> { connection.call("agent_taskgraph_accept", buildJsonObject {
            put("graph", "G1"); put("task", task.id); put("candidate", candidate.id); put("expectedRevision", reviewed.graph.revision)
            put("by", AgentWorkspaceJson.encodeToJsonElement(BoardActor.serializer(), person))
        }) }
    }

    @Test fun abandoningInterruptedWorkRetainsRestorableDirtyAndNewFilesBeforeRemovingItsCheckout() = interrupted { connection, owner, root, original, _, _ ->
        val held = connection.taskGraph("G1")
        val task = held.task("Build the parser")
        val tree = owner.worktrees.read(task.graph!!.worktreeId!!)
        connection.recoverTaskGraph("G1", task.id, held.graph.revision, task.graph!!.attempt, TaskRecoveryAction.Abandon, person)
        val abandoned = connection.taskGraph("G1").task("Build the parser")
        assertEquals(TaskState.Cancelled, abandoned.graph?.state)
        assertNull(abandoned.graph?.worktreeId)
        assertTrue(tree.roots.all { !File(it.path).exists() })
        val ref = owner.evidence.get(task.id).snapshots.single()
        val manifest = ConductorJson.parseToJsonElement(owner.evidence.artifacts.text(ref)).jsonObject
        assertEquals(tree.roots.size, manifest.getValue("roots").jsonArray.size)
        val saved = manifest.getValue("roots").jsonArray.single().jsonObject
        fun savedFile(path: String): String {
            val process = ProcessBuilder("git", "-C", root.path, "show", "${saved.getValue("ref").jsonPrimitive.content}:$path").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)
            return output
        }
        assertEquals("val incomplete = 1\n", savedFile("Source.kt"))
        assertEquals("val retained = true\n", savedFile("Untracked.kt"))
        assertEquals(AgentRunStatus.Interrupted, owner.get(original.id).status)
        val artifact = connection.call("agent_artifact", buildJsonObject { put("taskId", task.id); put("artifactId", ref.id) })
        assertTrue(artifact.toString().contains("worktree"))
    }

    @Test fun anAttemptPinsTheDiscoveredProfileAndOnlyARetryUsesItsRevision() = runBlocking {
        val root = Files.createTempDirectory("taskgraph-profile-root").toFile()
        val data = Files.createTempDirectory("taskgraph-profile-data")
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val requests = CopyOnWriteArrayList<AgentRequest>()
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Codex
            override fun run(request: AgentRequest) = flow {
                requests += request
                val first = requests.size == 1
                val session = ProviderSession(kind, "profile-${requests.size}")
                emit(AgentEvent.Started(request.agent.id, session))
                if (first) release.await()
                emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "attempt ${requests.size}", !first,
                    failure = if (first) "Try the next revision" else null, session = session)))
            }
        }
        try {
            AgentWorkspaceConnection.open(root, data, mapOf(runtime.kind to runtime),
                discover = { ProviderCapability(it, defaultModel = "model-a",
                    effort = EffortSupport(listOf(NativeEffort("low"), NativeEffort("high")), source = "fixture")) }).use { connection ->
                suspend fun save(profile: AgentProfile, revision: Long? = null): AgentProfile {
                    val result = connection.call("agent_profile_save", buildJsonObject {
                        put("profile", AgentWorkspaceJson.encodeToJsonElement(AgentProfile.serializer(), profile))
                        put("by", AgentWorkspaceJson.encodeToJsonElement(BoardActor.serializer(), person))
                        revision?.let { put("expectedRevision", it) }
                    })
                    return AgentWorkspaceJson.decodeFromJsonElement(AgentProfile.serializer(), result)
                }
                val first = save(AgentProfile("builder", "Builder", RuntimeKind.Codex, "model-a", "high", "Find the smallest fix.",
                    tools = ToolPolicy(allow = listOf("Read"), deny = listOf("Network"))))
                val seat = TaskSeat(profile = first.id)
                val discovered = connection.call("agent_taskgraph_seats", buildJsonObject {
                    put("seat", AgentWorkspaceJson.encodeToJsonElement(TaskSeat.serializer(), seat))
                }).jsonObject.getValue("resolved").let { AgentWorkspaceJson.decodeFromJsonElement(ResolvedTaskSeat.serializer(), it) }
                val proposed = connection.proposeTaskGraph(TaskGraphDraft("Profile", tasks = listOf(
                    TaskGraphOp.Add("Build it", key = "build", seat = seat),
                    TaskGraphOp.Add("Accept it", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("build"))),
                )), person)
                connection.startTaskGraph("G1", proposed.graph.revision, person)
                withTimeout(10_000) { while (requests.isEmpty()) delay(10) }
                val pinned = connection.taskGraph("G1").task("Build it").graph!!.resolvedSeat
                assertEquals(discovered, pinned)
                assertEquals("Builder", requests.single().agent.name)
                assertEquals("model-a", requests.single().agent.model)
                assertEquals(NativeEffort("high"), requests.single().agent.effort)
                assertTrue("Find the smallest fix." in requests.single().agent.instructions)
                assertEquals(listOf("Network"), requests.single().agent.tools.deny)
                assertFalse(requests.single().agent.tools.allowWrites)
                save(first.copy(model = "model-b", effort = "low", instructions = "Test the boundary cases."), first.revision)
                assertEquals(pinned, connection.taskGraph("G1").task("Build it").graph!!.resolvedSeat)
                connection.pauseTaskGraph("G1", "Inspect the first attempt", person)
                release.complete(Unit)
                connection.until("G1") { it.task("Build it").graph?.state == TaskState.Failed }
                connection.patchTaskGraph("G1", TaskGraphPatch(listOf(TaskGraphOp.Retry("T1")), "Use the updated profile"), person)
                connection.startTaskGraph("G1", null, person)
                val done = connection.until("G1") { it.task("Accept it").graph?.state == TaskState.Waiting }.task("Build it").graph!!
                assertEquals(2, done.attempt)
                assertEquals(2L, done.resolvedSeat?.profileRevision)
                assertEquals("model-b", requests[1].agent.model)
                assertEquals(NativeEffort("low"), requests[1].agent.effort)
                assertTrue("Test the boundary cases." in requests[1].agent.instructions)
                assertEquals(1L, pinned?.profileRevision)
            }
        } finally {
            release.complete(Unit)
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    @Test fun aLateSettlementCannotChangeTheNextAttempt() = runBlocking {
        val root = Files.createTempDirectory("taskgraph-late-root").toFile()
        val data = Files.createTempDirectory("taskgraph-late-data")
        val dependencies = koinApplication {}
        val owner = Graph(dependencyAdapter = KoinDependencyAdapter(dependencies))
        try {
            AgentWorkspace(root, data, emptyMap()).use { workspace ->
                workspace.board.propose(draft(), person)
                workspace.board.advance("G1", "T1") { task, plan ->
                    task.copy(graph = plan.copy(state = TaskState.Running, attempt = 2, seat = plan.seat?.copy(access = TaskAccess.Read)))
                }
                val scope = TaskGraphScope(owner, workspace, "G1")
                try {
                    val before = workspace.board.view("G1")
                    val revision = workspace.board.revision
                    scope.coordinator.send(CoordinatorMessage.Settled("T1", 1, TaskState.Failed,
                        TaskOutcome(summary = "Late failure", tokens = 100, files = listOf("wrong.kt"), log = "hangar:old")))
                    scope.coordinator.send(CoordinatorMessage.Settled("T1", 2, TaskState.Succeeded, TaskOutcome(summary = "Current")))
                    withTimeout(5_000) {
                        while (workspace.board.get("T1").graph?.outcome?.summary != "Current") delay(10)
                    }
                    val settled = workspace.board.get("T1").graph!!
                    assertEquals(revision + 2, workspace.board.revision)
                    assertEquals(before.graph.revision + 2, workspace.board.graph("G1").revision)
                    assertEquals(2, workspace.board.coordination("G1").handoffs.single().attempt)
                    assertEquals(2, settled.outcome?.attempt)
                    assertEquals(TaskState.Succeeded, settled.state)
                    assertTrue(settled.outcome?.files.orEmpty().isEmpty())
                    assertNull(settled.outcome?.tokens)
                    assertNull(settled.outcome?.log)
                } finally { scope.close() }
            }
        } finally {
            owner.close()
            dependencies.close()
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }


    @Test fun panelRunsBlindReadOnlyLensesAndPublishesOnlyVerifiedFindings() {
        val claim = """{"verdict":"repair","summary":"Lens claim","candidate":"{{candidate}}","findings":[{"title":"UNCONFIRMED_SENTINEL","detail":"Independent lens claim","severity":"high","sourcePath":"Source.kt","line":1}]}"""
        val empty = """{"verdict":"pass","summary":"No confirmed defects","candidate":"{{candidate}}","findings":[]}"""
        val codex = Scripted(RuntimeKind.Codex, listOf("WRITER_PRIVATE_REASONING", claim))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(empty, empty))
        workspace(codex, claude) { connection, _, _ ->
            val writer = codex.onRun
            codex.onRun = { request, number ->
                writer(request, number)
                if (!request.agent.tools.allowWrites) assertFailsWith<Exception> {
                    connection.call("agent_private_access", buildJsonObject { put("runId", requireNotNull(request.environment[AgentRequest.RunVariable])) })
                }
            }
            claude.onRun = { request, number ->
                val args = buildJsonObject { put("runId", requireNotNull(request.environment[AgentRequest.RunVariable])) }
                if (number == 1) assertFailsWith<Exception> { connection.call("agent_private_access", args) }
                else connection.call("agent_private_access", args)
            }
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Panel", tasks = listOf(
                TaskGraphOp.Add("Build", key = "build", seat = TaskSeat(RuntimeKind.Codex, access = TaskAccess.Write)),
                TaskGraphOp.Add("Panel", key = "panel", seat = TaskSeat(RuntimeKind.ClaudeCode, access = TaskAccess.Read,
                    lenses = listOf("codex-correctness", "claude-security")), contract = WorkflowContract.Decision,
                    dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("panel", TaskCondition.Pass))),
            )), person)
            assertEquals(setOf(RuntimeKind.Codex.kind, RuntimeKind.ClaudeCode.kind), proposed.graph.envelope.agents.toSet())
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val view = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting || it.graph.status == TaskGraphStatus.Failed }
            assertEquals(TaskState.Waiting, view.task("Accept").graph?.state, view.toString())
            val plan = view.task("Panel").graph!!
            assertEquals("pass", plan.outcome?.verdict)
            assertTrue(plan.outcome!!.summary.contains("1 reported findings, 0 confirmed, 0 merged"))
            assertEquals(360L, plan.outcome?.tokens)
            assertEquals(view.task("Build").graph?.outcome?.candidateId, plan.outcome?.candidateId)
            assertEquals(2, codex.requests.size)
            assertEquals(2, claude.requests.size)
            val lenses = listOf(codex.requests.last(), claude.requests.first())
            assertTrue(lenses.all { !it.agent.tools.allowWrites && it.resume == null && !it.persistSession })
            assertTrue(lenses.none { "WRITER_PRIVATE_REASONING" in it.prompt || "UNCONFIRMED_SENTINEL" in it.prompt })
            assertTrue(claude.requests.last().prompt.contains("UNCONFIRMED_SENTINEL"))
            assertEquals(listOf(1L, 1L), plan.resolvedSeat?.lenses?.map { it.profileRevision })
            assertEquals(3, connection.get(plan.runId!!).turnUsage?.turns)
            val evidence = connection.call("agent_task_graph", buildJsonObject { put("taskId", "T1") })
                .jsonObject.getValue("task").let { AgentWorkspaceJson.decodeFromJsonElement(AgentTaskEvidence.serializer(), it) }
            assertTrue(evidence.findings.isEmpty())
        }
    }

    @Test fun verifiedPanelFindingsRepairTheWriterAndStayBoundToTheirOriginalCandidate() {
        val claim = """{"verdict":"repair","summary":"Wrong value","candidate":"{{candidate}}","findings":[{"title":"Wrong value","detail":"Source.kt has the first attempt","severity":"high","sourcePath":"Source.kt","line":1}]}"""
        val verification = claim.replace("\"line\":1", "\"line\":1,\"confirms\":[\"lens-0:0\"]")
        val empty = """{"verdict":"pass","summary":"No remaining defect","candidate":"{{candidate}}","findings":[]}"""
        val codex = Scripted(RuntimeKind.Codex, listOf("Built it", claim, "Fixed it", empty))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(empty, verification, empty, empty))
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Panel repair", tasks = listOf(
                TaskGraphOp.Add("Build", key = "build", seat = TaskSeat(RuntimeKind.Codex, access = TaskAccess.Write)),
                TaskGraphOp.Add("Panel", key = "panel", seat = TaskSeat(RuntimeKind.ClaudeCode,
                    lenses = listOf("codex-correctness", "claude-security")), contract = WorkflowContract.Decision,
                    dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("panel", TaskCondition.Pass))),
            )), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val view = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting || it.graph.status == TaskGraphStatus.Paused }
            assertEquals(TaskState.Waiting, view.task("Accept").graph?.state, view.toString())
            val build = view.task("Build").graph!!
            val panel = view.task("Panel").graph!!
            assertEquals(2, build.attempt)
            assertEquals(2, panel.attempt)
            assertEquals("pass", panel.outcome?.verdict)
            val evidence = connection.call("agent_task_graph", buildJsonObject { put("taskId", "T1") })
                .jsonObject.getValue("task").let { AgentWorkspaceJson.decodeFromJsonElement(AgentTaskEvidence.serializer(), it) }
            val finding = evidence.findings.single()
            assertEquals(listOf("codex-correctness"), finding.lenses)
            assertEquals("verify", finding.confirmation?.participant)
            assertEquals(finding.producerRunId, finding.confirmation?.producerRunId)
            assertNotEquals(build.outcome?.candidateId, finding.candidateId)
            assertEquals(build.outcome?.candidateId, finding.resolvedByCandidate)
            assertTrue(codex.requests[2].prompt.contains("Wrong value"))
            assertEquals(960L, view.graph.tokensUsed)
        }
    }

    @Test fun graphChecksBindTheWritingCandidateAndRunAgainAfterRepair() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built", "Repaired"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(
            "{\"verdict\":\"repair\",\"summary\":\"Handle empty input\",\"candidate\":\"{{candidate}}\",\"findings\":[]}",
            "{\"verdict\":\"pass\",\"summary\":\"Verified\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        val candidates = mutableListOf<String>()
        workspace(codex, claude, workflowCheck = { owner, task, stage ->
            assertEquals("T1", task)
            assertEquals(listOf("verify-parser"), owner.taskEvidence(task).requiredChecks)
            val candidate = requireNotNull(stage.candidateId)
            assertEquals(candidate, owner.captureCandidate(task).id)
            if (candidates.isNotEmpty()) {
                assertNotEquals(candidates.last(), candidate)
                assertTrue(assertFails { owner.evidence.accept(task, candidate) }.message.orEmpty().contains("Required kernel checks"))
            }
            candidates += candidate
            owner.evidence.check(task, AgentCandidateCheck("verify-parser", candidate,
                CheckResult(listOf("verify-parser"), CheckOutcome.Passed, 0, revision = candidate, coverage = CheckCoverage.Complete), "kernel"))
            WorkflowCheckResult(true, "Verified $candidate", "receipt-${candidates.size}")
        }) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Checked repair", tasks = listOf(
                TaskGraphOp.Add("Build", key = "build", seat = TaskSeat(RuntimeKind.Codex, access = TaskAccess.Write)),
                TaskGraphOp.Add("Check", key = "check", kind = TaskKind.Check, check = "verify-parser", dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Review", key = "review", seat = TaskSeat(RuntimeKind.ClaudeCode), contract = WorkflowContract.Decision,
                    dependsOn = listOf(TaskDependency("check"))),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("review", TaskCondition.Pass))),
            )), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val view = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting }
            assertEquals(2, candidates.size)
            assertEquals(2, view.task("Check").graph?.attempt)
            assertEquals(candidates.last(), view.task("Check").graph?.outcome?.candidateId)
            assertEquals(candidates.last(), view.task("Build").graph?.outcome?.candidateId)
            assertEquals(listOf("receipt-2"), view.task("Check").graph?.outcome?.checks?.map { it.receipt })
        }
    }

    @Test fun aRepairMovesTheWriterUpItsLadderAndTheNextAttemptRunsOnTheStrongerSeat() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built", "Repaired on the stronger seat"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(
            "{\"verdict\":\"repair\",\"summary\":\"Empty input crashes the parser\",\"candidate\":\"{{candidate}}\",\"findings\":[]}",
            "{\"verdict\":\"pass\",\"summary\":\"Verified\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Laddered repair", tasks = listOf(
                TaskGraphOp.Add("Build", key = "build", seat = TaskSeat(RuntimeKind.Codex, model = "small", access = TaskAccess.Write,
                    escalate = listOf(TaskSeat(RuntimeKind.Codex, model = "large")))),
                TaskGraphOp.Add("Review", key = "review", seat = TaskSeat(RuntimeKind.ClaudeCode), contract = WorkflowContract.Decision,
                    dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("review", TaskCondition.Pass))),
            )), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val view = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting }
            assertEquals(listOf("small", "large"), codex.requests.map { it.agent.model })
            assertTrue(codex.requests.all { it.agent.tools.allowWrites })
            assertTrue("Empty input crashes the parser" in codex.requests[1].prompt)
            val build = requireNotNull(view.task("Build").graph)
            assertEquals(TaskSeat(RuntimeKind.Codex, model = "large", access = TaskAccess.Write), build.seat)
            assertEquals("large", build.resolvedSeat?.seat?.model)
            assertEquals(2, build.attempt)
            assertTrue(view.task("Build").history.any { it.change == "Escalated to Codex · large · write" })
            assertEquals("pass", view.task("Review").graph?.outcome?.verdict)
        }
    }

    @Test fun aFailedCheckReachesTheReviewWhichEscalatesTheWriterAndTheCheckRunsAgainOnTheStrongerSeat() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built", "Repaired on the stronger seat"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(
            "{\"verdict\":\"repair\",\"summary\":\"The parser check fails on empty input\",\"candidate\":\"{{candidate}}\",\"findings\":[]}",
            "{\"verdict\":\"pass\",\"summary\":\"Check passes\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        var runs = 0
        workspace(codex, claude, workflowCheck = { owner, task, stage ->
            val candidate = requireNotNull(stage.candidateId)
            runs += 1
            val passed = runs > 1
            owner.evidence.check(task, AgentCandidateCheck("verify-parser", candidate,
                CheckResult(listOf("verify-parser"), if (passed) CheckOutcome.Passed else CheckOutcome.Failed, if (passed) 0 else 1,
                    revision = candidate, coverage = CheckCoverage.Complete), "kernel"))
            WorkflowCheckResult(passed, if (passed) "verify-parser passed" else "verify-parser failed: empty input throws", "receipt-$runs")
        }) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Checked ladder", tasks = listOf(
                TaskGraphOp.Add("Build", key = "build", seat = TaskSeat(RuntimeKind.Codex, model = "small", access = TaskAccess.Write,
                    escalate = listOf(TaskSeat(RuntimeKind.Codex, model = "large")))),
                TaskGraphOp.Add("Check", key = "check", kind = TaskKind.Check, check = "verify-parser", dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Review", key = "review", seat = TaskSeat(RuntimeKind.ClaudeCode), contract = WorkflowContract.Decision,
                    dependsOn = listOf(TaskDependency("check", TaskCondition.Always))),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("review", TaskCondition.Pass))),
            )), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val view = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting }
            assertEquals(2, runs)
            assertEquals(listOf("small", "large"), codex.requests.map { it.agent.model })
            assertTrue("verify-parser failed" in claude.requests[0].prompt)
            assertEquals(TaskState.Succeeded, view.task("Check").graph?.state)
            assertEquals(listOf("receipt-2"), view.task("Check").graph?.outcome?.checks?.map { it.receipt })
            assertEquals("large", view.task("Build").graph?.seat?.model)
            assertEquals("pass", view.task("Review").graph?.outcome?.verdict)
        }
    }

    @Test fun repairReusesTheWritingTaskAndCandidateCheckoutBeforeThePersonGate() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built the parser in Source.kt", "Handled empty input"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(
            "{\"verdict\":\"repair\",\"summary\":\"Empty input crashes the parser\",\"candidate\":\"{{candidate}}\",\"findings\":[{\"title\":\"Empty input\",\"detail\":\"Handle empty input\",\"severity\":\"high\",\"sourcePath\":\"Source.kt\",\"line\":1}]}",
            "{\"verdict\":\"pass\",\"summary\":\"ok\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        workspace(codex, claude) { connection, root, worktrees ->
            suspend fun evidence() = connection.call("agent_task_graph", buildJsonObject { put("taskId", "T1") })
                .jsonObject.getValue("task").let { AgentWorkspaceJson.decodeFromJsonElement(AgentTaskEvidence.serializer(), it) }
            claude.onRun = { request, number ->
                assertEquals("val attempt = $number\n", File(request.workingDirectory, "Source.kt").readText())
                if (number == 1) {
                    val snapshots = evidence().candidates
                    val candidate = snapshots.last()
                    assertFailsWith<Exception> {
                        connection.call("agent_finding", buildJsonObject {
                            put("taskId", "T1")
                            put("finding", AgentWorkspaceJson.encodeToJsonElement(AgentFinding.serializer(), AgentFinding("wrong-candidate",
                                snapshots.first().id, request.environment.getValue(AgentRequest.RunVariable), "claudecode",
                                "Wrong checkout", "This was not assigned to the reviewer", "high")))
                        })
                    }
                    assertEquals(candidate.id, request.outputSchema!!.getValue("properties").jsonObject.getValue("candidate").jsonObject.getValue("enum").jsonArray.single().jsonPrimitive.content)
                }
            }
            codex.onRun = { request, number ->
                File(request.workingDirectory, "Source.kt").writeText("val attempt = $number\n")
                if (number == 2) {
                    val captured = connection.call("agent_candidate_capture", buildJsonObject { put("taskId", "T1") })
                        .let { AgentWorkspaceJson.decodeFromJsonElement(AgentCandidate.serializer(), it) }
                    connection.call("agent_finding_resolve", buildJsonObject {
                        put("taskId", "T1"); put("findingId", evidence().findings.single().id); put("candidateId", captured.id)
                        put("reason", "The second attempt handles empty input")
                    })
                }
            }
            val proposed = connection.proposeTaskGraph(draft(), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val waiting = connection.until("G1") { it.task("Land it").graph?.state == TaskState.Waiting }
            assertEquals(3, waiting.tasks.size)
            val build = waiting.task("Build the parser")
            val review = waiting.task("Review the parser")
            assertEquals(2, build.graph?.attempt)
            assertEquals(2, review.graph?.attempt)
            assertEquals("pass", review.graph?.outcome?.verdict)
            assertEquals("T2", build.graph?.repairOf)
            assertEquals(BoardStage.Review, build.stage)
            assertEquals(480, waiting.graph.tokensUsed)
            assertEquals(2, codex.requests.size)
            assertEquals(2, claude.requests.size)
            assertTrue("Empty input crashes the parser" in codex.requests[1].prompt)
            assertTrue(claude.requests.all { "Recorded task summary" in it.prompt && "Source.kt" in it.prompt })
            assertTrue("attempt 1" in claude.requests[0].prompt)
            assertTrue("attempt 2" in claude.requests[1].prompt)
            assertTrue(claude.requests.all { listOf("Handoff G1-H", "Changed paths:", "Checks:", "Open questions:", "Decisions:", "Session logs:").all(it.prompt::contains) })
            assertTrue(claude.requests.all { !it.agent.tools.allowWrites })
            val path = File(codex.requests.first().workingDirectory).canonicalFile
            assertNotEquals(root.canonicalFile, path)
            assertTrue((codex.requests + claude.requests).all { File(it.workingDirectory).canonicalFile == path })
            val owned = worktrees.read(requireNotNull(build.graph?.worktreeId))
            assertEquals(path, File(owned.roots.single().path).canonicalFile)
            codex.requests.forEach { assertEquals(owned.id, worktrees.list(it.environment.getValue(AgentRequest.RunVariable)).single().id) }
            assertEquals("val baseline = 1\n", File(root, "Source.kt").readText())
            val candidate = requireNotNull(build.graph?.outcome?.candidateId)
            val record = evidence()
            assertTrue(record.candidates.size >= 3)
            assertEquals(candidate, record.findings.single().resolvedByCandidate)
            assertEquals(candidate, review.graph?.outcome?.candidateId)
            assertEquals(candidate, waiting.handoffs.getValue("T1").candidate)
            assertEquals(2, waiting.handoffs.getValue("T1").attempt)
            val summary = waiting.summaries.getValue("T1")
            assertEquals(candidate, summary.candidate)
            assertEquals(2, summary.attempt)
            assertEquals(summary.text(), waiting.handoffs.getValue("T1").done)
            assertTrue(summary.findings.isEmpty())
            assertTrue(claude.requests.last().prompt.contains(candidate))
            assertNotEquals(record.findings.single().candidateId, candidate)
            assertEquals(setOf(1, 2), build.graph?.workAttempts?.values?.toSet())
            assertFailsWith<Exception> {
                connection.call("agent_finding", buildJsonObject {
                    put("taskId", "T1")
                    put("finding", AgentWorkspaceJson.encodeToJsonElement(AgentFinding.serializer(), AgentFinding("old-attempt",
                        candidate, claude.requests.first().environment.getValue(AgentRequest.RunVariable), "claudecode",
                        "Stale review", "An earlier attempt cannot review the repair", "high")))
                })
            }
            val data = path.parentFile.parentFile.parentFile
            (codex.requests + claude.requests).forEach { request ->
                val saved = File(data, "requests/${request.environment.getValue(AgentRequest.RunVariable)}.json")
                val submitted = ConductorJson.decodeFromString(AgentSubmission.serializer(), saved.readText())
                assertTrue(submitted.prompt.length <= 8000)
            }
            val shape = connection.taskGraphShape("G1")
            assertEquals(setOf("T1", "T2", "T3"), shape.nodes.mapNotNull { it.attributes["task"] }.toSet())
            assertEquals(setOf("T1", "T2"), shape.wires.map { it.consumerPort }.toSet())
            assertFailsWith<Exception> { connection.reportTaskGraph("G1", "T3", TaskReport.Succeeded, TaskOutcome(summary = "Landed"),
                BoardActor(BoardActorKind.Agent, "claude", "claude:lead-session")) }
            connection.reportTaskGraph("G1", "T3", TaskReport.Succeeded, TaskOutcome(summary = "Landed"), person)
            val finished = connection.until("G1") { it.graph.status != TaskGraphStatus.Running }
            assertEquals(TaskGraphStatus.Finished, finished.graph.status)
            assertEquals("accepted", finished.task("Land it").graph?.outcome?.verdict)
        }
    }

    @Test fun aStaleDecisionContinuesTheSameReviewAttemptUntilItNamesTheCandidate() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf(
            "{\"verdict\":\"pass\",\"summary\":\"Old checkout\",\"candidate\":\"stale\",\"findings\":[]}",
            "{\"verdict\":\"pass\",\"summary\":\"Reviewed the assigned candidate\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        workspace(codex, claude) { connection, _, _ ->
            claude.onRun = { _, number ->
                if (number == 2) {
                    val current = connection.taskGraph("G1")
                    assertEquals(TaskState.Running, current.task("Review the parser").graph?.state)
                    assertEquals(1, current.task("Review the parser").graph?.attempt)
                    assertEquals(TaskState.Pending, current.task("Land it").graph?.state)
                    assertTrue(current.task("Review the parser").graph?.note.orEmpty().contains("Stale Decision"))
                }
            }
            val proposed = connection.proposeTaskGraph(draft(), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val waiting = connection.until("G1") { it.task("Land it").graph?.state == TaskState.Waiting }
            assertEquals(2, claude.requests.size)
            assertEquals(1, waiting.task("Review the parser").graph?.attempt)
            assertEquals("Reviewed the assigned candidate", waiting.task("Review the parser").graph?.outcome?.summary)
            assertEquals(waiting.task("Build the parser").graph?.outcome?.candidateId, waiting.task("Review the parser").graph?.outcome?.candidateId)
            assertEquals(360, waiting.graph.tokensUsed)
            assertEquals(claude.requests.first().workingDirectory, claude.requests.last().workingDirectory)
        }
    }

    @Test fun malformedAndInvalidStructuredReviewsHoldThePersonGate() {
        val valid = """{"title":"Defect","detail":"Fix the value","severity":"high","sourcePath":"Source.kt","line":1}"""
        val invalid = valid.replace("\"line\":1", "\"line\":999")
        val reviews = listOf(
            """{"verdict":"pass","summary":"Missing findings","candidate":"{{candidate}}"}""" to 0,
            """{"verdict":"repair","summary":"Invalid location","candidate":"{{candidate}}","findings":[$valid,$invalid]}""" to 0,
            """{"verdict":"pass","summary":"Contradicts findings","candidate":"{{candidate}}","findings":[$valid]}""" to 1,
        )
        reviews.forEach { (reply, retained) ->
            val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
            val claude = Scripted(RuntimeKind.ClaudeCode, listOf(reply))
            workspace(codex, claude) { connection, _, _ ->
                val proposed = connection.proposeTaskGraph(draft(), person)
                connection.startTaskGraph("G1", proposed.graph.revision, person)
                val stopped = connection.until("G1") { it.task("Review the parser").graph?.state == TaskState.Failed }
                assertEquals(TaskState.Pending, stopped.task("Land it").graph?.state)
                assertTrue(stopped.task("Review the parser").graph?.outcome?.summary.orEmpty().startsWith("Invalid structured review:"))
                val evidence = connection.call("agent_task_graph", buildJsonObject { put("taskId", "T1") })
                    .jsonObject.getValue("task").let { AgentWorkspaceJson.decodeFromJsonElement(AgentTaskEvidence.serializer(), it) }
                assertEquals(retained, evidence.findings.size)
                evidence.findings.forEach { assertEquals(claude.requests.single().environment.getValue(AgentRequest.RunVariable), it.producerRunId) }
            }
        }
    }

    @Test fun aReviewCannotChangeItsCandidateDuringTheTurn() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("""{"verdict":"pass","summary":"Changed it","candidate":"{{candidate}}","findings":[]}"""))
        claude.onRun = { request, _ -> File(request.workingDirectory, "Source.kt").writeText("val changedByReviewer = 1\n") }
        workspace(codex, claude) { connection, root, _ ->
            val proposed = connection.proposeTaskGraph(draft(), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val stopped = connection.until("G1") { it.task("Review the parser").graph?.state == TaskState.Failed }
            val reason = stopped.task("Review the parser").graph?.outcome?.summary.orEmpty()
            assertEquals("The review handoff candidate is stale or incomplete", reason)
            assertEquals(1, claude.requests.size)
            assertTrue(connection.list(50).any { it.failure == "The review candidate changed during the turn" })
            assertEquals(TaskState.Pending, stopped.task("Land it").graph?.state)
            assertEquals("val baseline = 1\n", File(root, "Source.kt").readText())
        }
    }

    @Test fun eitherNativeWriterStopsAtItsReportedBudgetAndRetainsTheExactAttempt() {
        for (provider in listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode)) {
            val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
            val claude = Scripted(RuntimeKind.ClaudeCode, listOf("Built it"))
            val writer = if (provider == RuntimeKind.Codex) codex else claude
            writer.liveUsage += listOf(AgentUsage(inputTokens = 70, outputTokens = 10),
                AgentUsage(inputTokens = 70, outputTokens = 10), AgentUsage(inputTokens = 90, outputTokens = 10))
            workspace(codex, claude) { connection, _, _ ->
                val build = draft().tasks.first().copy(seat = TaskSeat(provider, access = TaskAccess.Write, budget = AgentBudget(maxTokens = 100)))
                val proposed = connection.proposeTaskGraph(draft().copy(tasks = listOf(build,
                    TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("build"))))), person)
                connection.startTaskGraph("G1", proposed.graph.revision, person)
                val held = connection.until("G1") { it.task("Build the parser").graph?.state == TaskState.Waiting }
                val plan = held.task("Build the parser").graph!!
                val run = connection.get(plan.runId!!)
                assertEquals(AgentRunStatus.Interrupted, run.status)
                assertEquals(AgentRecovery.NeedsReview, plan.recovery)
                assertEquals(100L, run.budget.tokens)
                assertEquals(100L, plan.outcome?.tokens)
                assertEquals(BoardWorkState.Asking, run.boardWork("hangar:${run.threadId}").state)
                assertNotNull(run.budget.warning)
                assertNotNull(run.budget.exceeded)
                assertEquals(100L, writer.requests.single().agent.budget.maxTokens)
                assertNotNull(plan.worktreeId)
                assertEquals("val attempt = 1\n", File(writer.requests.single().workingDirectory, "Source.kt").readText())
                assertEquals(TaskState.Pending, held.task("Accept").graph?.state)
                assertEquals(1, writer.requests.size)
                assertTrue(plan.outcome?.summary.orEmpty().contains("budget reached"))
            }
        }
    }

    @Test fun usageLimitedWriterRetainsItsCheckoutWhileIndependentClaudeWorkFinishes() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("Independent work"))
        codex.limit = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded", System.currentTimeMillis() + 500)
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Limited writer", tasks = listOf(
                draft().tasks.first(),
                TaskGraphOp.Add("Independent Claude", seat = TaskSeat(RuntimeKind.ClaudeCode)),
                TaskGraphOp.Add("Accept", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("build"))),
                TaskGraphOp.Add("Failure branch", kind = TaskKind.Gate, dependsOn = listOf(TaskDependency("build", TaskCondition.Failed, required = false)))
            )), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val held = connection.until("G1") { it.task("Build the parser").graph?.state == TaskState.Limited && it.task("Independent Claude").graph?.state == TaskState.Succeeded }
            val build = held.task("Build the parser")
            val plan = build.graph!!
            val run = connection.get(plan.runId!!)
            assertEquals(AgentRunStatus.Limited, run.status)
            assertEquals(run.usageLimit, plan.outcome?.usageLimit)
            assertEquals(TaskGraphStatus.Running, held.graph.status)
            assertEquals(TaskState.Pending, held.task("Accept").graph?.state)
            assertEquals(TaskState.Pending, held.task("Failure branch").graph?.state)
            assertNotNull(plan.worktreeId)
            delay(1000)
            assertEquals(1, codex.requests.size)
            assertEquals("val attempt = 1\n", File(codex.requests.single().workingDirectory, "Source.kt").readText())
            assertFailsWith<Exception> { connection.resumeTaskGraphAfterLimit("G1", build.id, held.graph.revision, plan.attempt, true, BoardActor(BoardActorKind.Agent, "codex")) }
            assertFailsWith<Exception> { connection.resumeTaskGraphAfterLimit("G1", build.id, held.graph.revision - 1, plan.attempt, true, person) }
            assertFailsWith<Exception> { connection.resumeTaskGraphAfterLimit("G1", build.id, held.graph.revision, plan.attempt + 1, true, person) }
            assertFailsWith<Exception> { connection.reportTaskGraph("G1", build.id, TaskReport.Succeeded, TaskOutcome(summary = "bypass"), person) }
            assertEquals(held, connection.taskGraph("G1"))
            codex.limit = null
            codex.onRun = { request, _ -> assertEquals("val attempt = 1\n", File(request.workingDirectory, "Source.kt").readText()) }
            connection.resumeTaskGraphAfterLimit("G1", build.id, held.graph.revision, plan.attempt, true, person)
            val done = connection.until("G1") { it.task("Accept").graph?.state == TaskState.Waiting }
            val next = done.task("Build the parser").graph!!
            assertEquals(2, next.attempt)
            assertEquals(plan.worktreeId, next.worktreeId)
            assertNotEquals(plan.runId, next.runId)
            assertNull(next.resumeAtReset)
            assertNull(next.outcome?.usageLimit)
            assertEquals(TaskState.Skipped, done.task("Failure branch").graph?.state)
        }
    }

    @Test fun selectedResetRetryWaitsForGraphResumeCanBeCancelledAndRunsOnlyOnce() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Limited"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("Idle"))
        codex.limit = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded", System.currentTimeMillis() + 500)
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("One retry", tasks = listOf(draft().tasks.first())), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val held = connection.until("G1") { it.tasks.single().graph?.state == TaskState.Limited }
            connection.pauseTaskGraph("G1", "Wait for owner", person)
            val paused = connection.taskGraph("G1")
            val task = paused.tasks.single()
            connection.resumeTaskGraphAfterLimit("G1", task.id, paused.graph.revision, 1, true, person)
            delay(750)
            assertEquals(1, codex.requests.size)
            val selected = connection.taskGraph("G1")
            assertNotNull(selected.tasks.single().graph?.resumeAtReset)
            connection.resumeTaskGraphAfterLimit("G1", task.id, selected.graph.revision, 1, false, person)
            val cancelled = connection.taskGraph("G1")
            connection.startTaskGraph("G1", cancelled.graph.revision, person)
            delay(500)
            assertEquals(1, codex.requests.size)
            val waiting = connection.taskGraph("G1")
            assertNull(waiting.tasks.single().graph?.resumeAtReset)
            connection.resumeTaskGraphAfterLimit("G1", task.id, waiting.graph.revision, 1, true, person)
            val second = connection.until("G1") { it.tasks.single().graph?.let { it.state == TaskState.Limited && it.attempt == 2 } == true }
            assertNull(second.tasks.single().graph?.resumeAtReset)
            assertEquals(held.tasks.single().graph?.worktreeId, second.tasks.single().graph?.worktreeId)
            delay(750)
            assertEquals(2, codex.requests.size)
        }
    }

    @Test fun selectedResetRetrySurvivesOwnerRestartAndConsumesTheChoiceOnce() = runBlocking {
        val root = Files.createTempDirectory("taskgraph-limit-root").toFile()
        val data = Files.createTempDirectory("taskgraph-limit-data")
        val codex = Scripted(RuntimeKind.Codex, listOf("Limited", "Resumed"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("Idle"))
        codex.limit = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded", System.currentTimeMillis() + 1000)
        try {
            File(root, "Source.kt").writeText("val baseline = 1\n")
            listOf(listOf("init", "--quiet"), listOf("add", "."),
                listOf("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost", "commit", "--quiet", "-m", "Baseline")).forEach { args ->
                val process = ProcessBuilder(listOf("git", "-C", root.path) + args).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { output }
            }
            lateinit var checkout: String
            AgentWorkspaceConnection.open(root, data, mapOf(codex.kind to codex, claude.kind to claude), background = true).use { connection ->
                val proposed = connection.proposeTaskGraph(TaskGraphDraft("Restart limited", tasks = listOf(draft().tasks.first())), person)
                connection.startTaskGraph("G1", proposed.graph.revision, person)
                val held = connection.until("G1") { it.tasks.single().graph?.state == TaskState.Limited }
                connection.pauseTaskGraph("G1", "Wait across restart", person)
                val paused = connection.taskGraph("G1")
                connection.resumeTaskGraphAfterLimit("G1", paused.tasks.single().id, paused.graph.revision, 1, true, person)
                checkout = requireNotNull(held.tasks.single().graph?.worktreeId)
            }
            codex.limit = null
            delay(1100)
            AgentWorkspaceConnection.open(root, data, mapOf(codex.kind to codex, claude.kind to claude), background = true).use { connection ->
                val paused = connection.taskGraph("G1")
                assertEquals(TaskGraphStatus.Paused, paused.graph.status)
                assertEquals(TaskState.Limited, paused.tasks.single().graph?.state)
                assertNotNull(paused.tasks.single().graph?.resumeAtReset)
                assertEquals(1, codex.requests.size)
                connection.startTaskGraph("G1", paused.graph.revision, person)
                val done = connection.until("G1") { it.graph.status == TaskGraphStatus.Finished }
                assertEquals(2, done.tasks.single().graph?.attempt)
                assertNull(done.tasks.single().graph?.resumeAtReset)
                assertEquals(checkout, done.tasks.single().graph?.worktreeId)
                assertEquals(2, codex.requests.size)
            }
        } finally {
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    @Test fun unknownResetRequiresManualRetryAndNeverInventsATime() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Done"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("Idle"))
        codex.limit = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded")
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(TaskGraphDraft("Unknown reset", tasks = listOf(draft().tasks.first())), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val held = connection.until("G1") { it.tasks.single().graph?.state == TaskState.Limited }
            val task = held.tasks.single()
            assertFailsWith<Exception> { connection.resumeTaskGraphAfterLimit("G1", task.id, held.graph.revision, 1, true, person) }
            assertTrue("reset epoch millis unknown" in TaskGraphText.render(held))
            codex.limit = null
            connection.patchTaskGraph("G1", TaskGraphPatch(listOf(TaskGraphOp.Retry(task.id)), "Person retries", held.graph.revision), person)
            val done = connection.until("G1") { it.graph.status == TaskGraphStatus.Finished }
            assertEquals(2, done.tasks.single().graph?.attempt)
        }
    }

    @Test fun aFailedTaskPausesTheGraphUntilAPersonRetriesIt() {
        val codex = Scripted(RuntimeKind.Codex, listOf("Built it"))
        val claude = Scripted(RuntimeKind.ClaudeCode, listOf("{\"verdict\":\"pass\",\"summary\":\"ok\",\"candidate\":\"{{candidate}}\",\"findings\":[]}"))
        codex.failing.set(true)
        workspace(codex, claude) { connection, _, _ ->
            val proposed = connection.proposeTaskGraph(draft(), person)
            connection.startTaskGraph("G1", proposed.graph.revision, person)
            val paused = connection.until("G1") { it.graph.status == TaskGraphStatus.Paused }
            assertTrue(paused.graph.reason!!.contains("T2 requires T1 Succeeded, but T1 is Failed"))
            assertEquals(1, codex.requests.size)
            val build = paused.task("Build the parser").graph!!
            assertEquals(TaskState.Failed, build.state)
            assertEquals(1, build.attempt)
            assertEquals(TaskState.Pending, paused.task("Review the parser").graph?.state)
            assertTrue(claude.requests.isEmpty())

            assertEquals(listOf("T2 requires T1 Succeeded, but T1 is Failed"), paused.blocked["T2"])
            connection.startTaskGraph("G1", null, person)
            val stillHeld = connection.until("G1") { it.graph.status == TaskGraphStatus.Paused }
            assertEquals(TaskState.Pending, stillHeld.task("Review the parser").graph?.state)
            assertTrue(claude.requests.isEmpty())

            codex.failing.set(false)
            connection.patchTaskGraph("G1", TaskGraphPatch(listOf(TaskGraphOp.Retry("T1")), "Fixed the toolchain"), person)
            connection.startTaskGraph("G1", null, person)
            val waiting = connection.until("G1") { view -> view.task("Land it").graph?.state == TaskState.Waiting }
            assertEquals(2, waiting.task("Build the parser").graph?.attempt)
            assertEquals(TaskState.Succeeded, waiting.task("Build the parser").graph?.state)
            assertEquals("pass", waiting.task("Review the parser").graph?.outcome?.verdict)
            assertEquals(2, waiting.task("Build the parser").graph?.outcome?.attempt)
            assertNotEquals(build.runId, waiting.task("Build the parser").graph?.runId)
            assertNotNull(waiting.task("Build the parser").graph?.runId)
            assertEquals(setOf(1, 2), waiting.task("Build the parser").graph?.workAttempts?.values?.toSet())
            val beforeReport = connection.taskGraph("G1")
            val oldSession = BoardActor(BoardActorKind.Agent, "codex", build.run)
            val refused = assertFailsWith<Exception> {
                connection.reportTaskGraph("G1", "T1", TaskReport.Failed, TaskOutcome(summary = "Late first run"), oldSession)
            }.message.orEmpty()
            assertTrue("current attempt 2" in refused && "caller attempt 1" in refused, refused)
            assertEquals(beforeReport, connection.taskGraph("G1"))
            val currentSession = oldSession.copy(session = waiting.task("Build the parser").graph?.run)
            assertEquals(2, connection.reportTaskGraph("G1", "T1", TaskReport.Review,
                TaskOutcome(summary = "Current run confirmed", attempt = 2), currentSession).graph?.outcome?.attempt)
            assertTrue(waiting.graph.changes.any { it.reason == "Resumed" })
        }
    }
}
