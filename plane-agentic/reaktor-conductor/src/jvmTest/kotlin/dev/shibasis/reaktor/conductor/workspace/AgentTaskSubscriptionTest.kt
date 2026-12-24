package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.mcp.agentTasksWaitTool
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class AgentTaskSubscriptionTest {
    @Test fun fourTaskWaitsAllRemainPendingAndAnswerOnTheNextChange() = runBlocking {
        fixture { workspace, _ -> assertTaskWaits(workspace, 4) }
    }

    @Test fun theInProcessSubscriptionPushesTheInitialPageAndEachNewRevisionWithoutOutputBodies() = runBlocking {
        fixture { workspace, releases ->
            val pages = Channel<AgentTasksPage>(Channel.UNLIMITED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { workspace.taskChanges().collect { pages.send(it) } }
            try {
                val first = withTimeout(3000) { pages.receive() }
                assertTrue(first.runs.isEmpty())
                workspace.submit(AgentSubmission("task-push", RuntimeKind.Echo, "Push fixture"))
                var page = withTimeout(3000) { pages.receive() }
                assertTrue(page.revision > first.revision)
                assertEquals(1, page.runs.size)
                val previous = page.revision
                releases.send(Unit)
                withTimeout(3000) {
                    do { page = pages.receive() } while (page.revision <= previous || !page.runs.single().outputTruncated)
                }
                assertEquals("", page.runs.single().output)
                assertEquals("", page.runs.single().reasoning)
                assertTrue(page.runs.single().participants.values.all { it.output.isEmpty() && it.reasoning.isEmpty() })
                assertTrue(AgentWorkspaceJson.encodeToString(AgentTasksPage.serializer(), page).encodeToByteArray().size < 65536)
                releases.send(Unit)
                withTimeout(3000) {
                    do { page = pages.receive() } while (page.runs.single().status == AgentRunStatus.Running)
                }
                assertEquals(AgentRunStatus.Completed, page.runs.single().status)
            } finally { collector.cancelAndJoin(); pages.close() }
        }
    }

    @Test fun twentyTaskWaitsSuspendAndAllAnswerOnOneChange() = runBlocking {
        fixture { workspace, _ -> assertTaskWaits(workspace, 20) }
    }

    private suspend fun assertTaskWaits(workspace: AgentWorkspace, count: Int): Unit = coroutineScope {
        val tool = agentTasksWaitTool(workspace)
        val revision = workspace.tasksPage().revision
        val arguments = buildJsonObject { put("revision", revision); put("timeoutMillis", 5000) }
        val calls = List(count) {
            async(start = CoroutineStart.UNDISPATCHED) { tool.invoke(arguments).data.jsonObject }.also {
                assertFalse(it.isCompleted, "The tool must suspend on the caller until a revision changes")
            }
        }
        workspace.submit(AgentSubmission("task-wait", RuntimeKind.Echo, "Wait fixture"))
        withTimeout(3000) { calls.awaitAll() }.forEach {
            assertTrue(it.getValue("revision").jsonPrimitive.long > revision)
            assertEquals(1, it.getValue("runs").jsonArray.size)
        }
    }

    private suspend fun fixture(block: suspend (AgentWorkspace, Channel<Unit>) -> Unit) {
        val root = Files.createTempDirectory("task-subscription").toFile()
        val releases = Channel<Unit>(Channel.UNLIMITED)
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Echo
            override fun run(request: AgentRequest) = flow {
                emit(AgentEvent.Started(request.agent.id, null))
                releases.receive()
                emit(AgentEvent.Delta(request.agent.id, "Measured output"))
                releases.receive()
                emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "Measured output", true)))
            }
        }
        try {
            AgentWorkspace(root, root.toPath().resolve("state"), mapOf(RuntimeKind.Echo to runtime), background = false,
                discover = { ProviderCapability(it) }).use { block(it, releases) }
        } finally { releases.close(); root.deleteTreeSafely(within = root.parentFile) }
    }
}
