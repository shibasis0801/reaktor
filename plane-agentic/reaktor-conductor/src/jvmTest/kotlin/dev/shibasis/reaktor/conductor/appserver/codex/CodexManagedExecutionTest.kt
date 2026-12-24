package dev.shibasis.reaktor.conductor.appserver.codex

import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ToolPolicy
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerExecutable
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerRuntime
import dev.shibasis.reaktor.conductor.appserver.CodexDesktopDefaults
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.workspace.AgentRunStatus
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodexManagedExecutionTest {
    private val temporary = File(System.getProperty("java.io.tmpdir"))

    private fun withFixture(script: String, body: suspend (File, File, CoroutineScope) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("codex-managed-exec").toRealPath().toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val binary = root.resolve("fake-codex").apply {
                writeText("#!/usr/bin/env python3\n$script")
                check(setExecutable(true))
            }
            body(root, binary, scope)
        } finally {
            scope.cancel()
            root.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun managedStartPersistsSessionAndManagedResumeCallsThreadResumeWithoutDesktopApp() = withFixture(
        """
        import json, pathlib, sys
        log = pathlib.Path.cwd() / "rpc.jsonl"
        def send(msg): print(json.dumps(msg), flush=True)
        for line in sys.stdin:
            req = json.loads(line)
            method = req.get("method")
            ident = req.get("id")
            params = req.get("params", {})
            with log.open("a") as out: out.write(json.dumps({"method": method, "params": params}) + "\n")
            if method == "initialize":
                assert "capabilities" not in params
                send({"id": ident, "result": {}})
            elif method == "thread/start":
                assert params["ephemeral"] is False
                assert params["config"]["model_reasoning_effort"] == "high"
                send({"id": ident, "result": {"thread": {"id": "managed-thread-1"}, "reasoningEffort": "high"}})
            elif method == "thread/resume":
                assert params["threadId"] == "managed-thread-1"
                assert params["config"]["model_reasoning_effort"] == "high"
                assert params["approvalPolicy"] == "never"
                assert params["sandbox"] == "danger-full-access"
                send({"id": ident, "result": {"thread": {"id": "managed-thread-1"}, "reasoningEffort": "high"}})
            elif method == "turn/start":
                send({"id": ident, "result": {"turn": {"id": "turn-1"}}})
                send({"method": "turn/started", "params": {"threadId": params["threadId"], "turn": {"id": "turn-1"}}})
                reply = "resumed-ok" if params["input"][0]["text"] == "Turn 2" else "started-ok"
                send({"method": "turn/completed", "params": {"threadId": params["threadId"], "turn": {
                    "id": "turn-1", "status": "completed", "items": [{"type": "agentMessage", "text": reply}],
                }}})
        """.trimIndent(),
    ) { root, binary, scope ->
        var woken = 0
        val runtime = CodexAppServerRuntime(scope) {
            CodexAppServerExecutable(binary.path, desktopApplication = null)
        }.apply {
            desktopAvailable = { false }
            desktopRunning = { false }
            wakeDesktopThread = { woken++; true }
        }
        val spec = AgentSpec(
            id = AgentId("codex"),
            name = "Codex",
            runtime = RuntimeKind.Codex,
            instructions = "",
            effort = NativeEffort("high"),
            tools = ToolPolicy(allowWrites = true),
            attributes = mapOf(ExecutionTarget.Attribute to ExecutionTarget.Managed.name),
        )
        val first = withTimeout(10_000) {
            runtime.run(AgentRequest(spec, "Turn 1", root.path, persistSession = true)).toList()
        }.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(first.ok, first.failure)
        assertEquals("started-ok", first.text)
        assertEquals(ProviderSession(RuntimeKind.Codex, "managed-thread-1"), first.session)
        assertEquals(NativeEffort("high"), first.effort.observed)

        val schema = buildJsonObject { put("type", "object") }
        val second = withTimeout(10_000) {
            runtime.run(
                AgentRequest(spec, "Turn 2", root.path, resume = first.session, outputSchema = schema),
            ).toList()
        }.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(second.ok, second.failure)
        assertEquals("resumed-ok", second.text)
        assertEquals(0, woken)
        val methods = root.resolve("rpc.jsonl").readLines().filter { "\"thread/" in it }
        assertTrue(methods.any { "\"thread/start\"" in it })
        assertTrue(methods.any { "\"thread/resume\"" in it })
    }

    @Test
    fun managedAutoMultiTurnWorkspaceConversationPreservesManagedResumeContinuity() = withFixture(
        """
        import json, pathlib, sys
        def send(msg): print(json.dumps(msg), flush=True)
        for line in sys.stdin:
            req = json.loads(line)
            method = req.get("method")
            ident = req.get("id")
            params = req.get("params", {})
            if method == "initialize":
                send({"id": ident, "result": {}})
            elif method == "thread/start":
                assert params["ephemeral"] is False
                send({"id": ident, "result": {"thread": {"id": "auto-managed-1"}}})
            elif method == "thread/resume":
                assert params["threadId"] == "auto-managed-1"
                send({"id": ident, "result": {"thread": {"id": "auto-managed-1"}}})
            elif method == "turn/start":
                send({"id": ident, "result": {"turn": {"id": "turn-1"}}})
                reply = "second-turn" if "Follow-up" in params["input"][0]["text"] else "first-turn"
                send({"method": "turn/completed", "params": {"threadId": params["threadId"], "turn": {
                    "id": "turn-1", "status": "completed", "items": [{"type": "agentMessage", "text": reply}],
                }}})
        """.trimIndent(),
    ) { root, binary, scope ->
        val data = Files.createTempDirectory("codex-ws-data")
        try {
            val runtime = CodexAppServerRuntime(scope) {
                CodexAppServerExecutable(binary.path, desktopApplication = null)
            }.apply {
                desktopAvailable = { false }
                desktopRunning = { false }
            }
            AgentWorkspace(
                root = root,
                directory = data,
                runtimes = mapOf(RuntimeKind.Codex to runtime),
                scope = scope,
                discover = { ProviderCapability(it) },
            ).use { workspace ->
                val run1 = workspace.submit(
                    AgentSubmission("r1", RuntimeKind.Codex, "First prompt", target = ExecutionTarget.Auto),
                )
                assertEquals(PlacementSurface.Managed, run1.placement?.surface)
                var settled1 = workspace.get(run1.id)
                while (settled1.status == AgentRunStatus.Running) {
                    settled1 = workspace.awaitChange(run1.id, settled1.revision, 5_000)
                }
                val activeDeadline = System.currentTimeMillis() + 5_000
                while (workspace.listActive().any { it.id == run1.id } && System.currentTimeMillis() < activeDeadline) {
                    kotlinx.coroutines.delay(10)
                }
                assertEquals(AgentRunStatus.Completed, settled1.status)
                assertEquals("first-turn", settled1.output)

                val run2 = workspace.submit(
                    AgentSubmission(
                        "r2",
                        RuntimeKind.Codex,
                        "Follow-up",
                        threadId = run1.threadId,
                        target = ExecutionTarget.Auto,
                    ),
                )
                assertEquals(PlacementSurface.Managed, run2.placement?.surface)
                var settled2 = workspace.get(run2.id)
                while (settled2.status == AgentRunStatus.Running) {
                    settled2 = workspace.awaitChange(run2.id, settled2.revision, 5_000)
                }
                assertEquals(AgentRunStatus.Completed, settled2.status, settled2.failure)
                assertEquals("second-turn", settled2.output)
            }
        } finally {
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun managedCodexEnforcesTurnBudgetDeadlineAndClearsPendingRequests() = withFixture(
        """
        import json, sys, time
        def send(msg): print(json.dumps(msg), flush=True)
        for line in sys.stdin:
            req = json.loads(line)
            method = req.get("method")
            ident = req.get("id")
            if method == "initialize":
                send({"id": ident, "result": {}})
            elif method == "thread/start":
                send({"id": ident, "result": {"thread": {"id": "budget-thread"}}})
            elif method == "turn/start":
                send({"id": ident, "result": {"turn": {"id": "turn-budget"}}})
                send({"method": "turn/started", "params": {"threadId": "budget-thread", "turn": {"id": "turn-budget"}}})
                send({
                    "id": "ask-1",
                    "method": "item/commandExecution/requestApproval",
                    "params": {"threadId": "budget-thread", "turnId": "turn-budget", "command": "ls"},
                })
            elif method == "turn/interrupt":
                send({"id": ident, "result": {}})
        """.trimIndent(),
    ) { root, binary, scope ->
        val runtime = CodexAppServerRuntime(scope) {
            CodexAppServerExecutable(binary.path, desktopApplication = null)
        }.apply {
            desktopAvailable = { false }
        }
        val spec = AgentSpec(
            id = AgentId("codex"),
            name = "Codex",
            runtime = RuntimeKind.Codex,
            instructions = "",
            budget = AgentBudget(timeoutMillis = 250),
            attributes = mapOf(ExecutionTarget.Attribute to ExecutionTarget.Managed.name),
        )
        val events = withTimeout(5_000) { runtime.run(AgentRequest(spec, "Hang", root.path)).toList() }
        val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertFalse(outcome.ok)
        assertContains(outcome.failure.orEmpty(), "250 ms budget")
        val pending = events.filterIsInstance<AgentEvent.RequestPending>().single().request.id
        assertTrue(events.filterIsInstance<AgentEvent.RequestResolved>().any { it.requestId == pending })
    }

    @Test
    fun optionalDesktopPublicationFailureRecordsAFindingWithoutCrashingTheCompletedTurn() = withFixture(
        """
        import json, pathlib, sys
        rollout = pathlib.Path.cwd() / "rollout.jsonl"
        def send(msg): print(json.dumps(msg), flush=True)
        for line in sys.stdin:
            req = json.loads(line)
            method = req.get("method")
            ident = req.get("id")
            if method == "initialize":
                send({"id": ident, "result": {}})
            elif method == "thread/start":
                rollout.write_text("")
                send({"id": ident, "result": {"thread": {"id": "pub-thread", "path": str(rollout)}}})
            elif method == "thread/name/set":
                send({"id": ident, "result": {}})
            elif method == "turn/start":
                send({"id": ident, "result": {"turn": {"id": "turn-pub"}}})
                send({"method": "turn/completed", "params": {"threadId": "pub-thread", "turn": {
                    "id": "turn-pub",
                    "status": "completed",
                    "items": [{"type": "agentMessage", "text": "Completed ok"}],
                }}})
        """.trimIndent(),
    ) { root, binary, scope ->
        val app = root.resolve("Applications/ChatGPT.app").apply { mkdirs() }
        val runtime = CodexAppServerRuntime(scope) {
            CodexAppServerExecutable(binary.path, desktopApplication = app)
        }.apply {
            desktopAvailable = { true }
            desktopDefaults = { CodexDesktopDefaults("danger-full-access", "never") }
            wakeDesktopThread = { throw IllegalStateException("Desktop launcher unavailable") }
        }
        val spec = AgentSpec(
            id = AgentId("codex"),
            name = "Codex",
            runtime = RuntimeKind.Codex,
            instructions = "",
            tools = ToolPolicy(allowWrites = true),
            attributes = mapOf(ExecutionTarget.Attribute to ExecutionTarget.Desktop.name),
        )
        val events = withTimeout(10_000) { runtime.run(AgentRequest(spec, "Publish", root.path)).toList() }
        val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertTrue(outcome.ok, outcome.failure)
        assertEquals("Completed ok", outcome.text)
        val finding = events.filterIsInstance<AgentEvent.Activity>().single { it.item.id == "codex-desktop-open" }.item
        assertEquals(ActivityStatus.Failed, finding.status)
    }
}
