package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CodexEffortMessagesTest {
    @Test fun verifiesTheAcceptedTurnAndKeepsItsServerUntilItFinishes() = runBlocking {
        fixture("high") { messages, _, finish, processes, wakes ->
            val receipt = messages.send(ThreadId, "Fixture message", NativeEffort("high"))
            assertEquals(CodexEffortDelivery("accepted-turn", NativeEffort("high")), receipt)
            assertEquals(listOf(ThreadId), wakes)
            val server = processes.single()
            assertTrue(server.isAlive)
            assertContains(messages.send(ThreadId, "Another message", NativeEffort("low")).detail.orEmpty(), "busy")
            assertEquals(1, processes.size)
            finish.writeText("done")
            assertTrue(server.waitFor(5, TimeUnit.SECONDS))
        }
    }

    @Test fun reportsMismatchedAndMissingContextForTheAcceptedTurn() = runBlocking {
        for (recorded in listOf("low", "")) {
            fixture(recorded) { messages, _, finish, _, _ ->
                val receipt = messages.send(ThreadId, "Fixture message", NativeEffort("high"))
                assertEquals("accepted-turn", receipt.turnId)
                assertEquals(recorded.takeIf(String::isNotEmpty)?.let(::NativeEffort), receipt.observed)
                assertContains(receipt.detail.orEmpty(), if (recorded.isEmpty()) "could not be confirmed" else "different recorded effort")
                finish.writeText("done")
            }
        }
    }

    @Test fun doesNotResumeAThreadWithAnOpenTurn() = runBlocking {
        fixture("high") { messages, rollout, _, processes, wakes ->
            rollout.appendText("""{"type":"event_msg","payload":{"type":"task_started","turn_id":"active-turn"}}""" + "\n")
            val receipt = messages.send(ThreadId, "Fixture message", NativeEffort("high"))
            assertContains(receipt.detail.orEmpty(), "busy")
            assertNull(receipt.turnId)
            assertTrue(processes.isEmpty())
            assertTrue(wakes.isEmpty())
        }
    }

    @Test fun aRejectedResumeReportsItsStageAndDoesNotStartATurn() = runBlocking {
        fixture("high", resumeError = true) { messages, _, _, processes, wakes ->
            val receipt = messages.send(ThreadId, "Fixture message", NativeEffort("high"))
            assertNull(receipt.turnId)
            assertEquals("thread/resume failed (Codex app-server error -32602)", receipt.detail)
            assertTrue(wakes.isEmpty())
            assertTrue(processes.single().waitFor(5, TimeUnit.SECONDS))
        }
    }

    private suspend fun fixture(
        recorded: String,
        resumeError: Boolean = false,
        test: suspend (CodexEffortMessages, File, File, List<Process>, List<String>) -> Unit,
    ) {
        val home = Files.createTempDirectory("codex-effort").toRealPath().toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val now = LocalDate.now()
        val day = now.format(DateTimeFormatter.ofPattern("yyyy/MM/dd"))
        val rollout = home.resolve(".codex/sessions/$day/rollout-${now}T00-00-00-$ThreadId.jsonl")
        val finish = home.resolve("finish")
        val processes = mutableListOf<Process>()
        val wakes = mutableListOf<String>()
        try {
            rollout.parentFile.mkdirs()
            rollout.writeText(buildJsonObject {
                put("type", "session_meta")
                putJsonObject("payload") { put("id", ThreadId); put("cwd", home.path) }
            }.toString() + "\n" + """{"type":"turn_context","payload":{"model":"fixture-model"}}""" + "\n")
            val messages = CodexEffortMessages(home, scope, launchServer = { folder ->
                assertEquals(home, folder)
                ProcessBuilder("python3", "-B", "-u", "-c", Server, ThreadId, rollout.path, finish.path, recorded, resumeError.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start().also(processes::add)
            }, wake = { wakes.add(it) }, evidenceMillis = 500)
            test(messages, rollout, finish, processes, wakes)
        } finally {
            scope.cancel()
            processes.forEach { if (it.isAlive) stopNativeProcess(it) }
            home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private companion object {
        const val ThreadId = "01a19999-0000-7000-8000-000000000002"
        val Server = """
            import json
            import pathlib
            import sys
            import time

            thread, rollout, finish, recorded, resume_error = sys.argv[1:]
            def emit(event):
                print(json.dumps(event), flush=True)

            def answer(message, result):
                emit({"id": message["id"], "result": result})

            for line in sys.stdin:
                message = json.loads(line)
                method = message["method"]
                if method == "initialize":
                    assert message["params"]["capabilities"]["experimentalApi"] is True
                    answer(message, {})
                elif method == "thread/resume":
                    assert message["params"] == {
                        "threadId": thread, "model": "fixture-model", "excludeTurns": True,
                        "config": {"model_reasoning_effort": "high"},
                    }
                    if resume_error == "true":
                        emit({"id": message["id"], "error": {"code": -32602, "message": "Fixture resume rejected"}})
                    else:
                        answer(message, {"thread": {"id": thread}, "model": "fixture-model", "reasoningEffort": "high"})
                elif method == "turn/start":
                    assert message["params"] == {
                        "threadId": thread, "model": "fixture-model", "effort": "high",
                        "input": [{"type": "text", "text": "Fixture message"}],
                    }
                    with open(rollout, "a") as file:
                        if recorded:
                            file.write(json.dumps({"type": "turn_context", "payload": {
                                "turn_id": "accepted-turn", "effort": recorded,
                                "collaboration_mode": {"settings": {"reasoning_effort": recorded}},
                            }}) + "\n")
                        file.write(json.dumps({"type": "turn_context", "payload": {
                            "turn_id": "unrelated-turn", "effort": "high",
                        }}) + "\n")
                    emit({"method": "turn/completed", "params": {"threadId": thread, "turn": {"id": "unrelated-turn"}}})
                    answer(message, {"turn": {"id": "accepted-turn"}})
                    deadline = time.monotonic() + 10
                    while not pathlib.Path(finish).exists() and time.monotonic() < deadline:
                        time.sleep(0.025)
                    emit({"method": "turn/completed", "params": {"threadId": thread, "turn": {"id": "accepted-turn"}}})
        """.trimIndent()
    }
}
