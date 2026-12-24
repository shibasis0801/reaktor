package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely

import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.worklog.PlanState
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HarnessSessionsTest {
    private val now = Instant.parse("2026-10-02T07:00:00Z").toEpochMilli()
    private lateinit var home: File
    private lateinit var workspace: File

    @BeforeTest fun machine() {
        home = Files.createTempDirectory("harness-home").toFile()
        workspace = Files.createTempDirectory("harness-dev").toFile().resolve("bestbuds").apply { mkdirs() }.canonicalFile
        val ws = workspace.path
        val parent = workspace.parentFile.path
        claude("-in-workspace", "c1", ws, now - 30_000,
            """{"type":"user","cwd":"$ws","sessionId":"c1","version":"2.1.284","gitBranch":"main","entrypoint":"cli","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"<command-name>/clear</command-name>"}}""",
            """{"type":"user","cwd":"$ws","sessionId":"c1","timestamp":"2026-10-02T06:00:01Z","message":{"role":"user","content":[{"type":"text","text":"Fix the agent pane\nand the AI pane"}]}}""",
            """{"type":"assistant","timestamp":"2026-10-02T06:59:00Z","message":{"model":"claude-opus-5-6","content":[{"type":"tool_use","name":"Edit","input":{"file_path":"$ws/modules/engine/Agent.kt"}},{"type":"tool_use","name":"mcp__reaktor__graph_query","input":{"query":"impact"}}]}}""",
            """{"type":"custom-title","customTitle":"Hangar agent pane","sessionId":"c1"}""")
        claude("-elsewhere", "c2", "/tmp/elsewhere", now - 30_000,
            """{"type":"user","cwd":"/tmp/elsewhere","sessionId":"c2","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"Unrelated"}}""")
        claude("-stale", "c3", ws, now - 4 * 86_400_000L,
            """{"type":"user","cwd":"$ws","sessionId":"c3","timestamp":"2026-09-28T06:00:00Z","message":{"role":"user","content":"Old work"}}""")
        File(home, ".codex/session_index.jsonl").apply { parentFile.mkdirs() }
            .writeText("""{"id":"x1","thread_name":"Draft","updated_at":"2026-10-01T10:00:00Z"}""" + "\n" +
                """{"id":"x1","thread_name":"Wire the gateway","updated_at":"2026-10-02T06:00:00Z"}""" + "\n")
        File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T10-00-00-x1.jsonl").apply { parentFile.mkdirs() }.apply {
            writeText(listOf(
                """{"timestamp":"2026-10-01T10:00:00Z","type":"session_meta","payload":{"id":"x1","cwd":"$parent","originator":"Codex Desktop","cli_version":"0.159.0","timestamp":"2026-10-01T10:00:00Z"}}""",
                """{"timestamp":"2026-10-01T10:00:01Z","type":"turn_context","payload":{"cwd":"$parent","model":"gpt-6.1-sol","effort":"xhigh","workspace_roots":["$ws"]}}""",
                """{"timestamp":"2026-10-02T06:58:00Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"McpToolCall","server":"reaktor","tool":"system_topology","status":"completed"}}}""",
                """{"timestamp":"2026-10-02T06:58:30Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"FileChange","changes":{"$ws/targets/botServer/wrangler.json":{"type":"update"}}}}}""",
                """{"timestamp":"2026-10-02T06:58:40Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"CommandExecution","command":["/bin/zsh","-lc","./gradlew :engine:jvmTest\n--console=plain"]}}}""",
                """{"timestamp":"2026-10-02T06:58:50Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":31364}}}}""",
            ).joinToString("\n", postfix = "\n"))
            setLastModified(now - 90_000)
        }
    }

    @AfterTest fun clean() {
        home.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        workspace.parentFile.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
    }

    @Test fun aParentWorkspaceDoesNotDonateItsSessionsToAChild() {
        claude("-parent", "parent-only", workspace.parentFile.path, now - 1000,
            """{"type":"user","cwd":"${workspace.parentFile.path}","sessionId":"parent-only","message":{"content":"Parent work"}}""")
        assertTrue(HarnessSessions.read(workspace, home, now, processes()).none { it.id == "parent-only" })
    }

    @Test fun aCompletedCodexTurnIsEndedImmediatelyWhenItsProcessClosed() {
        val file = File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T10-00-00-x1.jsonl")
        file.appendText("""{"timestamp":"2026-10-02T06:59:59Z","type":"event_msg","payload":{"type":"task_complete","turn_id":"finished"}}""" + "\n")
        file.setLastModified(now - 1000)
        assertEquals(HarnessActivity.Ended, HarnessSessions.read(workspace, home, now, processes()).first { it.id == "x1" }.activity)
    }

    @Test fun aRecentlyClosedCodexProcessDoesNotKeepItsTurnWorking() {
        val file = File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T10-00-00-x1.jsonl")
        file.appendText("""{"timestamp":"2026-10-02T06:59:59Z","type":"event_msg","payload":{"type":"task_started","turn_id":"closed"}}""" + "\n")
        file.setLastModified(now - 1000)
        assertEquals(HarnessActivity.Ended, HarnessSessions.read(workspace, home, now, processes()).first { it.id == "x1" }.activity)
    }

    @Test fun aClaudeResultEndsImmediatelyWithoutALiveProcess() {
        val file = File(home, ".claude/projects/-in-workspace/c1.jsonl")
        file.appendText("""{"type":"result","timestamp":"2026-10-02T06:59:59Z","result":"An invented finished answer"}""" + "\n")
        file.setLastModified(now - 1000)
        assertEquals(HarnessActivity.Ended, HarnessSessions.read(workspace, home, now, processes()).first { it.id == "c1" }.activity)
    }

    @Test fun aGeminiAnswerWaitsQuietlyAndAnErrorEndsImmediately() {
        val file = home.resolve(".gemini/antigravity-cli/brain/gemini-fixture/.system_generated/logs/transcript.jsonl").apply { parentFile.mkdirs() }
        file.writeText("""{"step_index":0,"type":"USER_INPUT","content":"Invented task"}""" + "\n" +
            """{"step_index":1,"type":"PLANNER_RESPONSE","content":"Finished answer","tool_calls":[{"name":"view_file","args":{"AbsolutePath":"${workspace.path}/Source.kt"}}]}""" + "\n" +
            """{"step_index":2,"type":"VIEW_FILE","content":"Invented result"}""" + "\n")
        file.setLastModified(now - 1000)
        fun read() = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "gemini-fixture" }
        assertEquals(HarnessActivity.Waiting, read().activity)
        file.appendText("""{"step_index":3,"type":"ERROR_MESSAGE","content":"Invented failure"}""" + "\n")
        file.setLastModified(now)
        assertEquals(HarnessActivity.Ended, read().activity)
    }

    @Test fun geminiRefreshAgreesWithDiscoveryForAQuietAnswerAndAnError() {
        val file = home.resolve(".gemini/antigravity-cli/brain/refresh-fixture/.system_generated/logs/transcript.jsonl").apply { parentFile.mkdirs() }
        file.writeText("""{"step_index":0,"type":"USER_INPUT","content":"Invented task"}""" + "\n" +
            """{"step_index":1,"type":"PLANNER_RESPONSE","content":"Finished answer","tool_calls":[{"name":"view_file","args":{"AbsolutePath":"${workspace.path}/Source.kt"}}]}""" + "\n" +
            """{"step_index":2,"type":"VIEW_FILE","content":"Invented result"}""" + "\n")
        file.setLastModified(now - 1000)
        fun listed(at: Long) = HarnessSessions.read(workspace, home, at, processes()).first { it.id == "refresh-fixture" }
        for (at in listOf(now, now + 180_000)) {
            val session = listed(at)
            assertEquals(session.activity, HarnessSessions.refresh(session, home, at, processes())?.activity)
            assertEquals(HarnessActivity.Waiting, session.activity)
        }
        file.appendText("""{"step_index":3,"type":"ERROR_MESSAGE","content":"Invented failure"}""" + "\n")
        file.setLastModified(now)
        val failed = listed(now)
        assertEquals(HarnessActivity.Ended, HarnessSessions.refresh(failed, home, now, processes())?.activity)
    }

    @Test fun geminiDiscoveryUsesTheRuntimeStatusWithoutAnHttpReadOfItsOwn() = kotlinx.coroutines.runBlocking {
        val id = "cached-status"
        val file = home.resolve(".gemini/antigravity/brain/$id/.system_generated/logs/transcript.jsonl").apply { parentFile.mkdirs() }
        file.writeText("""{"type":"USER_INPUT","content":"Invented request"}""" + "\n" +
            """{"type":"PLANNER_RESPONSE","content":"Invented answer","tool_calls":[{"id":"call","name":"view_file","args":{"AbsolutePath":"${workspace.path}/Source.kt"}}]}""" + "\n" +
            """{"type":"GENERIC","content":"Invented result"}""" + "\n")
        file.setLastModified(now - 1000)
        var running = true
        var calls = 0
        val app = AntigravityApp(home = home, transport = { _, _, _ ->
            calls++
            kotlinx.serialization.json.buildJsonObject {
                put("trajectorySummaries", kotlinx.serialization.json.buildJsonObject {
                    put(id, kotlinx.serialization.json.buildJsonObject {
                        put("status", kotlinx.serialization.json.JsonPrimitive(if (running) "CASCADE_RUN_STATUS_RUNNING" else "CASCADE_RUN_STATUS_IDLE"))
                        put("stepCount", kotlinx.serialization.json.JsonPrimitive(3))
                        put("latestExecutorTerminationReason", kotlinx.serialization.json.JsonPrimitive(if (running) "" else "EXECUTOR_TERMINATION_REASON_USER_CANCELED"))
                    })
                })
            }
        })
        fun read() = HarnessSessions.read(workspace, home, now, processes()).first { it.id == id }
        app.run(AntigravityApp.Hub(1, "invented"), id)
        assertEquals(HarnessActivity.Working, read().activity)
        assertEquals(1, calls)
        running = false
        app.run(AntigravityApp.Hub(1, "invented"), id)
        val ended = read()
        assertEquals(HarnessActivity.Ended, ended.activity)
        assertEquals(ended.activity, HarnessSessions.refresh(ended, home, now, processes())?.activity)
        assertEquals(HarnessActivity.Ended, HarnessSessions.refresh(ended, home, now + HarnessSession.LiveMillis * 3, processes())?.activity)
        assertEquals(2, calls)
    }

    @Test fun aSiblingWorkspaceDoesNotDonateItsSessions() {
        claude("-sibling", "sibling-only", workspace.path + "-hangar-chat", now - 1000,
            """{"type":"user","cwd":"${workspace.path}-hangar-chat","sessionId":"sibling-only","message":{"content":"Sibling work"}}""")
        assertTrue(HarnessSessions.read(workspace, home, now, processes()).none { it.id == "sibling-only" })
    }

    @Test fun findsTheClaudeAndCodexSessionsWorkingOnThisWorkspace() {
        val sessions = HarnessSessions.read(workspace, home, now)
        assertEquals(listOf("c1", "x1"), sessions.map { it.id })

        val claude = sessions.first()
        assertEquals(RuntimeKind.ClaudeCode, claude.runtime)
        assertEquals("Hangar agent pane", claude.title)
        assertEquals("claude-opus-5-6", claude.model)
        assertEquals(listOf("modules/engine/Agent.kt"), claude.files)
        assertEquals(1, claude.doorCalls)
        assertEquals(listOf("Edit", "reaktor · graph_query"), claude.steps.map { it.tool })
        assertTrue(claude.live(now))
        assertEquals("claude --resume c1", claude.resumeCommand())

        val codex = sessions.last()
        assertEquals(RuntimeKind.Codex, codex.runtime)
        assertEquals("Wire the gateway", codex.title)
        assertEquals("gpt-6.1-sol", codex.model)
        assertEquals("xhigh", codex.effort)
        assertEquals(31364L, codex.tokens)
        assertEquals(1, codex.doorCalls)
        assertEquals(listOf("targets/botServer/wrangler.json"), codex.files)
        assertEquals("./gradlew :engine:jvmTest", codex.steps.last().detail)
        assertTrue(codex.live(now))
    }

    @Test fun aSessionWithNoTitleFallsBackToItsFirstRealPrompt() {
        File(home, ".claude/projects/-in-workspace/c1.jsonl").apply {
            writeText(readLines().filterNot { "custom-title" in it }.joinToString("\n", postfix = "\n"))
            setLastModified(now - 30_000)
        }
        assertEquals("Fix the agent pane", HarnessSessions.read(workspace, home, now).first { it.id == "c1" }.title)
    }

    @Test fun aContinuedClaudeSessionIsItsOwnSessionEvenWhenItStartsWithItsParentsHistory() {
        val ws = workspace.path
        claude("-in-workspace", "c4", ws, now - 10_000,
            """{"type":"user","cwd":"$ws","sessionId":"c1","timestamp":"2026-10-02T06:00:01Z","message":{"role":"user","content":"Fix the agent pane"}}""",
            """{"type":"user","cwd":"$ws","sessionId":"c4","timestamp":"2026-10-02T06:59:30Z","message":{"role":"user","content":"Carry on"}}""")
        val claude = HarnessSessions.read(workspace, home, now).filter { it.runtime == RuntimeKind.ClaudeCode }
        assertEquals(listOf("c4", "c1"), claude.map { it.id })
        assertEquals("claude --resume c4", claude.first().resumeCommand())
    }

    @Test fun transcriptsWrittenUnderOneSessionAreOneSessionFromTheLatestTranscript() {
        val latest = File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T12-00-00-x1.jsonl").apply {
            writeText("""{"timestamp":"2026-10-01T12:00:00Z","type":"session_meta","payload":{"id":"x1","cwd":"${workspace.path}","timestamp":"2026-10-01T12:00:00Z"}}""" + "\n")
            setLastModified(now - 60_000)
        }
        val codex = HarnessSessions.read(workspace, home, now).filter { it.runtime == RuntimeKind.Codex }
        assertEquals(listOf("x1"), codex.map { it.id })
        assertEquals(latest.path, codex.single().transcript)
    }

    @Test fun aRunningClaudeSessionTakesItsStateAndNameFromTheLiveRegistry() {
        val ws = workspace.path
        claude("-in-workspace", "c5", ws, now - 600_000,
            """{"type":"user","cwd":"$ws","sessionId":"c5","entrypoint":"cli","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"Port the board"}}""")
        registry(111, "c5", ws, "busy", "Board port", "claude-desktop")
        registry(222, "c1", ws, "idle", "Ignored when the transcript is titled", "cli")
        registry(333, "c9", workspace.parentFile.path, "idle", "Planning the week", "claude-desktop")
        registry(444, "c3", ws, "busy", "Dead process", "cli")
        File(home, ".claude/sessions/111.0123.key").writeText("never read")
        val sessions = HarnessSessions.read(workspace, home, now, processes(alive = setOf(111, 222, 333))).associateBy { it.id }

        assertEquals(HarnessActivity.Working, sessions.getValue("c5").activity)
        assertEquals("Board port", sessions.getValue("c5").title)
        assertEquals("claude-desktop", sessions.getValue("c5").origin)
        assertEquals(111L, sessions.getValue("c5").pid)
        assertEquals(HarnessActivity.Waiting, sessions.getValue("c1").activity)
        assertEquals("Hangar agent pane", sessions.getValue("c1").title)
        assertTrue("c9" !in sessions)
        assertEquals(null, sessions["c3"])
    }

    @Test fun aClaudeSessionOutsideTheRegistryIsWorkingOnlyWhileItsTranscriptMoves() {
        val sessions = HarnessSessions.read(workspace, home, now, processes()).associateBy { it.id }
        assertEquals(HarnessActivity.Working, sessions.getValue("c1").activity)
        File(home, ".claude/projects/-in-workspace/c1.jsonl").setLastModified(now - 600_000)
        assertEquals(HarnessActivity.Ended, HarnessSessions.read(workspace, home, now, processes()).first { it.id == "c1" }.activity)
    }

    @Test fun aCodexBoundaryBeforeTwoMegabytesStillDeterminesTheCurrentTurn() {
        val file = File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T10-00-00-x1.jsonl")
        val started = "2026-10-02T06:00:00Z"
        file.appendText("""{"timestamp":"$started","type":"event_msg","payload":{"type":"task_started","turn_id":"long-turn"}}""" + "\n")
        file.appendText((1..2200).joinToString("\n", postfix = "\n") {
            """{"type":"event_msg","payload":{"type":"agent_message","message":"${"x".repeat(1000)}"}}"""
        })
        file.setLastModified(now - 1000)
        fun read() = HarnessSessions.read(workspace, home, now, processes(open = setOf(file.path))).first { it.id == "x1" }
        val live = read()
        assertEquals(HarnessActivity.Working, live.activity)
        val turnAt = live.javaClass.methods.firstOrNull { it.name == "getTurnStartedAt" }?.invoke(live)
        assertEquals(Instant.parse(started).toEpochMilli(), turnAt)
        file.appendText("""{"timestamp":"2026-10-02T06:59:59Z","type":"event_msg","payload":{"type":"task_complete","turn_id":"long-turn"}}""" + "\n")
        file.setLastModified(now)
        assertEquals(HarnessActivity.Waiting, read().activity)
    }

    @Test fun aCodexThreadIsWorkingInATurnWaitingWhenOpenAndEndedWhenClosed() {
        val transcript = File(home, ".codex/sessions/2026/10/01/rollout-2026-10-01T10-00-00-x1.jsonl")
        fun state(open: Boolean, modified: Long = now - 600_000): HarnessActivity {
            transcript.setLastModified(modified)
            return HarnessSessions.read(workspace, home, now, processes(open = if (open) setOf(transcript.path) else emptySet()))
                .first { it.id == "x1" }.activity
        }
        assertEquals(HarnessActivity.Ended, state(open = false))
        assertEquals(HarnessActivity.Waiting, state(open = true))
        transcript.appendText("""{"timestamp":"2026-10-02T06:59:00Z","type":"event_msg","payload":{"type":"task_started","turn_id":"t2"}}""" + "\n")
        assertEquals(HarnessActivity.Working, state(open = true))
        assertEquals(HarnessActivity.Ended, state(open = false, modified = now - 30_000))
        assertEquals(HarnessActivity.Ended, state(open = false))
        transcript.appendText("""{"timestamp":"2026-10-02T06:59:10Z","type":"event_msg","payload":{"type":"exec_approval_request","call_id":"a1"}}""" + "\n" +
            """{"timestamp":"2026-10-02T06:59:11Z","type":"event_msg","payload":{"type":"token_count","info":{}}}""" + "\n")
        assertEquals(HarnessActivity.NeedsYou, state(open = true))
        transcript.appendText("""{"timestamp":"2026-10-02T06:59:30Z","type":"event_msg","payload":{"type":"task_complete","turn_id":"t2"}}""" + "\n")
        assertEquals(HarnessActivity.Waiting, state(open = true))
    }

    @Test fun aTimelineReadsPromptsRepliesAndToolsFromEitherHarness() {
        val ws = workspace.path
        claude("-in-workspace", "c6", ws, now - 10_000,
            """{"type":"user","cwd":"$ws","sessionId":"c6","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"<command-name>/clear</command-name>"}}""",
            """{"type":"user","cwd":"$ws","sessionId":"c6","timestamp":"2026-10-02T06:00:01Z","message":{"role":"user","content":[{"type":"text","text":"Add the board"}]}}""",
            """{"type":"assistant","sessionId":"c6","timestamp":"2026-10-02T06:00:05Z","message":{"content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Reading the pane first."},{"type":"tool_use","name":"Edit","input":{"file_path":"$ws/modules/engine/Board.kt"}}]}}""",
            """{"type":"user","sessionId":"c6","timestamp":"2026-10-02T06:00:06Z","message":{"role":"user","content":[{"type":"tool_result","content":"ok"}]}}""",
            """{"type":"assistant","sessionId":"c6","isSidechain":true,"timestamp":"2026-10-02T06:00:07Z","message":{"content":[{"type":"text","text":"Subagent chatter"}]}}""")
        val claude = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "c6" }
        val entries = HarnessSessions.timeline(claude, workspace).entries
        assertEquals(listOf(HarnessEntryKind.Prompt, HarnessEntryKind.Reply, HarnessEntryKind.Tool), entries.map { it.kind })
        assertEquals("Add the board", entries[0].text)
        assertEquals("modules/engine/Board.kt", entries[2].file)

        val codex = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "x1" }
        File(codex.transcript).appendText(listOf(
            """{"timestamp":"2026-10-02T06:59:00Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"UserMessage","content":[{"type":"text","text":"Ship it"}]}}}""",
            """{"timestamp":"2026-10-02T06:59:05Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"AgentMessage","content":[{"type":"Text","text":"Shipping."}]}}}""",
            """{"timestamp":"2026-10-02T06:59:06Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"CommandExecution","command":["/bin/zsh"],"parsed_cmd":[{"type":"unknown","cmd":"./gradlew pr"}]}}}""",
        ).joinToString("\n", postfix = "\n"))
        val timeline = HarnessSessions.timeline(codex, workspace).entries
        assertEquals("Ship it", timeline.first { it.kind == HarnessEntryKind.Prompt }.text)
        assertEquals("Shipping.", timeline.first { it.kind == HarnessEntryKind.Reply }.text)
        assertEquals("./gradlew pr", timeline.last().detail)
        assertEquals("targets/botServer/wrangler.json", timeline.first { it.text == "edit" }.file)
    }

    @Test fun everyFileASessionEditedIsFoundAcrossItsWholeTranscriptAndAsItGrows() {
        val ws = workspace.path
        val output = """{"type":"user","sessionId":"c7","timestamp":"2026-10-02T06:10:00Z","message":{"role":"user","content":[{"type":"tool_result","content":"{\"name\":\"Edit\",\"file_path\":\"$ws/Quoted.kt\"} ${"x".repeat(4_000)}"}]}}"""
        claude("-in-workspace", "c7", ws, now - 10_000,
            """{"type":"user","cwd":"$ws","sessionId":"c7","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"Long work"}}""",
            """{"type":"assistant","sessionId":"c7","timestamp":"2026-10-02T06:00:05Z","message":{"content":[{"type":"tool_use","name":"Write","input":{"file_path":"$ws/modules/early/E.kt"}},{"type":"tool_use","name":"Read","input":{"file_path":"$ws/modules/read/R.kt"}}]}}""",
            *Array(300) { output })
        val session = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "c7" }
        assertEquals(emptyList<String>(), session.files)
        assertEquals(listOf("modules/early/E.kt"), HarnessSessions.edited(session, workspace).map { it.file })

        File(session.transcript).appendText(
            """{"type":"assistant","sessionId":"c7","timestamp":"2026-10-02T06:30:00Z","message":{"content":[{"type":"tool_use","name":"Edit","input":{"file_path":"/elsewhere/reaktor/Late.kt"}}]}}""" + "\n" +
                """{"type":"assistant","sessionId":"c7","timestamp":"2026-10-02T06:40:00Z","message":{"content":[{"type":"tool_use","name":"MultiEdit","input":{"file_path":"$ws/modules/early/E.kt"}}]}}""" + "\n" +
                """{"type":"assistant","sessionId":"c7","timestamp":"2026-10-02T06:41:00Z","message":{"content":[{"type":"tool_use","name":"Edit","input":{"file_path":"$ws/Partial.kt"}}]}}""")
        assertEquals(listOf("modules/early/E.kt", "/elsewhere/reaktor/Late.kt"), HarnessSessions.edited(session, workspace).map { it.file })
        File(session.transcript).appendText("\n")
        val edits = HarnessSessions.edited(session, workspace)
        assertEquals(listOf("modules/early/E.kt", "/elsewhere/reaktor/Late.kt", "Partial.kt"), edits.map { it.file })
        assertEquals(listOf("06:40", "06:30", "06:41").map { Instant.parse("2026-10-02T$it:00Z").toEpochMilli() }, edits.map { it.at })

        val codex = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "x1" }
        assertEquals(listOf(HarnessEdit("targets/botServer/wrangler.json", Instant.parse("2026-10-02T06:58:30Z").toEpochMilli())), HarnessSessions.edited(codex, workspace))
    }

    @Test fun totalsCountEveryStepAndReaktorCallAcrossTheWholeTranscript() {
        val ws = workspace.path
        val door = """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:10:00Z","message":{"content":[{"type":"tool_use","name":"mcp__reaktor__kernel","input":{}}]}}"""
        val shell = """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:20:00Z","message":{"content":[{"type":"tool_use","name":"Bash","input":{"command":"ls"}}]}}"""
        claude("-in-workspace", "c8", ws, now - 10_000,
            """{"type":"user","cwd":"$ws","sessionId":"c8","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"Count me"}}""",
            *Array(30) { door }, *Array(50) { shell })
        val sessions = HarnessSessions.read(workspace, home, now, processes())
        val claude = sessions.first { it.id == "c8" }
        assertEquals(0, claude.doorCalls)
        assertEquals(SessionTotals(80, 30), HarnessSessions.totals(claude))
        assertEquals(SessionTotals(3, 1), HarnessSessions.totals(sessions.first { it.id == "x1" }))
    }

    @Test fun aThreadsOwnChecklistIsReadWithTheFilesEditedUnderEachStep() {
        val ws = workspace.path
        claude("-in-workspace", "c8", ws, now - 10_000,
            """{"type":"user","cwd":"$ws","sessionId":"c8","timestamp":"2026-10-02T06:00:00Z","message":{"role":"user","content":"Revamp the pane"}}""",
            """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:00:05Z","message":{"content":[{"type":"tool_use","name":"mcp__ccd_turn__update_plan","input":{"items":[{"content":"Read the pane","status":"in_progress"},{"content":"Rewrite it","status":"pending"}]}}]}}""",
            """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:01:00Z","message":{"content":[{"type":"tool_use","name":"Edit","input":{"file_path":"$ws/modules/engine/Pane.kt"}}]}}""",
            """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:02:00Z","message":{"content":[{"type":"tool_use","name":"mcp__ccd_turn__update_plan","input":{"advance":true}}]}}""",
            """{"type":"assistant","sessionId":"c8","isSidechain":true,"timestamp":"2026-10-02T06:02:30Z","message":{"content":[{"type":"tool_use","name":"TodoWrite","input":{"todos":[{"content":"A subagent's own list","status":"pending"}]}}]}}""",
            """{"type":"assistant","sessionId":"c8","timestamp":"2026-10-02T06:03:00Z","message":{"content":[{"type":"tool_use","name":"Write","input":{"file_path":"$ws/modules/engine/Rail.kt"}}]}}""")
        File(home, ".codex/sessions/2026/10/02/rollout-2026-10-02T06-00-00-x2.jsonl").apply { parentFile.mkdirs() }.apply {
            writeText(listOf(
                """{"timestamp":"2026-10-02T06:00:00Z","type":"session_meta","payload":{"id":"x2","cwd":"$ws","originator":"codex_cli_rs","cli_version":"0.159.0","timestamp":"2026-10-02T06:00:00Z"}}""",
                """{"timestamp":"2026-10-02T06:00:05Z","type":"response_item","payload":{"type":"function_call","name":"update_plan","call_id":"p1","arguments":"{\"plan\":[{\"step\":\"Map the gateway\",\"status\":\"in_progress\"},{\"step\":\"Wire it\",\"status\":\"pending\"}]}"}}""",
                """{"timestamp":"2026-10-02T06:00:30Z","type":"event_msg","payload":{"type":"item_completed","item":{"type":"FileChange","changes":{"$ws/targets/gateway/Gateway.kt":{"type":"update"}}}}}""",
            ).joinToString("\n", postfix = "\n"))
            setLastModified(now - 60_000)
        }
        val sessions = HarnessSessions.read(workspace, home, now, processes())
        val claude = sessions.first { it.id == "c8" }
        assertEquals(listOf(HarnessCheck("Read the pane", PlanState.Done, listOf("modules/engine/Pane.kt")), HarnessCheck("Rewrite it", PlanState.Active, listOf("modules/engine/Rail.kt"))), claude.checklist)
        assertEquals(Instant.parse("2026-10-02T06:02:00Z").toEpochMilli(), claude.checklistAt)
        assertEquals(listOf(HarnessCheck("Map the gateway", PlanState.Active, listOf("targets/gateway/Gateway.kt")), HarnessCheck("Wire it", PlanState.Pending)), sessions.first { it.id == "x2" }.checklist)
        assertEquals(emptyList(), sessions.first { it.id == "x1" }.checklist)
    }

    @Test fun gitWorktreesParsesPorcelainAndClaudeRollsUpSidechainSubagents() {
        val parsed = GitWorktrees.parsePorcelain(
            """
            worktree /tmp/repo-main
            HEAD 1111111111111111111111111111111111111111
            branch refs/heads/main

            worktree /tmp/repo-feature
            HEAD 2222222222222222222222222222222222222222
            branch refs/heads/feat/blueprint

            worktree /tmp/repo-detached
            HEAD 3333333333333333333333333333333333333333
            detached
            """.trimIndent(),
        )
        assertEquals(listOf("main", "feat/blueprint", "detached"), parsed.map { it.branch })

        val ws = workspace.path
        claude("-in-workspace", "c-sidechain", ws, now - 5_000,
            """{"type":"user","cwd":"$ws","sessionId":"c-sidechain","timestamp":"2026-10-02T06:10:00Z","message":{"role":"user","content":"Audit the DAG"}}""",
            """{"type":"assistant","sessionId":"c-sidechain","timestamp":"2026-10-02T06:10:05Z","message":{"id":"m1","content":[{"type":"tool_use","id":"call-sub-1","name":"Agent","input":{"description":"Inspect wires","subagent_type":"Explore"}}]}}""",
            """{"type":"assistant","sessionId":"c-sidechain","isSidechain":true,"agentId":"agent-sub-1","parentToolUseID":"call-sub-1","timestamp":"2026-10-02T06:10:10Z","message":{"id":"m2","model":"claude-sonnet-5-5","usage":{"input_tokens":1200,"output_tokens":300},"content":[{"type":"tool_use","id":"sub-read","name":"Read","input":{"file_path":"$ws/PlanCanvas.kt"}}]}}""",
            """{"type":"user","sessionId":"c-sidechain","timestamp":"2026-10-02T06:10:20Z","toolUseResult":{"agentId":"agent-sub-1","status":"completed"},"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"call-sub-1","content":"Done"}]}}""")
        val session = HarnessSessions.read(workspace, home, now, processes()).first { it.id == "c-sidechain" }
        assertEquals(1, session.subagents.size)
        assertEquals("call-sub-1", session.subagents.single().id)
        assertTrue(session.subagents.single().title.contains("agent-sub-1"))
        assertTrue((session.subagents.single().tokens ?: 0L) >= 1500L)
    }

    @Test fun multiRootGeminiScansShareSingleLightweightCacheWithoutThrashing() {
        val rootsRoot = Files.createTempDirectory("multi-root-cache").toFile().canonicalFile
        val multiHome = Files.createTempDirectory("multi-home-cache").toFile().canonicalFile
        try {
            val workspaces = (0 until 5).map { idx ->
                rootsRoot.resolve("ws-$idx").apply { mkdirs() }
            }
            val transcriptFiles = (0 until 200).map { idx ->
                val targetWs = workspaces[idx % workspaces.size]
                val file = multiHome.resolve(".gemini/antigravity-cli/brain/multi-scan-$idx/.system_generated/logs/transcript.jsonl")
                    .apply { parentFile.mkdirs() }
                file.writeText(
                    """{"step_index":0,"type":"USER_INPUT","content":"Task $idx"}""" + "\n" +
                        """{"step_index":1,"type":"PLANNER_RESPONSE","content":"Done $idx","tool_calls":[{"name":"edit_file","args":{"Path":"${targetWs.path}/File$idx.kt","Target":"a","Replacement":"b"}}]}""" + "\n" +
                        """{"step_index":2,"type":"GENERIC","content":"ok"}""" + "\n",
                )
                file.setLastModified(now - 5_000)
                file
            }
            val beforeCacheSize = HarnessSessions.parsedCacheSizeForTest()
            for (ws in workspaces) {
                val found = HarnessSessions.read(ws, multiHome, now, processes()).filter { it.runtime == RuntimeKind.Gemini }
                assertEquals(40, found.size, "Expected 40 Gemini sessions for ${ws.name}")
                assertTrue(found.all { it.files.singleOrNull()?.startsWith("File") == true }, "Expected relative file paths")
            }
            val afterFirstPass = HarnessSessions.parsedCacheSizeForTest()
            assertTrue(
                afterFirstPass >= beforeCacheSize + 200,
                "Expected parsedFiles to retain multi-root scans without clearing (before=$beforeCacheSize, after=$afterFirstPass)",
            )
            // Every transcript file must share exactly ONE WorkLogs scan key (root=null), never 5 workspace-keyed scans.
            for (file in transcriptFiles) {
                val keys = dev.shibasis.reaktor.conductor.worklog.WorkLogs.geminiScanKeysForTest(file)
                assertEquals(1, keys.size, "Expected single shared root=null scan for ${file.name}, got $keys")
            }
            // Second pass across all workspaces must hit caches without shrinking parsedFiles.
            for (ws in workspaces) {
                val found = HarnessSessions.read(ws, multiHome, now, processes()).filter { it.runtime == RuntimeKind.Gemini }
                assertEquals(40, found.size)
            }
            assertEquals(afterFirstPass, HarnessSessions.parsedCacheSizeForTest())
        } finally {
            multiHome.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
            rootsRoot.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private fun processes(alive: Set<Long> = emptySet(), open: Set<String> = emptySet()) = object : HarnessProcesses {
        override fun alive(pid: Long) = pid in alive
        override fun openTranscripts() = open
    }

    private fun registry(pid: Long, session: String, cwd: String, status: String, name: String, entrypoint: String) {
        File(home, ".claude/sessions/$pid.json").apply { parentFile.mkdirs() }.writeText(
            """{"pid":$pid,"sessionId":"$session","cwd":"$cwd","startedAt":"${now - 3_600_000}","version":"2.1.295","kind":"interactive","entrypoint":"$entrypoint","name":"$name","status":"$status","statusUpdatedAt":"${now - 5_000}"}""")
    }

    private fun claude(project: String, id: String, cwd: String, modified: Long, vararg lines: String) {
        File(home, ".claude/projects/$project/$id.jsonl").apply { parentFile.mkdirs() }.apply {
            writeText(lines.joinToString("\n", postfix = "\n"))
            setLastModified(modified)
        }
    }
}
