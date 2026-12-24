package dev.shibasis.reaktor.conductor.cli

import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceFolder
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import kotlin.test.*

class NativeSessionsTest {
    @Test
    fun duplicateAddressesRemainDistinctAcrossRootsAndAliasesCollapse() = fixture { home ->
        val one = home.resolve("one").apply { mkdirs() }
        val two = home.resolve("two").apply { mkdirs() }
        val alias = Files.createSymbolicLink(home.resolve("alias").toPath(), one.toPath()).toFile()
        val session = NativeSession("codex:same", "codex", "One", one.path, "idle", "2026-01-01T00:00:00Z")
        val entries = NativeSessions.distinguish(listOf(
            session, session.copy(folder = alias.path), session.copy(folder = two.path),
            session.copy(address = "claude:same", app = "claude"),
        ))
        assertEquals(3, entries.size)
        assertEquals(setOf(one.path, two.path), entries.filter { it.duplicateAddress }.map { it.folder }.toSet())
        assertFalse(entries.single { it.app == "claude" }.duplicateAddress)
        assertFailsWith<IllegalArgumentException> {
            AgentWorkspaceFolder.resolve(alias.path, listOf(home, one))
        }
        two.resolve(".git").writeText("worktree")
        assertFailsWith<IllegalArgumentException> { AgentWorkspaceFolder.resolve(two.path, listOf(home)) }
    }

    @Test
    fun duplicateTranscriptsCannotBeResolvedByRecency() = fixture { home ->
        sample(home, ".claude/projects/first/shared.jsonl", "{}")
        sample(home, ".claude/projects/second/shared.jsonl", "{}")
        val sessions = NativeSessions(home)
        assertFailsWith<IllegalArgumentException> { sessions.claudeKnown("shared") }
        assertFailsWith<IllegalArgumentException> {
            sessions.replies(NativeAddress(SessionApp.Claude, "shared"), 1, null)
        }
    }

    @Test fun listsAllThreeAppsAndFiltersFolderAppAndTime() = runBlocking {
        fixture { home ->
            val root = home.resolve("workspace")
            val claude = sample(home, ".claude/projects/sample/claude-id.jsonl",
                """{"type":"user","cwd":"${root.path}","message":{"content":"Initial title"}}""",
                """{"type":"assistant","relocatedCwd":"${root.resolve("child").path}","message":{"model":"fixture-claude","content":[]}}""",
                """{"type":"custom-title","customTitle":"Claude title"}""")
            assertTrue(claude.exists())
            sample(home, ".claude/projects/sample/older.jsonl", """{"type":"custom-title","customTitle":"Old"}""")
                .setLastModified(now - 48 * 3_600_000L)
            val inbox = home.resolve("inbox").apply { mkdirs() }
            inbox.resolve("claude-claude-id.waiter").createNewFile()
            val codex = sample(home, ".codex/rollout.jsonl",
                """{"type":"turn_context","payload":{"model":"fixture-codex","cwd":"${root.path}"}}""",
                """{"type":"event_msg","payload":{"type":"task_started"}}""")
            database(home, codex)
            sample(home, ".gemini/antigravity/daemon/hub_fixture.json", buildJsonObject {
                put("pid", 12); put("httpPort", 4040); put("csrfToken", java.util.UUID.randomUUID().toString())
            }.toString())
            val agy = AntigravityApp(home, alive = { it == 12L }, transport = { _, method, args ->
                when (method) {
                    "GetAllCascadeTrajectories" -> buildJsonObject {
                        putJsonObject("trajectorySummaries") {
                            putJsonObject("gemini-id") {
                                put("summary", "Gemini title")
                                put("lastModifiedTime", Instant.ofEpochMilli(now).toString())
                                put("status", "CASCADE_RUN_STATUS_WAITING")
                                put("workspaceUri", home.resolve("research").toURI().toString())
                            }
                        }
                    }
                    "GetConversationMetadata" -> {
                        assertEquals("gemini-id", args.getValue("conversationId").jsonPrimitive.content)
                        Json.parseToJsonElement("""{"metadata":{"staticConfig":{"cascadeConfig":{"plannerConfig":{"planModel":"fixture-gemini"}}}}}""").jsonObject
                    }
                    else -> error("Unexpected fake request: $method")
                }
            })
            val sessions = NativeSessions(home, agy, processes(setOf(codex.path)), inbox) { now }
            val byApp = sessions.list(null, null, 24).associateBy(NativeSession::app)
            assertEquals(setOf("claude", "codex", "agy"), byApp.keys)
            assertEquals("Claude title", byApp.getValue("claude").title)
            assertEquals("listening", byApp.getValue("claude").state)
            assertEquals(root.resolve("child").path, byApp.getValue("claude").folder)
            assertEquals("fixture-claude", byApp.getValue("claude").model)
            assertEquals("Codex title", byApp.getValue("codex").title)
            assertEquals("working", byApp.getValue("codex").state)
            assertEquals("fixture-codex", byApp.getValue("codex").model)
            assertEquals("Gemini title", byApp.getValue("agy").title)
            assertEquals("waiting", byApp.getValue("agy").state)
            assertEquals("fixture-gemini", byApp.getValue("agy").model)
            assertEquals(listOf("claude:claude-id"), sessions.list(SessionApp.Claude, root, 24).map(NativeSession::address))
            assertTrue(sessions.list(SessionApp.Antigravity, root, 24).isEmpty())
        }
    }

