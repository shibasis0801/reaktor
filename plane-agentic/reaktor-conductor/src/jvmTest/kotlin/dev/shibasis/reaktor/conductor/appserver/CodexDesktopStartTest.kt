package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class CodexDesktopStartTest {
    @Test fun theFirstTurnIsPersistedAndTheNamedThreadIsOpenedInTheApp() = runBlocking {
        val (events, outcome) = runDesktopStart("max")
        assertEquals(ProviderSession(RuntimeKind.Codex, Thread), events.filterIsInstance<AgentEvent.Started>().single().session)
        assertEquals("accepted-turn", events.filterIsInstance<AgentEvent.TurnStarted>().single().turnId)
        assertIs<AgentEvent.Started>(events.first())
        assertEquals("Fixture answer", outcome.text)
        assertTrue(outcome.ok, outcome.failure)
        assertEquals(EffortRecord(NativeEffort("max"), NativeEffort("max"), NativeEffort("max")), outcome.effort)
    }

    @Test fun theAcceptedTurnsRecordedEffortOverridesTheRpcDefaultAndOtherTurns() = runBlocking {
        val (_, outcome) = runDesktopStart("low")
        assertFalse(outcome.ok)
        assertEquals("Fixture answer", outcome.text)
        assertContains(outcome.failure.orEmpty(), "different recorded effort")
        assertEquals(NativeEffort("low"), outcome.effort.observed)
    }

    @Test fun anUnnamedStartUsesTheFirstLineOfThePrompt() = runBlocking {
        val (_, outcome) = runDesktopStart("max", title = null)
        assertTrue(outcome.ok, outcome.failure)
    }

    @Test fun aNamingRejectionLeavesTheCompletedTurnAndRecordsAFinding() = runBlocking {
        val (events, outcome) = runDesktopStart("max", namingError = true)
        assertTrue(outcome.ok, outcome.failure)
        assertNull(outcome.failure)
        assertEquals("Fixture answer", outcome.text)
        val finding = events.filterIsInstance<AgentEvent.Activity>().single().item
        assertEquals("codex-desktop-title", finding.id)
        assertEquals(ActivityStatus.Failed, finding.status)
        assertContains(finding.output.orEmpty(), "thread/name/set failed (Codex app-server error -32603)")
    }

    private suspend fun runDesktopStart(
        recorded: String, title: String? = "Fixture session title", namingError: Boolean = false,
    ): Pair<List<AgentEvent>, AgentOutcome> {
        val home = Files.createTempDirectory("codex-desktop-start").toRealPath().toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val folder = home.resolve("project/subfolder").apply { mkdirs() }
            val application = home.resolve("Applications/ChatGPT.app")
            application.resolve(BundledCodexExecutable).apply {
                parentFile.mkdirs()
                writeText("#!/usr/bin/env python3\n" + Server
                    .replace("FIXTURE_EFFORT", recorded)
                    .replace("FIXTURE_TITLE", title ?: "Fixture prompt title")
                    .replace("FIXTURE_NAME_ERROR", if (namingError) "True" else "False"))
                check(setExecutable(true))
            }
            val opened = mutableListOf<String>()
            val runtime = CodexAppServerRuntime(scope, { resolveCodexAppServerExecutable(null, listOf(application)) }).apply {
                desktopDefaults = { CodexDesktopDefaults("danger-full-access", "never") }
                wakeDesktopThread = { id ->
                    assertTrue(folder.resolve("rollout.jsonl").isFile)
                    assertEquals(title ?: "Fixture prompt title", folder.resolve("title").readText())
                    folder.resolve("woken").createNewFile()
                    opened.add(id)
                }
            }
            val request = AgentRequest(
                AgentSpec(AgentId("codex"), "Codex", RuntimeKind.Codex, "", tools = ToolPolicy(allowWrites = true),
                    effort = NativeEffort("max"), attributes = mapOf(ExecutionTarget.Attribute to ExecutionTarget.Desktop.name)),
                "Fixture prompt title\nFixture prompt body", folder.path, conversationTitle = title)
            val events = withTimeout(10_000) { runtime.run(request).toList() }
            assertEquals(listOf(Thread), opened)
            return events to events.filterIsInstance<AgentEvent.Finished>().single().outcome
        } finally {
            scope.cancel()
            home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private companion object {
        const val Thread = "01a19999-0000-7000-8000-000000000003"
        val Server = """
            import json
            import pathlib
            import sys
            import time

            assert sys.argv[1:] == ["app-server"]
            thread = "$Thread"
            turn = "accepted-turn"
            rollout = pathlib.Path.cwd() / "rollout.jsonl"

            def emit(event):
                print(json.dumps(event), flush=True)

            def answer(request, result):
                emit({"id": request["id"], "result": result})

            for line in sys.stdin:
                request = json.loads(line)
                method = request["method"]
                params = request.get("params", {})
                if method == "initialize":
                    assert params["capabilities"]["experimentalApi"] is True
                    answer(request, {})
                elif method == "thread/start":
                    assert params["cwd"] == str(pathlib.Path.cwd())
                    assert params["approvalPolicy"] == "never"
                    assert params["sandbox"] == "danger-full-access"
                    assert params["ephemeral"] is False
                    assert params["config"]["model_reasoning_effort"] == "max"
                    answer(request, {"thread": {"id": thread, "path": None}, "reasoningEffort": "max"})
                elif method == "thread/name/set":
                    assert not rollout.exists()
                    assert params == {"threadId": thread, "name": "FIXTURE_TITLE"}
                    pathlib.Path("title").write_text(params["name"])
                    if FIXTURE_NAME_ERROR:
                        emit({"id": request["id"], "error": {"code": -32603, "message": "Fixture name rejected"}})
                    else:
                        answer(request, {})
                elif method == "turn/start":
                    assert pathlib.Path("title").is_file()
                    assert params["threadId"] == thread and params["effort"] == "max"
                    assert params["input"] == [{"type": "text", "text": "Fixture prompt title\nFixture prompt body"}]
                    with rollout.open("w") as log:
                        for turn_id, effort in [(turn, "FIXTURE_EFFORT"), ("another-turn", "max")]:
                            print(json.dumps({"type": "turn_context", "payload": {
                                "turn_id": turn_id, "effort": effort,
                                "collaboration_mode": {"settings": {"reasoning_effort": effort}},
                            }}), file=log)
                    emit({"method": "turn/started", "params": {"threadId": thread, "turn": {"id": turn}}})
                    answer(request, {"turn": {"id": turn}})
                elif method == "thread/read":
                    answer(request, {"thread": {"id": thread, "path": str(rollout)}})
                    deadline = time.monotonic() + 5
                    while not pathlib.Path("woken").exists():
                        assert time.monotonic() < deadline
                        time.sleep(0.01)
                    emit({"method": "turn/completed", "params": {"threadId": thread, "turn": {
                        "id": turn, "status": "completed", "items": [{"type": "agentMessage", "text": "Fixture answer"}],
                    }}})
                elif method != "initialized":
                    raise AssertionError(method)
        """.trimIndent()
    }
}
