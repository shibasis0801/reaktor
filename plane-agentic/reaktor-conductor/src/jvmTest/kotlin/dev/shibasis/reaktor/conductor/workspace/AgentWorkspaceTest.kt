package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.executionTarget
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.conductor.workspace.service.AgentRunTransfer
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.http.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class AgentWorkspaceTest {
    private fun fixtureConnection(root: File, directory: Path, runtimes: Map<RuntimeKind, AgentRuntime>? = null) =
        AgentWorkspaceConnection.open(root, directory, runtimes, discover = { ProviderCapability(it) }, grantAdvisory = { _, _ -> null })


    @Test fun folderQualifiedTasksUseTheSelectedDirectoryForEveryNativeRuntime() = runBlocking {
        val temp = Files.createTempDirectory("agent-folder").toRealPath().toFile()
        try {
            val root = temp.resolve("workspace").apply { mkdirs() }
            val folder = root.resolve("child").apply { mkdirs() }
            val providers = listOf(RuntimeKind.ClaudeCode, RuntimeKind.Codex, RuntimeKind.Gemini)
            val captured = kotlinx.coroutines.channels.Channel<AgentRequest>(providers.size)
            val runtimes = providers.associateWith { runtime ->
                object : InteractiveAgentRuntime {
                    override val kind = runtime
                    override val interactive = Qualification.qualified("fixture")
                    override fun run(request: AgentRequest) = error("A folder-qualified task must open an interactive session")
                    override suspend fun open(request: AgentRequest): AgentSession {
                        captured.send(request)
                        val id = request.agent.id
                        val session = ProviderSession(kind, "fixture")
                        return object : AgentSession {
                            override val activeTurn = "fixture"
                            override val events = flow {
                                emit(AgentEvent.Started(id, session))
                                emit(AgentEvent.Finished(id, AgentOutcome(id, "done", true, session = session)))
                            }
                            override suspend fun steer(text: String, expectedTurn: String?) = CommandOutcome.Accepted
                            override suspend fun resolve(requestId: String, decision: AgentDecision) = CommandOutcome.Accepted
                            override suspend fun interrupt() = CommandOutcome.Accepted
                            override fun close() = Unit
                        }
                    }
                }
            }
            fixtureConnection(root, temp.resolve("state").toPath(), runtimes).use { owner ->
                for (provider in providers) {
                    val title = "Fixture desktop title".takeIf { provider == RuntimeKind.Codex }
                    val run = owner.submit(AgentSubmission("native-${provider.name}", provider, "Reply with done\nKeep it brief",
                        transport = AgentTransport.Interactive, folder = folder.path, title = title))
                    val request = withTimeout(10_000) { captured.receive() }
                    val expectedTitle = title ?: "Reply with done"
                    assertEquals(expectedTitle, run.title)
                    assertEquals(expectedTitle, request.conversationTitle)
                    assertFalse(request.prompt.startsWith(expectedTitle))
                    assertEquals(folder.path, request.workingDirectory)
                    assertNull(request.agent.attributes[ExecutionTarget.Attribute], "A folder is not an execution target")
                    assertEquals(ExecutionTarget.Auto, request.agent.executionTarget)
                    assertEquals(ExecutionTarget.Auto, run.target)
                    assertNull(request.agent.attributes["codexProjectDirectory"])
                    assertEquals(AgentRunStatus.Completed, terminal(owner, run).status)
                }
            }
        } finally { temp.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun transcriptPagesReachTheFirstEventAndKeepLongRepliesWhole() = runBlocking {
        val root = Files.createTempDirectory("agent-transcript-root").toFile()
        val directory = Files.createTempDirectory("agent-transcript-state")
        val thread = java.util.UUID.randomUUID().toString()
        val reply = "Reply ".repeat(3333) + "!!"
        val events = (1..60).map { index -> ThreadEvent(EventId("event-$index"), Author.Human(), EventKind.Note,
            if (index == 60) reply else "Message $index", parents = if (index == 1) emptyList() else listOf(EventId("event-${index - 1}"))) }
        try {
            dev.shibasis.reaktor.conductor.store.FileThreadStore.open(directory.resolve("threads/$thread.json")).use {
                it.checkpoint(ThreadDocument(ThreadId(thread), "Paged transcript", events = events))
            }
            fixtureConnection(root, directory, mapOf(RuntimeKind.Codex to EchoRuntime(RuntimeKind.Codex) { "fixture" })).use { owner ->
                var page = owner.transcript(thread)
                assertEquals(20, page.events.size)
                assertEquals(reply, page.events.last().text)
                val loaded = page.events.toMutableList()
                while (page.nextBefore != null) {
                    page = owner.transcript(thread, page.nextBefore)
                    loaded.addAll(0, page.events)
                }
                assertEquals(events, loaded)
                assertFalse(page.partial)
                assertEquals(events.first(), owner.transcript(thread, before = 1, limit = 1).events.single())
                assertTrue(owner.transcript(thread, before = 0).events.isEmpty())
                assertFailsWith<IllegalStateException> { owner.transcript(thread, before = 61) }
                assertFailsWith<IllegalStateException> { owner.transcript(thread, limit = 51) }
                val large = events.map { it.copy(text = "界\"\\\n".repeat(4000)) }
                dev.shibasis.reaktor.conductor.store.FileThreadStore.open(directory.resolve("threads/$thread.json")).use {
                    it.checkpoint(ThreadDocument(ThreadId(thread), "Byte bounded transcript", events = large))
                }
                page = owner.transcript(thread, limit = 50)
                assertTrue(page.events.size in 1..49)
                val complete = page.events.toMutableList()
                while (page.nextBefore != null) {
                    page = owner.transcript(thread, page.nextBefore, limit = 50)
                    complete.addAll(0, page.events)
                }
                assertEquals(large, complete)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }
    @Test fun cancellationBeforeDispatchRetainsTheFullPromptInAContinuableConversation() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), scope = stoppedScope).use { workspace ->
                val prompt = "Full original task ".repeat(40)
                val submitted = workspace.submit(AgentSubmission("before-dispatch", harness.kind, prompt))
                assertEquals(AgentRunStatus.Interrupted, workspace.get(submitted.id).status)
                assertEquals(prompt, workspace.transcript(submitted.threadId).events.first().text)
                assertEquals(EventKind.Failure, workspace.transcript(submitted.threadId).events.last().kind)
                assertTrue(harness.requests.isEmpty())
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun unchangedVerifiedRequestsReuseTheirDecodedFormAndChangedBytesAreRevalidated() = runBlocking {
        val root = Files.createTempDirectory("verified-request-reuse").toFile()
        val directory = root.toPath().resolve("state")
        val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
        try {
            AgentWorkspace(root, directory, mapOf(RuntimeKind.Echo to EchoRuntime()), scope = stoppedScope,
                background = false, discover = { ProviderCapability(it) }).use { workspace ->
                val run = workspace.submit(AgentSubmission("verified-reuse", RuntimeKind.Echo, "Retained request"))
                val first = workspace.submission(run.id)
                assertSame(first, workspace.submission(run.id), "Repeated seat hydration must reuse the verified request")
                val path = directory.resolve("requests/${run.id}.json")
                val before = Files.readString(path)
                Files.writeString(path, before.replace("Retained request", "Changed request!"))
                assertFailsWith<IllegalArgumentException> { workspace.submission(run.id) }
                Files.writeString(path, before)
                assertEquals(first, workspace.submission(run.id))
            }
        } finally { root.deleteTreeSafely(within = root.parentFile) }
    }

    @Test fun decodedVerifiedRequestsHaveAByteBoundAndEvictedRequestsCanBeReadAgain() = runBlocking {
        val root = Files.createTempDirectory("verified-request-bound").toFile()
        val directory = root.toPath().resolve("state")
        val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
        try {
            AgentWorkspace(root, directory, mapOf(RuntimeKind.Echo to EchoRuntime()), scope = stoppedScope,
                background = false, discover = { ProviderCapability(it) }).use { workspace ->
                val ids = List(50) { index ->
                    val run = workspace.submit(AgentSubmission("bounded-$index", RuntimeKind.Echo, "x".repeat(100000)))
                    workspace.submission(run.id)
                    run.id
                }
                val field = AgentWorkspace::class.java.getDeclaredField("verifiedRequests").apply { isAccessible = true }
                val held = field.get(workspace) as Map<*, *>
                assertTrue(held.size < 50, "Five MB of decoded requests cannot all remain cached")
                assertEquals("x".repeat(100000), workspace.submission(ids.first()).prompt)
            }
        } finally { root.deleteTreeSafely(within = root.parentFile) }
    }

    @Test fun planTaskAssociationsSurviveSnapshotsAndOnlyRestoreFromVerifiedRequests() = runBlocking {
        val root = Files.createTempDirectory("agent-plan-logs").toFile()
        val directory = root.toPath().resolve("state")
        val codex = Harness(RuntimeKind.Codex)
        val claude = Harness(RuntimeKind.ClaudeCode)
        val runtimes = mapOf(codex.kind to codex, claude.kind to claude)
        val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
        val codexItem = "plan:hangar:task-logs#codex-work"
        val claudeItem = "plan:hangar:task-logs#claude-work"
        try {
            val runs = AgentWorkspace(root, directory, runtimes, scope = stoppedScope, maxActive = 4,
                background = false, discover = { ProviderCapability(it) }).use { workspace ->
                val applied = workspace.plans.write("hangar:task-logs", PlanPatch(ops = listOf(
                    PlanOp.Add("Codex work", key = "codex-work"),
                    PlanOp.Add("Claude work", key = "claude-work"),
                )), BoardActor(BoardActorKind.Person, "Owner"))
                assertTrue(applied.refused.isEmpty())
                val runs = listOf(
                    workspace.submit(AgentSubmission("codex-plan", codex.kind, "Codex task", planItem = codexItem)),
                    workspace.submit(AgentSubmission("claude-plan", claude.kind, "Claude task", planItem = claudeItem)),
                    workspace.submit(AgentSubmission("plain-plan", codex.kind, "Unassigned task")),
                )
                val expected = runs.map { it.id }.zip(listOf(codexItem, claudeItem, null)).toMap()
                assertEquals(expected, runs.associate { it.id to it.planItem })
                assertEquals(expected, workspace.list().associate { it.id to it.planItem })
                assertEquals(expected, workspace.tasksPage().runs.associate { it.id to it.planItem })
                runs
            }
            val legacyRun = directory.resolve("runs/${runs[0].id}.json")
            val legacyBody = ConductorJson.encodeToJsonElement(AgentRunRecord.serializer(), assertNotNull(AgentRunTransfer.read(legacyRun))).jsonObject
            Files.writeString(legacyRun, JsonObject(legacyBody - "planItem").toString())
            val alteredRequest = directory.resolve("requests/${runs[1].id}.json")
            val alteredBody = ConductorJson.parseToJsonElement(Files.readString(alteredRequest)).jsonObject
            Files.writeString(alteredRequest, JsonObject(alteredBody + ("planItem" to JsonPrimitive(codexItem))).toString())
            AgentWorkspace(root, directory, runtimes, scope = stoppedScope, background = false,
                discover = { ProviderCapability(it) }).use { workspace ->
                val expected = mapOf(runs[0].id to codexItem, runs[1].id to null, runs[2].id to null)
                assertEquals(expected, runs.associate { it.id to workspace.get(it.id).planItem })
                assertEquals(expected, workspace.list().associate { it.id to it.planItem })
                assertEquals(expected, workspace.tasksPage().runs.associate { it.id to it.planItem })
                assertEquals(codexItem, workspace.planItemForRun(runs[0].id))
                assertFailsWith<IllegalArgumentException> { workspace.planItemForRun(runs[1].id) }
            }
            assertTrue(codex.requests.isEmpty() && claude.requests.isEmpty())
        } finally { root.deleteTreeSafely(within = root.parentFile) }
    }

    @Test fun aSeatedRunKeepsTheProfileRevisionItRanWithAfterTheWorkspaceReopens() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
            val seat = ResolvedTaskSeat(TaskSeat(agent = harness.kind, profile = "reviewer"), profileRevision = 3)
            val (seated, plain) = AgentWorkspace(root, directory, mapOf(harness.kind to harness), scope = stoppedScope).use { workspace ->
                workspace.submit(AgentSubmission("seated", harness.kind, "Review the change", resolvedSeat = seat)) to
                    workspace.submit(AgentSubmission("plain", harness.kind, "Answer a question"))
            }
            assertEquals("reviewer" to 3L, seated.profile to seated.profileRevision)
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), scope = stoppedScope).use { workspace ->
                val reopened = workspace.get(seated.id)
                assertEquals("reviewer" to 3L, reopened.profile to reopened.profileRevision)
                assertEquals(null to null, workspace.get(plain.id).let { it.profile to it.profileRevision })
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun anIsolatedSeatRunsWithoutTheHarnessDoor() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), harnessMcpConfig = "door.json").use { workspace ->
                workspace.submit(AgentSubmission("shared", harness.kind, "Shared turn"))
                workspace.submit(AgentSubmission("isolated", harness.kind, "Isolated turn",
                    resolvedSeat = ResolvedTaskSeat(TaskSeat(agent = harness.kind, profile = "probe"), profileRevision = 1, tools = ToolPolicy(isolateOperatorConfig = true))))
                withTimeout(10_000) { while (harness.requests.size < 2) delay(20) }
                assertEquals(mapOf(false to "door.json", true to null), harness.requests.associate { it.agent.tools.isolateOperatorConfig to it.agent.tools.mcpConfig })
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun anUnknownPlanSessionDoesNotEnterTheNativeProfileStore() {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        try {
            AgentWorkspace(root, directory, emptyMap()).use { workspace ->
                val identity = workspace.planIdentity(BoardActor(BoardActorKind.Agent, "forged", "other:session"))
                assertNull(identity.agent)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }
    @Test fun anEffortTheProviderDoesNotAdvertiseIsRefusedRatherThanQuietlyLowered() {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.ClaudeCode)
        try {
            val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), scope = stoppedScope,
                discover = { advertising(it, listOf("low", "high")) }).use { workspace ->
                val refused = assertFailsWith<UnsupportedEffortException> {
                    workspace.submit(AgentSubmission("bad-effort", harness.kind, "task", effort = NativeEffort("ultra")))
                }
                assertTrue(refused.message!!.contains("low, high"), "The refusal has to name what is available")
                // Refused before anything was recorded, so a retry of the same id is still free.
                assertTrue(workspace.list().isEmpty())

                val accepted = workspace.submit(AgentSubmission("good-effort", harness.kind, "task", effort = NativeEffort("high")))
                assertEquals(NativeEffort("high"), accepted.effort.requested)
                assertEquals(NativeEffort("high"), accepted.effort.resolved)
                assertTrue(accepted.effort.unknownEffective, "Nothing observed it yet")
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun aProviderWithNoEnumerableEffortSetAcceptsTheRequestedValue() {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            val stoppedScope = CoroutineScope(SupervisorJob().also { it.cancel() } + Dispatchers.IO)
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), scope = stoppedScope,
                discover = { ProviderCapability(it, effort = EffortSupport(supported = null, source = "test")) }).use { workspace ->
                val run = workspace.submit(AgentSubmission("unknown-set", harness.kind, "task", effort = NativeEffort("xhigh")))
                assertEquals(NativeEffort("xhigh"), run.effort.resolved)
                assertEquals(listOf(harness.kind), workspace.info().capabilities.map { it.runtime })
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    private fun advertising(runtime: RuntimeKind, levels: List<String>) = ProviderCapability(
        runtime = runtime,
        effort = EffortSupport(supported = levels.map(::NativeEffort), source = "test"),
        effortControl = Qualification.qualified("AgentWorkspaceTest"),
    )

    private class Harness(override val kind: RuntimeKind) : AgentRuntime {
        val requests = java.util.concurrent.CopyOnWriteArrayList<AgentRequest>()
        val started = CompletableDeferred<Unit>()
        override fun run(request: AgentRequest) = flow {
            requests.add(request)
            val session = request.resume ?: ProviderSession(kind, "session-${requests.size}")
            emit(AgentEvent.Started(request.agent.id, session))
            if (request.prompt.contains("THINK")) {
                emit(AgentEvent.Reasoning(request.agent.id, "weighing two options", ReasoningFidelity.Thinking))
            }
            emit(AgentEvent.Delta(request.agent.id, "working"))
            started.complete(Unit)
            if (request.prompt.contains("BLOCK_UNTIL_CANCEL")) awaitCancellation()
            emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "answer-${kind.name}", true, session = session)))
        }
    }

    @Test
    fun defaultCapacityIsUnboundedWhileExplicitBoundsStillApply() {
        val root = Files.createTempDirectory("agent-capacity").toFile()
        val claude = RuntimeKind.ClaudeCode
        val gemini = RuntimeKind.Gemini
        val pair = listOf(claude, RuntimeKind.Codex)
        try {
            for ((name, providers) in listOf("with-gemini" to (pair + gemini), "without-gemini" to pair)) {
                val runtimes = providers.associateWith(::Harness)
                val directory = root.toPath().resolve(name)
                AgentWorkspace(root, directory, runtimes, discover = { ProviderCapability(it) }).use { workspace ->
                    assertEquals(Int.MAX_VALUE, workspace.info().maxActiveRuns)
                    repeat(10) { index ->
                        val provider = providers[index % providers.size]
                        workspace.submit(AgentSubmission("run-$index", provider, "BLOCK_UNTIL_CANCEL"))
                    }
                }
            }
            val boundedDir = root.toPath().resolve("bounded")
            AgentWorkspace(root, boundedDir, pair.associateWith(::Harness), maxActive = 2, discover = { ProviderCapability(it) }).use { workspace ->
                assertEquals(2, workspace.info().maxActiveRuns)
                repeat(2) { index ->
                    workspace.submit(AgentSubmission("bounded-$index", claude, "BLOCK_UNTIL_CANCEL"))
                }
                val failure = assertFailsWith<IllegalArgumentException> {
                    workspace.submit(AgentSubmission("overflow", claude, "BLOCK_UNTIL_CANCEL"))
                }
                assertContains(failure.message.orEmpty(), "Agent capacity is busy")
            }
        } finally {
            root.deleteTreeSafely(within = root.parentFile)
        }
    }

    @Test fun codexRunsUseTheWorkspaceParentAsTheAppProject() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                terminal(owner, owner.submit(AgentSubmission("codex-project", harness.kind, "task")))
                assertEquals(root.canonicalFile.parentFile.canonicalPath,
                    harness.requests.single().agent.attributes["codexProjectDirectory"])
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun reasoningIsRecordedBesideTheAnswerRatherThanInsideIt() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val run = terminal(owner, owner.submit(
                    AgentSubmission("thinking", harness.kind, "THINK about this", effort = NativeEffort("high"))))
                assertEquals("weighing two options", run.reasoning)
                assertEquals(ReasoningFidelity.Thinking, run.reasoningFidelity)
                assertFalse(run.output.contains("weighing"), "Reasoning must stay out of the answer")
                // The chosen effort reached the harness rather than stopping at the submission.
                assertEquals(NativeEffort("high"), harness.requests.single().agent.effort)

                val quiet = terminal(owner, owner.submit(AgentSubmission("quiet", harness.kind, "no thinking here")))
                assertEquals("", quiet.reasoning)
                assertNull(quiet.reasoningFidelity, "A turn that produced none must not look like one that hid it")
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun aBlockedTurnIsAnsweredThroughTheWorkspaceAndTheJournalClears() = runBlocking {
        val root = Files.createTempDirectory("agent-answer-root").toFile()
        val directory = Files.createTempDirectory("agent-answer-state")
        val runtime = BlockingHarness()
        try {
            fixtureConnection(root, directory, mapOf(runtime.kind to runtime)).use { owner ->
                val run = owner.submit(AgentSubmission("answer-1", runtime.kind, "do the thing"))
                val waiting = withTimeout(10000) {
                    var record = owner.get(run.id)
                    while (record.pending.isEmpty()) record = owner.wait(record.id, record.revision, 5000)
                    record
                }
                assertEquals("Run a command", waiting.pending.single().title)
                assertEquals("rm -rf /", waiting.pending.single().scope, "The subject has to reach the journal")

                // Answering a request that is not pending must not look like success.
                assertIs<CommandOutcome.Stale>(owner.answer(run.id, "codex", "no-such-request", AgentDecision.Approve))

                assertIs<CommandOutcome.Accepted>(owner.answer(run.id, "codex", "req-1", AgentDecision.Deny("not that")))
                assertEquals(AgentDecision.Deny("not that"), runtime.answered.await())

                val done = terminal(owner, owner.get(run.id))
                assertEquals(AgentRunStatus.Completed, done.status)
                assertTrue(done.pending.isEmpty(), "An answered request must leave the journal")
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun aBatchRunReportsUnsupportedRatherThanAcceptingAnAnswerNobodyHears() = runBlocking {
        val root = Files.createTempDirectory("agent-batch-root").toFile()
        val directory = Files.createTempDirectory("agent-batch-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val run = terminal(owner, owner.submit(AgentSubmission("batch-1", harness.kind, "plain turn")))
                val outcome = owner.answer(run.id, "codex", "req-1", AgentDecision.Approve)
                assertEquals("interactive session", assertIs<CommandOutcome.Unsupported>(outcome).capability)
                assertIs<CommandOutcome.Unsupported>(owner.steer(run.id, "codex", "more input"))
                Unit
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    /** An interactive runtime that stops for one approval and finishes once it is answered. */
    private class BlockingHarness : InteractiveAgentRuntime {
        override val kind = RuntimeKind.Codex
        override val interactive = Qualification.qualified("AgentWorkspaceTest")
        val answered = CompletableDeferred<AgentDecision>()
        override fun run(request: AgentRequest) = flow<AgentEvent> { error("opened as a session") }
        override suspend fun open(request: AgentRequest): AgentSession = object : AgentSession {
            override val activeTurn = "turn-1"
            override val events = flow {
                emit(AgentEvent.Started(request.agent.id, ProviderSession(RuntimeKind.Codex, "fixture-thread")))
                emit(AgentEvent.RequestPending(request.agent.id,
                    PendingRequest("req-1", RequestKind.CommandApproval, "Run a command", scope = "rm -rf /")))
                val decision = answered.await()
                emit(AgentEvent.RequestResolved(request.agent.id, "req-1", decision))
                emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "declined and stopped", true,
                    session = ProviderSession(RuntimeKind.Codex, "fixture-thread"))))
            }
            override suspend fun steer(text: String, expectedTurn: String?) = CommandOutcome.Accepted
            override suspend fun resolve(requestId: String, decision: AgentDecision): CommandOutcome {
                if (requestId != "req-1") return CommandOutcome.Stale(requestId, activeTurn)
                answered.complete(decision)
                return CommandOutcome.Accepted
            }
            override suspend fun interrupt() = CommandOutcome.Accepted
            override fun close() = Unit
        }
    }

    @Test fun aReconnectingClientLearnsWhatTheRunIsBlockedOnWithoutReAsking() = runBlocking {
        val root = Files.createTempDirectory("agent-attach-root").toFile()
        val directory = Files.createTempDirectory("agent-attach-state")
        val runtime = BlockingHarness()
        try {
            fixtureConnection(root, directory, mapOf(runtime.kind to runtime)).use { owner ->
                val run = owner.submit(AgentSubmission("attach-1", runtime.kind, "do the thing"))
                withTimeout(10000) {
                    var record = owner.get(run.id)
                    while (record.pending.isEmpty()) record = owner.wait(record.id, record.revision, 5000)
                }
                // A second client that never saw the request still learns about it, and learns
                // which participant it can actually answer through.
                fixtureConnection(root, directory).use { reconnected ->
                    val attachment = reconnected.attach(run.id)
                    assertTrue(attachment.live, "The run is still executing")
                    assertEquals(listOf("codex"), attachment.answerable)
                    assertEquals("rm -rf /", attachment.pending.single().scope)
                    // Attaching is observation: it must not have dispatched anything.
                    assertEquals(AgentRunStatus.Running, reconnected.get(run.id).status)
                    assertIs<CommandOutcome.Accepted>(reconnected.answer(run.id, "codex", "req-1", AgentDecision.Approve))
                }
                val done = terminal(owner, owner.get(run.id))
                assertEquals(AgentRunStatus.Completed, done.status)

                // A finished run attaches to its receipt rather than erroring, and offers nothing
                // to answer, because its session is gone.
                val after = owner.attach(run.id)
                assertFalse(after.live)
                assertTrue(after.answerable.isEmpty())
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    private suspend fun terminal(connection: AgentWorkspaceConnection, initial: AgentRunRecord): AgentRunRecord = withTimeout(10000) {
        var record = initial
        while (record.status == AgentRunStatus.Running) record = connection.wait(record.id, record.revision, 5000)
        record
    }

    @Test fun twoClientsShareOwnerAndRetriesNeverRedispatch() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { client ->
                    assertTrue(owner.ownsService)
                    assertFalse(client.ownsService)
                    assertEquals(owner.url, client.url)
                    val initialize = client.exchange("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"codex-compatible","version":"1"}}}""")!!.jsonObject
                    assertEquals("2025-06-18", initialize.getValue("result").jsonObject.getValue("protocolVersion").jsonPrimitive.content)
                    assertEquals(root.canonicalPath, client.info().workspaceRoot)
                    assertTrue(client.info().capabilities.all { it.probedAt == null }, "Workspace fixtures must not probe installed CLIs")
                    val defaults = client.call("agent_submit", buildJsonObject {
                        put("requestId", "wire-defaults"); put("provider", harness.kind.name); put("prompt", "wire defaults")
                    }).jsonObject
                    assertEquals("Running", defaults.getValue("status").jsonPrimitive.content)
                    assertEquals(1, defaults.getValue("revision").jsonPrimitive.int)
                    assertFalse(defaults.getValue("allowWrites").jsonPrimitive.boolean)
                    terminal(client, client.get(defaults.getValue("id").jsonPrimitive.content))
                    val request = AgentSubmission("retry-1", harness.kind, "first question")
                    val first = terminal(owner, owner.submit(request))
                    assertEquals(AgentRunStatus.Completed, first.status)
                    assertEquals(first.id, client.submit(request).id)
                    assertEquals(2, harness.requests.size)
                    assertFailsWith<IllegalStateException> { client.submit(request.copy(prompt = "different effect")) }
                    assertEquals(2, client.transcript(first.threadId).events.size)
                    assertEquals("", client.list().first().output)
                    assertTrue(client.list().first().outputTruncated)
                    val pages = client.list(1) + client.list(1, offset = 1)
                    assertEquals(client.list().map { it.id }, pages.map { it.id })
                    assertTrue(pages.all { it.output.isEmpty() && it.context == null && it.pending.isEmpty() })
                    assertTrue(client.list(1, offset = 2).isEmpty())
                    assertFailsWith<IllegalStateException> { client.list(1, offset = 251) }
                }
                assertEquals(2, owner.list().size)
            }
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { reopened ->
                assertEquals(AgentRunStatus.Completed, reopened.list().first().status)
                assertEquals(2, harness.requests.size)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun clientReattachesAfterOwnerRestartAndDataCannotBeReboundToAnotherWorkspace() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val otherRoot = Files.createTempDirectory("agent-other-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        val runtimes = mapOf(harness.kind to harness)
        try {
            val owner = fixtureConnection(root, directory, runtimes)
            fixtureConnection(root, directory).use { client ->
                val run = terminal(client, client.submit(AgentSubmission("1", harness.kind, "remember this run")))
                owner.close()
                assertFailsWith<IllegalArgumentException> { fixtureConnection(otherRoot, directory, runtimes) }
                fixtureConnection(root, directory, runtimes).use {
                    assertEquals(run.id, client.get(run.id).id)
                    assertEquals(1, harness.requests.size)
                }
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); otherRoot.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun continuationResumesOnlyTheImmediatelyPreviousCompatibleProvider() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val codex = Harness(RuntimeKind.Codex)
        val claude = Harness(RuntimeKind.ClaudeCode)
        try {
            fixtureConnection(root, directory, mapOf(codex.kind to codex, claude.kind to claude)).use { owner ->
                val first = terminal(owner, owner.submit(AgentSubmission("1", codex.kind, "UNIQUE_FIRST_CONTEXT")))
                val second = terminal(owner, owner.submit(AgentSubmission("2", codex.kind, "second question", first.threadId)))
                assertEquals(first.session, codex.requests[1].resume)
                assertFalse(codex.requests[1].prompt.contains("UNIQUE_FIRST_CONTEXT"))
                terminal(owner, owner.submit(AgentSubmission("3", claude.kind, "CLAUDE_INTERVENING_CONTEXT", second.threadId)))
                assertNull(claude.requests.single().resume)
                assertTrue(claude.requests.single().prompt.contains("UNIQUE_FIRST_CONTEXT"))
                terminal(owner, owner.submit(AgentSubmission("4", codex.kind, "back to codex", first.threadId)))
                assertNull(codex.requests.last().resume)
                assertTrue(codex.requests.last().prompt.contains("CLAUDE_INTERVENING_CONTEXT"))
                assertTrue(codex.requests.all { it.persistSession })
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun applyingAChangeWaitsOnlyForSharedWritersWhoseScopeCoversItsFiles(): Unit = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            AgentWorkspace(root, directory, mapOf(harness.kind to harness), scopeModules = { listOf("workspace/module") }).use { workspace ->
                fun refusal(vararg paths: String) = runCatching { workspace.admitWrite(paths.toList()) { } }.exceptionOrNull()?.message
                workspace.submit(AgentSubmission("reader", harness.kind, "BLOCK_UNTIL_CANCEL"))
                assertNull(refusal("src/a/A.kt"))
                val writer = workspace.submit(AgentSubmission("writer", harness.kind, "BLOCK_UNTIL_CANCEL", allowWrites = true, scope = listOf("src/a")))
                assertNull(refusal("src/b/B.kt"))
                assertEquals("Source scope is held by run ${writer.id}; apply again when it finishes", refusal("src/b/B.kt", "src/a/deep/A.kt"))
                workspace.cancel(writer.id)
                val unscoped = workspace.submit(AgentSubmission("unscoped", harness.kind, "BLOCK_UNTIL_CANCEL", allowWrites = true))
                assertEquals("Source scope is held by run ${unscoped.id}; apply again when it finishes", refusal("src/b/B.kt"))
                workspace.cancel(unscoped.id)
                assertNull(refusal("src/b/B.kt"))
                val module = workspace.submit(AgentSubmission("build-file", harness.kind, "BLOCK_UNTIL_CANCEL", allowWrites = true, scope = listOf("src/build.gradle.kts")))
                assertEquals("Source scope is held by run ${module.id}; apply again when it finishes", refusal("src/b/B.kt"))
                workspace.cancel(module.id)
                val rootFile = workspace.submit(AgentSubmission("root-file", harness.kind, "BLOCK_UNTIL_CANCEL", allowWrites = true, scope = listOf("AGENTS.md")))
                assertNull(refusal("src/b/B.kt"))
                assertEquals("Source scope is held by run ${rootFile.id}; apply again when it finishes", refusal("AGENTS.md"))
                workspace.cancel(rootFile.id)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun cancelIsExactAndShutdownLeavesInterruptedReceiptWithoutReplay() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            lateinit var interrupted: AgentRunRecord
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val first = owner.submit(AgentSubmission("1", harness.kind, "BLOCK_UNTIL_CANCEL"))
                withTimeout(10000) { harness.started.await() }
                assertFailsWith<IllegalStateException> { owner.submit(AgentSubmission("same-thread", harness.kind, "busy", first.threadId)) }
                assertEquals(AgentRunStatus.Completed, terminal(owner, owner.submit(AgentSubmission("writer", harness.kind, "edit", allowWrites = true))).status)
                assertEquals(AgentRunStatus.Interrupted, owner.cancel(first.id).status)
                val second = terminal(owner, owner.submit(AgentSubmission("2", harness.kind, "fresh conversation")))
                assertEquals(AgentRunStatus.Interrupted, owner.cancel(first.id).status)
                assertEquals(AgentRunStatus.Completed, owner.get(second.id).status)
                interrupted = owner.submit(AgentSubmission("3", harness.kind, "BLOCK_UNTIL_CANCEL"))
            }
            val invokedBeforeRestart = harness.requests.size
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { reopened ->
                assertEquals(AgentRunStatus.Interrupted, reopened.get(interrupted.id).status)
                assertEquals(invokedBeforeRestart, harness.requests.size)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun reviewedStopRefusesStaleOrMalformedRevisionsWithoutInterruptingTheRun() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val run = owner.submit(AgentSubmission("reviewed-stop", harness.kind, "BLOCK_UNTIL_CANCEL"))
                withTimeout(10000) { harness.started.await() }
                val control = owner.control(run.id)
                assertTrue(control.canStop)
                assertFalse(control.canRestart)
                assertNotNull(control.restartReason)
                assertFailsWith<IllegalStateException> { owner.restart(run.id, control.revision, "running-restart") }
                assertFailsWith<IllegalStateException> { owner.cancel(run.id, control.revision - 1) }
                assertFailsWith<IllegalStateException> {
                    owner.call("agent_cancel", buildJsonObject { put("runId", run.id); put("expectedRevision", "invalid") })
                }
                assertEquals(AgentRunStatus.Running, owner.get(run.id).status)
                assertEquals(AgentRunStatus.Interrupted, owner.cancel(run.id, control.revision).status)
                assertFalse(owner.control(run.id).canStop)
                assertEquals(AgentRunStatus.Interrupted, owner.cancel(run.id).status)
                assertTrue(owner.listActive().isEmpty())
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun restartBeginsAFreshConversationAndSessionAndDeduplicatesItsNewRequest() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val original = terminal(owner, owner.submit(AgentSubmission("restart-original", harness.kind, "Original task",
                    continues = ProviderSession(harness.kind, "original-native-session"))))
                val control = owner.control(original.id)
                assertTrue(control.canRestart)
                assertFalse(control.canStop)
                assertFailsWith<IllegalStateException> { owner.restart(original.id, control.revision - 1, "stale-restart") }
                assertFailsWith<IllegalStateException> { owner.restart(original.id, control.revision, "restart-original") }
                val restarted = terminal(owner, owner.restart(original.id, control.revision, "fresh-restart"))
                assertNotEquals(original.id, restarted.id)
                assertNotEquals(original.threadId, restarted.threadId)
                assertNull(restarted.forkedFrom)
                assertEquals("original-native-session", harness.requests.first().resume?.sessionId)
                assertNull(harness.requests.last().resume)
                assertTrue(harness.requests.last().prompt.contains("Original task"))
                assertEquals(restarted.id, owner.restart(original.id, control.revision, "fresh-restart").id)
                assertEquals(2, harness.requests.size)
                assertEquals(original.revision, owner.get(original.id).revision)
                owner.call("agent_entitlement_set", buildJsonObject {
                    put("entitlement", Entitlement.Codex.name); put("paused", true); put("reason", "Operator paused"); put("expectedRevision", 0)
                })
                assertFailsWith<IllegalStateException> { owner.restart(original.id, control.revision, "paused-restart") }
                assertEquals(2, harness.requests.size)
                assertEquals(restarted.id, owner.restart(original.id, control.revision, "fresh-restart").id)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun restartRetryReturnsItsAdmittedAttemptAfterTheOriginalRevisionChanges() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            lateinit var original: AgentRunRecord
            lateinit var restarted: AgentRunRecord
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                original = terminal(owner, owner.submit(AgentSubmission("retry-original", harness.kind, "Original request")))
                restarted = terminal(owner, owner.restart(original.id, original.revision, "retry-attempt"))
                terminal(owner, owner.submit(AgentSubmission("conflicting-request", harness.kind, "Different request")))
            }
            val changed = original.copy(revision = original.revision + 1, updatedAt = original.updatedAt + 1)
            Files.writeString(directory.resolve("runs/${original.id}.json"), ConductorJson.encodeToString(AgentRunRecord.serializer(), changed))
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                assertEquals(changed.revision, owner.get(original.id).revision)
                assertEquals(restarted.id, owner.restart(original.id, original.revision, "retry-attempt").id)
                assertFailsWith<IllegalStateException> { owner.restart(original.id, original.revision, "fresh-stale-attempt") }
                val conflict = assertFailsWith<IllegalStateException> { owner.restart(original.id, changed.revision, "conflicting-request") }
                assertTrue(conflict.message.orEmpty().contains("different submission"))
                Files.writeString(directory.resolve("requests/${original.id}.json"), "{}")
                assertFailsWith<IllegalStateException> { owner.restart(original.id, original.revision, "retry-attempt") }
                assertEquals(3, harness.requests.size)
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun restartingAWorkflowRunsEveryStageAgainWithoutReusingItsCheckpoint() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        val first = AgentSpec(AgentId("restart-first"), "First", harness.kind, "")
        val second = first.copy(id = AgentId("restart-second"), name = "Second")
        val workflow = WorkflowDefinition("restart-flow", "Restart workflow", listOf(first, second), listOf(
            WorkflowStage("first", "First stage", first.id, "First instruction"),
            WorkflowStage("second", "Second stage", second.id, "Second instruction"),
        ), listOf(WorkflowEdge("first", "second")))
        try {
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                val original = terminal(owner, owner.submit(AgentSubmission("workflow-original", harness.kind, "Complete both stages", workflow = workflow)))
                assertEquals(AgentRunStatus.Completed, original.status)
                assertNotNull(original.workflowProgress)
                assertEquals(listOf(first.id, second.id), harness.requests.map { it.agent.id })
                val restarted = terminal(owner, owner.restart(original.id, original.revision, "workflow-restart"))
                assertEquals(AgentRunStatus.Completed, restarted.status)
                assertNotEquals(original.threadId, restarted.threadId)
                assertEquals(listOf(first.id, second.id, first.id, second.id), harness.requests.map { it.agent.id })
                assertTrue(harness.requests.all { it.resume == null })
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun restartKeepsSchedulerAuthorityAndRequiresTheVerifiedRetainedRequest() {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            AgentWorkspace(root, directory, mapOf(harness.kind to harness)).use { workspace ->
                fun retained(key: String, request: AgentSubmission): AgentRunRecord {
                    val body = ConductorJson.encodeToString(AgentSubmission.serializer(), request)
                    val run = AgentRunRecord(digest(key), java.util.UUID.randomUUID().toString(), harness.kind, digest(body),
                        "Retained task", status = AgentRunStatus.Completed, startedAt = 1, updatedAt = 1)
                    Files.writeString(directory.resolve("requests/${run.id}.json"), body)
                    Files.writeString(directory.resolve("runs/${run.id}.json"), ConductorJson.encodeToString(AgentRunRecord.serializer(), run))
                    return run
                }
                val original = AgentSubmission("fixture", harness.kind, "PRIVATE_RETAINED_PROMPT")
                listOf(
                    original.copy(requestId = "graph-bound", task = AgentTaskTarget("graph", "task", 1)) to "task graph",
                    original.copy(requestId = "message-bound", message = AgentMessageTarget("graph", "message", "run")) to "task owner",
                    original.copy(requestId = "plan-bound", planItem = "plan-item") to "plan item",
                    original.copy(requestId = "peer-bound", parentRunId = "parent") to "parent",
                ).forEach { (request, reason) ->
                    val run = retained(request.requestId, request)
                    val control = workspace.control(run.id)
                    assertFalse(control.canRestart)
                    assertTrue(control.restartReason.orEmpty().contains(reason))
                    assertFalse(ConductorJson.encodeToString(AgentRunControl.serializer(), control).contains(original.prompt))
                    assertFailsWith<IllegalArgumentException> { workspace.restart(run.id, control.revision, "restart-${request.requestId}") }
                }
                listOf("missing", "tampered", "oversized").forEach { key ->
                    val run = retained(key, original.copy(requestId = key))
                    val path = directory.resolve("requests/${run.id}.json")
                    when (key) {
                        "missing" -> Files.delete(path)
                        "tampered" -> Files.writeString(path, ConductorJson.encodeToString(AgentSubmission.serializer(), original.copy(requestId = key, prompt = "Changed")))
                        else -> Files.writeString(path, " ".repeat(1_048_577))
                    }
                    val control = workspace.control(run.id)
                    assertFalse(control.canRestart)
                    assertEquals("The verified original request is unavailable.", control.restartReason)
                    assertFailsWith<IllegalArgumentException> { workspace.restart(run.id, control.revision, "restart-$key") }
                }
                assertTrue(harness.requests.isEmpty())
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    @Test fun activeReadIncludesResumedRunsOutsideTheBoundedRecentIndex() = runBlocking {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        val harness = Harness(RuntimeKind.Codex)
        try {
            val oldId = seedRetainedRunHistory(directory, harness.kind)
            fixtureConnection(root, directory, mapOf(harness.kind to harness)).use { owner ->
                owner.resume(oldId)
                withTimeout(10000) { harness.started.await() }
                val recent = (0..3).flatMap { owner.list(50, it * 50) }
                assertEquals(200, recent.size)
                assertFalse(recent.any { it.id == oldId })
                val active = owner.listActive()
                assertEquals(listOf(oldId), active.map { it.id })
                assertEquals(AgentRunStatus.Running, active.single().status)
                assertEquals("", active.single().output)
                assertNull(active.single().context)
                assertTrue(active.single().pending.isEmpty())
                owner.cancel(oldId)
                assertTrue(owner.listActive().isEmpty())
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }

    private fun seedRetainedRunHistory(directory: Path, provider: RuntimeKind): String {
        val request = AgentSubmission("old-active", provider, "BLOCK_UNTIL_CANCEL")
        val body = ConductorJson.encodeToString(AgentSubmission.serializer(), request)
        val oldId = digest(request.requestId)
        val requests = Files.createDirectories(directory.resolve("requests"))
        Files.writeString(requests.resolve("$oldId.json"), body)
        val runs = Files.createDirectories(directory.resolve("runs"))
        val old = AgentRunRecord(
            oldId, java.util.UUID.randomUUID().toString(), provider, digest(body), "Old task",
            status = AgentRunStatus.Interrupted, startedAt = 1, updatedAt = 1, recovery = AgentRecovery.NeedsReview,
        )
        fun save(record: AgentRunRecord) {
            val json = ConductorJson.encodeToString(AgentRunRecord.serializer(), record)
            Files.writeString(runs.resolve("${record.id}.json"), json)
        }
        save(old)
        repeat(200) { index ->
            val timestamp = index.toLong() + 2
            val completed = old.copy(
                id = digest("recent-$index"),
                threadId = java.util.UUID.randomUUID().toString(),
                title = "Completed task $index",
                status = AgentRunStatus.Completed,
                startedAt = timestamp,
                updatedAt = timestamp,
                recovery = AgentRecovery.None,
            )
            save(completed)
        }
        return oldId
    }

    @Test fun effectfulEndpointRequiresBearerAndAdvertisesEffects() {
        val root = Files.createTempDirectory("agent-root").toFile()
        val directory = Files.createTempDirectory("agent-state")
        try {
            fixtureConnection(root, directory, mapOf(RuntimeKind.Echo to EchoRuntime())).use { owner ->
                HttpClient.newHttpClient().use { http ->
                    val request = HttpRequest.newBuilder(URI(owner.url)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""))
                    assertEquals(401, http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                    val token = ConductorJson.parseToJsonElement(Files.readString(owner.discoveryFile)).jsonObject.getValue("token").jsonPrimitive.content
                    val response = http.send(request.header("Authorization", "Bearer $token").build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, response.statusCode())
                    val tools = ConductorJson.parseToJsonElement(response.body()).jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
                        .associate { it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject.getValue("annotations").jsonObject }
                    assertFalse(tools.getValue("agent_submit").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertTrue(tools.getValue("agent_submit").getValue("idempotentHint").jsonPrimitive.boolean)
                    assertFalse(tools.getValue("agent_cancel").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertTrue(tools.getValue("agent_run").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertTrue(tools.getValue("agent_active").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertTrue(tools.getValue("agent_control").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertFalse(tools.getValue("agent_restart").getValue("readOnlyHint").jsonPrimitive.boolean)
                    assertTrue(tools.getValue("agent_restart").getValue("idempotentHint").jsonPrimitive.boolean)
                }
            }
        } finally { root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir"))) }
    }
}