    @Test fun recentMidTurnCodexUsesItsFallbackRolloutWithoutAnOpenFileHandle() = runBlocking {
        fixture { home ->
            val date = java.time.LocalDate.ofInstant(Instant.ofEpochMilli(now), java.time.ZoneId.systemDefault())
            val day = date.format(java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd"))
            val large = "x".repeat(900_000)
            val file = sample(home, ".codex/sessions/$day/rollout-${date}T00-00-00-codex-id.jsonl",
                """{"type":"session_meta","payload":{"id":"codex-id"}}""",
                """{"type":"event_msg","payload":{"type":"task_started","turn_id":"active-turn"}}""",
                """{"type":"response_item","payload":{"type":"function_call_output","output":"$large"}}""")
            database(home, null)
            val sessions = NativeSessions(home, processes = processes(emptySet()), now = { now })
            val active = sessions.list(SessionApp.Codex, null, 1).single()
            assertEquals("Codex title", active.title)
            assertEquals("working", active.state)
            file.appendText("""{"type":"event_msg","payload":{"type":"task_complete","turn_id":"active-turn"}}""" + "\n")
            file.setLastModified(now)
            assertEquals("idle", sessions.list(SessionApp.Codex, null, 1).single().state)
        }
    }

    @Test fun usesReadOnlyImmutableSqliteWhenOrdinaryReadsFail() {
        fixture { home ->
            val rollout = sample(home, ".codex/rollout.jsonl", "{}")
            database(home, rollout)
            val urls = mutableListOf<String>()
            val store = CodexThreads(home) { url ->
                urls.add(url)
                if ("immutable=1" !in url) throw SQLException("Fixture sidecars unavailable")
                DriverManager.getConnection(url)
            }
            assertEquals(rollout, store.thread("codex-id")?.file)
            assertEquals(2, urls.size)
            assertTrue(urls.all { "mode=ro" in it })
            assertTrue("immutable=1" in urls.last())
        }
    }

    @Test fun returnsOnlyRecentAssistantTextsFromTranscriptTails() {
        fixture { home ->
            sample(home, ".claude/projects/sample/claude-id.jsonl",
                """{"type":"assistant","timestamp":"2026-01-01T00:00:00Z","message":{"content":[{"type":"text","text":"Earlier"}]}}""",
                """{"type":"assistant","isSidechain":true,"timestamp":"2026-01-01T00:00:02Z","message":{"content":[{"type":"text","text":"Sidechain"}]}}""",
                """{"type":"assistant","timestamp":"2026-01-01T00:00:03Z","message":{"content":[{"type":"tool_use","name":"Read"},{"type":"text","text":"Claude reply"}]}}""")
            val codex = sample(home, ".codex/rollout.jsonl",
                """{"type":"event_msg","timestamp":"2026-01-01T00:00:01Z","payload":{"type":"user_message","message":"Question"}}""",
                """{"type":"event_msg","timestamp":"2026-01-01T00:00:02Z","payload":{"type":"agent_message","message":"Codex reply"}}""")
            database(home, codex)
            sample(home, ".gemini/antigravity/brain/agy-id/.system_generated/logs/transcript.jsonl",
                """{"type":"USER_INPUT","created_at":"2026-01-01T00:00:01Z","content":"Question"}""",
                """{"type":"PLANNER_RESPONSE","created_at":"2026-01-01T00:00:02Z","content":"Gemini reply"}""")
            val sessions = NativeSessions(home, processes = processes(emptySet()))
            for ((address, reply) in mapOf("claude:claude-id" to "Claude reply", "codex:codex-id" to "Codex reply", "agy:agy-id" to "Gemini reply")) {
                val native = requireNotNull(NativeAddress.parse(address))
                val last = sessions.replies(native, 1, null)
                assertEquals(listOf(reply), last.replies.map(NativeReply::text))
                assertEquals(listOf(reply), sessions.replies(native, 5, "2026-01-01T00:00:02Z").replies.map(NativeReply::text))
                assertFalse(last.partial)
            }
        }
    }

    @Test fun folderChecksRejectTraversalAndSymlinkEscapesEvenToAnotherKnownRoot() {
        fixture { home ->
            val root = home.resolve("workspace").apply { mkdirs() }
            val nested = root.resolve("nested").apply { mkdirs() }
            val child = nested.resolve("child").apply { mkdirs() }
            val other = home.resolve("another").apply { mkdirs() }
            val outside = home.resolve("outside").apply { mkdirs() }
            val link = Files.createSymbolicLink(nested.resolve("escape").toPath(), other.toPath())
            val roots = listOf(root, nested, other)
            assertEquals(AgentWorkspaceFolder(nested, child), AgentWorkspaceFolder.resolve(child.path, roots))
            assertEquals(AgentWorkspaceFolder(other, other), AgentWorkspaceFolder.resolve(other.path, roots))
            assertFails { AgentWorkspaceFolder.resolve(outside.path, roots) }
            assertFails { AgentWorkspaceFolder.resolve("${child.path}/..", roots) }
            assertFails { AgentWorkspaceFolder.resolve(link.toString(), roots) }
            assertFails { AgentWorkspaceFolder.resolve("workspace", roots) }
        }
    }

    @Test fun antigravityResolvesNestedWorkspacesOver36SummariesCliTranscriptsAndRefusesHomeFallback() = runBlocking {
        fixture { home ->
            val targetRoot = home.resolve("project-dev").apply { mkdirs() }
            val otherRoot = home.resolve("other-proj").apply { mkdirs() }
            sample(home, ".gemini/antigravity/daemon/hub_fixture.json", buildJsonObject {
                put("pid", 55); put("httpPort", 4041); put("csrfToken", "csrf-token")
            }.toString())
            // CLI-only conversation under ~/.gemini/antigravity-cli/brain/<id>/...
            sample(
                home,
                ".gemini/antigravity-cli/brain/cli-review-id/.system_generated/logs/transcript.jsonl",
                """{"type":"USER_INPUT","created_at":"2026-01-02T11:55:00Z","content":"Command Working Directory: ${targetRoot.path}\n<USER_REQUEST>Review Hangar</USER_REQUEST>"}""",
                """{"type":"PLANNER_RESPONSE","created_at":"2026-01-02T11:58:00Z","content":"CLI review reply"}""",
            )
            val agy = AntigravityApp(home, alive = { it == 55L }, transport = { _, method, args ->
                when (method) {
                    "ListProjects" -> buildJsonObject { putJsonArray("projectIds") { add("proj-dev") } }
                    "ReadProject" -> buildJsonObject {
                        putJsonObject("project") {
                            putJsonObject("projectResources") {
                                putJsonArray("resources") {
                                    addJsonObject { put("folderUri", targetRoot.toURI().toString()) }
                                }
                            }
                        }
                    }
                    "GetAllCascadeTrajectories" -> buildJsonObject {
                        putJsonObject("trajectorySummaries") {
                            // 36 trajectories: first 12 in otherRoot, #13..#36 in targetRoot via nested workspaces[] or projectId
                            for (i in 1..36) {
                                val ts = Instant.ofEpochMilli(now - i * 1_000L).toString()
                                putJsonObject("conv-$i") {
                                    put("summary", "Conversation $i")
                                    put("lastModifiedTime", ts)
                                    put("status", "CASCADE_RUN_STATUS_IDLE")
                                    if (i <= 12) {
                                        putJsonArray("workspaces") {
                                            addJsonObject { put("workspaceFolderAbsoluteUri", otherRoot.toURI().toString()) }
                                        }
                                    } else if (i <= 24) {
                                        putJsonArray("workspaces") {
                                            addJsonObject { put("workspaceFolderAbsoluteUri", targetRoot.toURI().toString()) }
                                        }
                                    } else {
                                        put("projectId", "proj-dev")
                                    }
                                }
                            }
                            // Multi-root ambiguous session must stay isolated (folder = null)
                            putJsonObject("conv-multi") {
                                put("summary", "Ambiguous multi-root")
                                put("lastModifiedTime", Instant.ofEpochMilli(now).toString())
                                putJsonArray("workspaces") {
                                    addJsonObject { put("workspaceFolderAbsoluteUri", targetRoot.toURI().toString()) }
                                    addJsonObject { put("workspaceFolderAbsoluteUri", otherRoot.toURI().toString()) }
                                }
                            }
                        }
                    }
                    "GetConversationMetadata" -> {
                        val cid = args.getValue("conversationId").jsonPrimitive.content
                        if (cid == "missing-folder") {
                            buildJsonObject { putJsonObject("metadata") { put("title", "No folder") } }
                        } else {
                            buildJsonObject {
                                putJsonObject("metadata") {
                                    putJsonObject("staticConfig") {
                                        putJsonObject("cascadeConfig") {
                                            putJsonObject("plannerConfig") { put("planModel", "neon-xhigh") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> error("Unexpected method $method")
                }
            })
            val sessions = NativeSessions(home, agy, processes(emptySet())) { now }
            val inTarget = sessions.list(SessionApp.Antigravity, targetRoot, 24)
            // Must discover all 24 desktop sessions (#13..#36, well past the old 8-row cutoff!) PLUS cli-review-id,
            // and MUST NOT include conv-multi or #1..#12.
            val addresses = inTarget.map(NativeSession::address).toSet()
            assertEquals(25, addresses.size, "Expected 24 desktop + 1 CLI session; got ${addresses.size}")
            assertTrue("agy:conv-13" in addresses)
            assertTrue("agy:conv-36" in addresses)
            assertTrue("agy:cli-review-id" in addresses)
            assertFalse("agy:conv-1" in addresses)
            assertFalse("agy:conv-multi" in addresses)

            // agent.transcript / replies must read CLI-only transcript cleanly.
            val cliReplies = sessions.replies(NativeAddress(SessionApp.Antigravity, "cli-review-id"), 5, null)
            assertEquals(listOf("CLI review reply"), cliReplies.replies.map(NativeReply::text))

            // AntigravityApp.send must refuse home-directory fallback when no project folder resolves.
            val hub = requireNotNull(agy.hub())
            val err = assertFailsWith<IllegalStateException> { agy.send(hub, "missing-folder", "hello") }
            assertContains(err.message.orEmpty(), "refusing home-directory fallback")
        }
    }

    @Test fun claudeWaiterValidatesPidStartTimeAndOwnerAndRespectsBusyState() = runBlocking {
        fixture { home ->
            val root = home.resolve("workspace").apply { mkdirs() }
            sample(home, ".claude/projects/sample/dead-pid.jsonl", """{"type":"user","cwd":"${root.path}","message":{"content":"Dead"}}""")
            sample(home, ".claude/projects/sample/reused-pid.jsonl", """{"type":"user","cwd":"${root.path}","message":{"content":"Reused"}}""")
            sample(home, ".claude/projects/sample/live-waiter.jsonl", """{"type":"user","cwd":"${root.path}","message":{"content":"Live"}}""")
            sample(home, ".claude/projects/sample/busy-session.jsonl", """{"type":"user","cwd":"${root.path}","message":{"content":"Busy"}}""")
            sample(home, ".claude/sessions/9001.json", """{"pid":9001,"sessionId":"busy-session","cwd":"${root.path}","status":"needs_permission"}""")
            val inbox = home.resolve("inbox").apply { mkdirs() }
            inbox.resolve("claude-dead-pid.waiter").writeText("""{"pid":7777,"sessionId":"dead-pid","startedAt":1000}""")
            inbox.resolve("claude-reused-pid.waiter").writeText("""{"pid":8888,"sessionId":"reused-pid","startedAt":1000}""")
            inbox.resolve("claude-live-waiter.waiter").writeText("""{"pid":9999,"sessionId":"live-waiter","startedAt":50000,"updatedAt":${now - 1000}}""")
            inbox.resolve("claude-busy-session.waiter").writeText("""{"pid":9001,"sessionId":"busy-session","startedAt":50000,"updatedAt":${now - 1000}}""")
            val proc = object : HarnessProcesses {
                override fun alive(pid: Long) = pid in setOf(8888L, 9001L, 9999L)
                override fun openTranscripts(): Set<String> = emptySet()
                override fun startTimeMillis(pid: Long): Long? = when (pid) {
                    8888L -> 999_999L // PID reused with mismatched start time!
                    9001L, 9999L -> 50_000L
                    else -> null
                }
            }
            val sessions = NativeSessions(home, processes = proc, inbox = inbox) { now }
            val byAddr = sessions.list(SessionApp.Claude, root, 24).associateBy { it.address }
            assertEquals("idle", byAddr.getValue("claude:dead-pid").state)
            assertEquals("idle", byAddr.getValue("claude:reused-pid").state)
            assertEquals("listening", byAddr.getValue("claude:live-waiter").state)
            assertEquals("waiting", byAddr.getValue("claude:busy-session").state)
            assertTrue(HarnessSessions.pruneStaleClaudeWaiter(inbox, "dead-pid", proc, now))
            assertFalse(inbox.resolve("claude-dead-pid.waiter").exists())
            assertFalse(HarnessSessions.pruneStaleClaudeWaiter(inbox, "live-waiter", proc, now))
            assertTrue(inbox.resolve("claude-live-waiter.waiter").exists())
        }
    }

    @Test fun codexRecoversModelDefaultFromSqliteWhenRolloutLacksTurnContext() = runBlocking {
        fixture { home ->
            val root = home.resolve("workspace").apply { mkdirs() }
            val rollout = sample(home, ".codex/rollout-no-ctx.jsonl",
                """{"type":"session_meta","payload":{"id":"codex-default","cwd":"${root.path}"}}""")
            DriverManager.getConnection("jdbc:sqlite:${home.resolve(".codex/state_5.sqlite").path}").use { conn ->
                conn.createStatement().use {
                    it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, title TEXT, cwd TEXT, updated_at INTEGER, rollout_path TEXT, archived INTEGER, model TEXT, reasoning_effort TEXT)")
                }
                conn.prepareStatement("INSERT INTO threads VALUES (?, ?, ?, ?, ?, 0, ?, ?)").use {
                    it.setString(1, "codex-default")
                    it.setString(2, "Default Model Thread")
                    it.setString(3, root.path)
                    it.setLong(4, now / 1000)
                    it.setString(5, rollout.path)
                    it.setString(6, "gpt-5.4")
                    it.setString(7, "high")
                    it.executeUpdate()
                }
            }
            val sessions = NativeSessions(home, processes = processes(emptySet())) { now }
            val found = sessions.list(SessionApp.Codex, root, 24).single()
            assertEquals("gpt-5.4", found.model)
        }
    }

    @Test fun codexInProgressTurnAndQueueDepthReadTruthfullyFromSqlite() = runBlocking {
        fixture { home ->
            val root = home.resolve("workspace").apply { mkdirs() }
            val rollout = sample(home, ".codex/rollout-huge.jsonl", """{"type":"event_msg","payload":{"type":"token_count"}}""")
            database(home, rollout)
            DriverManager.getConnection("jdbc:sqlite:${home.resolve(".codex/thread_history_1.sqlite").path}").use { c ->
                c.createStatement().use {
                    it.executeUpdate("CREATE TABLE thread_turns (thread_id TEXT, status TEXT)")
                    it.executeUpdate("INSERT INTO thread_turns VALUES ('codex-id', 'inProgress')")
                }
            }
            DriverManager.getConnection("jdbc:sqlite:${home.resolve(".codex/queue_1.sqlite").path}").use { c ->
                c.createStatement().use {
                    it.executeUpdate("CREATE TABLE queued_items (id TEXT PRIMARY KEY, thread_id TEXT)")
                    it.executeUpdate("INSERT INTO queued_items VALUES ('q1', 'codex-id'), ('q2', 'codex-id'), ('q3', 'codex-id')")
                }
            }
            val sessions = NativeSessions(home, processes = processes(setOf(rollout.path))) { now }
            val found = sessions.list(SessionApp.Codex, root, 24).single()
            assertEquals("working", found.state)
            assertEquals(3, found.queuedMessages)
            val status = sessions.codexStatus("codex-id")
            assertTrue(status.busy)
            assertEquals(3, status.queueDepth)
        }
    }

    private fun processes(open: Set<String>) = object : HarnessProcesses {
        override fun alive(pid: Long) = false
        override fun openTranscripts() = open
    }

    private fun sample(home: File, path: String, vararg records: String) = home.resolve(path).apply {
        parentFile.mkdirs()
        writeText(records.joinToString("\n", postfix = "\n"))
        setLastModified(now)
    }

    private fun database(home: File, rollout: File?) {
        DriverManager.getConnection("jdbc:sqlite:${home.resolve(".codex/state_5.sqlite").path}").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, title TEXT, cwd TEXT, updated_at INTEGER, rollout_path TEXT, archived INTEGER)")
            }
            connection.prepareStatement("INSERT INTO threads VALUES (?, ?, ?, ?, ?, 0)").use {
                it.setString(1, "codex-id")
                it.setString(2, "Codex title")
                it.setString(3, home.resolve("workspace").path)
                it.setLong(4, now / 1000)
                it.setString(5, rollout?.path)
                it.executeUpdate()
            }
        }
    }

    private inline fun fixture(body: (File) -> Unit) {
        val home = Files.createTempDirectory("native-sessions").toRealPath().toFile()
        try { body(home) } finally { home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir"))) }
    }

    private val now = Instant.parse("2026-01-02T12:00:00Z").toEpochMilli()
}
