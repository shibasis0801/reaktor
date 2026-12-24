package dev.shibasis.reaktor.conductor.appserver.claude

import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentDecision
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.appserver.ClaudeApp
import dev.shibasis.reaktor.conductor.appserver.ClaudeAppRuntime
import dev.shibasis.reaktor.conductor.appserver.ClaudeCodeSessionRuntime
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClaudeManagedExecutionTest {
    private val temporary = File(System.getProperty("java.io.tmpdir"))
    private val agent = AgentId("claude")

    private fun withStub(script: String, body: suspend (File, ClaudeCodeSessionRuntime) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("claude-managed").toRealPath().toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val binary = root.resolve("claude-stub").apply {
                writeText("#!/usr/bin/env python3\n$script")
                check(setExecutable(true, true))
            }
            body(root, ClaudeCodeSessionRuntime(binary.path, scope))
        } finally {
            scope.cancel()
            root.deleteTreeSafely(within = temporary)
        }
    }

    private fun spec(timeoutMillis: Long = 10_000L, target: ExecutionTarget = ExecutionTarget.Managed) = AgentSpec(
        id = agent,
        name = "Claude",
        runtime = RuntimeKind.ClaudeCode,
        instructions = "",
        budget = AgentBudget(timeoutMillis = timeoutMillis),
        attributes = mapOf(ExecutionTarget.Attribute to target.name),
    )

    @Test
    fun managedClaudeEnforcesTurnDeadlineAndResolvesPendingDecisions() = withStub(
        """
        import json, sys, time
        for line in sys.stdin:
            row = json.loads(line)
            if row.get("type") == "control_request" and row["request"]["subtype"] == "initialize":
                resp = {"subtype": "success", "request_id": row["request_id"]}
                print(json.dumps({"type": "control_response", "response": resp}), flush=True)
            elif row.get("type") == "user":
                req = {"subtype": "can_use_tool", "tool_name": "Bash", "input": {"command": "rm -rf /tmp/x"}}
                print(json.dumps({"type": "control_request", "request_id": "perm-1", "request": req}), flush=True)
                time.sleep(10)
        """.trimIndent(),
    ) { root, runtime ->
        val events = withTimeout(5_000) {
            runtime.run(AgentRequest(spec(timeoutMillis = 1_200), "Run", root.path)).toList()
        }
        val pending = events.filterIsInstance<AgentEvent.RequestPending>().single().request.id
        assertTrue(events.filterIsInstance<AgentEvent.RequestResolved>().any { it.requestId == pending })
        val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertFalse(outcome.ok)
        assertFalse(outcome.interrupted)
        assertContains(outcome.failure.orEmpty(), "1200 ms budget")
        assertContains(outcome.failure.orEmpty(), "pending Claude Code decision")
    }

    @Test
    fun managedClaudeReportsStartupInitializationFailureWithoutHanging() = withStub(
        """
        import json, sys
        for line in sys.stdin:
            row = json.loads(line)
            if row.get("type") == "control_request":
                resp = {"subtype": "error", "request_id": row["request_id"], "error": "auth expired"}
                print(json.dumps({"type": "control_response", "response": resp}), flush=True)
                break
        """.trimIndent(),
    ) { root, runtime ->
        val events = withTimeout(5_000) { runtime.run(AgentRequest(spec(), "Hello", root.path)).toList() }
        val outcome = events.filterIsInstance<AgentEvent.Finished>().single().outcome
        assertFalse(outcome.ok)
        assertEquals("auth expired", outcome.failure)
    }

    @Test
    fun managedClaudeValidatesSteerRejectsBlankStaleAndPostInterruptSteers() = withStub(
        """
        import json, sys
        for line in sys.stdin:
            row = json.loads(line)
            if row.get("type") == "control_request":
                sub = row["request"]["subtype"]
                resp = {"subtype": "success", "request_id": row["request_id"]}
                print(json.dumps({"type": "control_response", "response": resp}), flush=True)
                if sub == "interrupt":
                    print(json.dumps({"type": "result", "subtype": "error_during_execution", "result": ""}), flush=True)
                    break
        """.trimIndent(),
    ) { root, runtime ->
        val session = runtime.open(AgentRequest(spec(), "First", root.path))
        val started = CompletableDeferred<String>()
        val collected = CompletableDeferred<List<AgentEvent>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            scope.launch {
                val list = session.events.onEach { event ->
                    if (event is AgentEvent.TurnStarted) started.complete(event.turnId)
                }.toList()
                collected.complete(list)
            }
            val turnId = withTimeout(3_000) { started.await() }
            assertIs<CommandOutcome.Failed>(session.steer("   ", turnId))
            assertIs<CommandOutcome.Stale>(session.steer("Wrong turn", "other-turn"))
            assertEquals(CommandOutcome.Accepted, session.steer("Refinement", turnId))
            assertEquals(CommandOutcome.Accepted, session.interrupt())
            assertIs<CommandOutcome.Stale>(session.steer("Too late", turnId))
            val outcome = withTimeout(3_000) { collected.await() }
                .filterIsInstance<AgentEvent.Finished>().single().outcome
            assertTrue(outcome.interrupted)
            assertFalse(outcome.ok)
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun interruptWakesImmediatelyWhenClaudeProcessExitsBeforeControlResponse() = withStub(
        """
        import json, sys
        for line in sys.stdin:
            row = json.loads(line)
            if row.get("type") == "control_request":
                if row["request"]["subtype"] == "initialize":
                    resp = {"subtype": "success", "request_id": row["request_id"]}
                    print(json.dumps({"type": "control_response", "response": resp}), flush=True)
                elif row["request"]["subtype"] == "interrupt":
                    sys.exit(1)
        """.trimIndent(),
    ) { root, runtime ->
        val session = runtime.open(AgentRequest(spec(), "Wait", root.path))
        val started = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            scope.launch { session.events.collect { if (it is AgentEvent.TurnStarted) started.complete(Unit) } }
            withTimeout(3_000) { started.await() }
            val outcome = withTimeout(2_000) { session.interrupt() }
            assertIs<CommandOutcome.Failed>(outcome)
        } finally {
            scope.cancel()
            session.close()
        }
    }

    @Test
    fun claudeAppDesktopHonoursSmallSendBudgetAndCancelsWaitingInterrupt() = runBlocking {
        val home = Files.createTempDirectory("claude-app-hardening").toRealPath().toFile()
        val work = Files.createTempDirectory("claude-app-work").toRealPath().toFile()
        try {
            File(home, "Applications/Claude.app").mkdirs()
            val idleApp = ClaudeApp(home, File(home, "Applications/Claude.app")) { _ -> }
            val timeoutEvents = withTimeout(3_000) {
                ClaudeAppRuntime(idleApp, briefs = File(home, "briefs"))
                    .run(AgentRequest(spec(timeoutMillis = 250, target = ExecutionTarget.Desktop), "Brief", work.path))
                    .toList()
            }
            val timedOut = timeoutEvents.filterIsInstance<AgentEvent.Finished>().single().outcome
            assertFalse(timedOut.ok)
            assertContains(timedOut.failure.orEmpty(), "Nobody sent it")

            val waitingSession = ClaudeAppRuntime(idleApp, briefs = File(home, "briefs"))
                .open(AgentRequest(spec(timeoutMillis = 5_000, target = ExecutionTarget.Desktop), "Brief", work.path))
            val waiting = CompletableDeferred<Unit>()
            val waitingJob = async {
                waitingSession.events.onEach { event ->
                    if (event is AgentEvent.Activity && event.item.id == "claude-app-send") waiting.complete(Unit)
                }.toList()
            }
            try {
                withTimeout(2_000) { waiting.await() }
                assertIs<CommandOutcome.Unsupported>(waitingSession.resolve("req-1", AgentDecision.Approve))
                assertEquals(CommandOutcome.Accepted, waitingSession.interrupt())
                val cancelled = withTimeout(3_000) { waitingJob.await() }
                    .filterIsInstance<AgentEvent.Finished>().single().outcome
                assertTrue(cancelled.interrupted)
            } finally {
                waitingJob.cancel()
                waitingSession.close()
            }
        } finally {
            home.deleteTreeSafely(within = temporary)
            work.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun claudeAppDesktopWaitsForAdoptedCliSessionBeforeReadingTranscript() = runBlocking {
        val home = Files.createTempDirectory("claude-app-adopt").toRealPath().toFile()
        val work = Files.createTempDirectory("claude-app-adopt-work").toRealPath().toFile()
        try {
            File(home, "Applications/Claude.app").mkdirs()
            val transcript = File(home, ".claude/projects/-work/cli-adopted.jsonl").apply {
                parentFile.mkdirs()
                writeText("""{"type":"user","message":{"content":"Earlier"}}""" + "\n")
            }
            val adopted = CompletableDeferred<Unit>()
            val adoptApp = ClaudeApp(home, File(home, "Applications/Claude.app")) { url ->
                if (url == "claude://resume?session=cli-adopted") adopted.complete(Unit)
            }
            val adoptSession = ClaudeAppRuntime(adoptApp, briefs = File(home, "briefs")).open(
                AgentRequest(
                    spec(timeoutMillis = 5_000, target = ExecutionTarget.Desktop),
                    "Continue",
                    work.path,
                    resume = ProviderSession(RuntimeKind.ClaudeCode, "cli-adopted"),
                ),
            )
            val adoptJob = async { adoptSession.events.toList() }
            try {
                withTimeout(2_000) { adopted.await() }
                delay(150)
                val now = System.currentTimeMillis()
                val sessionJson = """{"sessionId":"local_adopt","cliSessionId":"cli-adopted",""" +
                    """"cwd":"${work.path}","createdAt":$now,"title":"Adopted"}"""
                File(home, "Library/Application Support/Claude/claude-code-sessions/acc/org/local_adopt.json")
                    .apply { parentFile.mkdirs() }
                    .writeText(sessionJson)
                delay(200)
                val turn = """{"type":"user","message":{"content":"Continue"}}""" + "\n" +
                    """{"type":"assistant","message":{"stop_reason":"end_turn",""" +
                    """"content":[{"type":"text","text":"Adopted answer"}]}}""" + "\n"
                transcript.appendText(turn)
                val finished = withTimeout(5_000) { adoptJob.await() }
                    .filterIsInstance<AgentEvent.Finished>().single().outcome
                assertTrue(finished.ok, finished.failure)
                assertEquals("Adopted answer", finished.text)
            } finally {
                adoptJob.cancel()
                adoptSession.close()
            }
        } finally {
            home.deleteTreeSafely(within = temporary)
            work.deleteTreeSafely(within = temporary)
        }
    }
}
