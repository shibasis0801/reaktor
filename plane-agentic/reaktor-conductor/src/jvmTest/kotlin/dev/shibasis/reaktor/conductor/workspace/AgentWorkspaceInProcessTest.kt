package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceOperations
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.serve
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.emptyObjectSchema
import dev.shibasis.reaktor.service.contract.CallAttributes
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.over
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.operation.OperationGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AgentWorkspaceInProcessTest {
    @Test fun aConnectionToAnOwnerInThisProcessCallsItInMemoryWithoutAnHttpClient() = runBlocking {
        val root = Files.createTempDirectory("in-process-owner").toRealPath()
        val probe = McpTool("probe", "Answers in process", emptyObjectSchema(), true, true,
            executeSuspending = { buildJsonObject { put("served", true) } }) { error("Suspending only") }
        try {
            val before = httpClients()
            AgentWorkspaceConnection.open(root.toFile(), root.resolve("state"), runtimes = emptyMap(), discover = { ProviderCapability(it) },
                extraTools = { listOf(probe) }).use {
                AgentWorkspaceConnection.open(root.toFile(), root.resolve("state"), allowStart = false).use { client ->
                    assertEquals(buildJsonObject { put("served", true) }, client.call("probe"))
                    assertEquals(before, httpClients())
                }
            }
        } finally { root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir"))) }
    }

    private fun httpClients() = Thread.getAllStackTraces().keys.count { it.name.startsWith("HttpClient-") && it.name.endsWith("-SelectorManager") }

    @Test
    fun aCallerDeadlineCancelsItsWait() = runTest {
        val response = withTimeoutOrNull(10) {
            AgentWorkspaceConnection.within(Duration.ofSeconds(1), "/operations") {
                delay(100)
                JsonPrimitive(true)
            }
        }
        assertNull(response)
    }

    @Test fun aCallerThatStopsWaitingGetsAnOrdinaryFailureAndTheOwnersWorkCarriesOn() = runBlocking {
        val root = Files.createTempDirectory("in-process-root").toRealPath()
        val directory = Files.createTempDirectory("in-process-state").toRealPath()
        val finished = CompletableDeferred<Unit>()
        val slow = McpTool("slow", "Outlives its caller's patience", emptyObjectSchema(), true, true,
            executeSuspending = { delay(300); finished.complete(Unit); buildJsonObject { put("done", true) } }) { error("Suspending only") }
        try {
            AgentWorkspace(root.toFile(), directory, emptyMap(), discover = { ProviderCapability(it) }).use { workspace ->
                AgentWorkspaceOperations(workspace, listOf(slow)).use { operations ->
                    val answer = operations.receive("/operations", buildJsonObject {
                        put("version", 1); put("workspaceRoot", root.toString()); put("operation", "slow"); put("arguments", buildJsonObject {})
                    }.toString())
                    assertFailsWith<TimeoutException> { AgentWorkspaceConnection.within(Duration.ofMillis(50), "/operations") { answer.await() } }
                    withTimeout(5_000) { finished.await() }
                    assertEquals(JsonPrimitive(false), withTimeout(5_000) { answer.await() }?.jsonObject?.get("isError"))
                }
            }
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private open class EchoContract : Service("reaktor.test.echo") {
        open val echo by call<String, String>(effect = Effect.ReadOnly)
    }

    @Test fun contractLinkRoutesInProcessThroughLocalOwnersWithoutHttp() = runBlocking {
        val root = Files.createTempDirectory("in-process-contract").toRealPath()
        val koin = koinApplication {}
        val ownerGraph = Graph(dependencyAdapter = KoinDependencyAdapter(koin), label = "in-process-contract-test")
        ownerGraph.serve(object : EchoContract() {
            override val echo = super.echo.handle { input -> "echo:$input" }
        })
        try {
            val before = httpClients()
            AgentWorkspaceConnection.open(
                root.toFile(),
                root.resolve("state"),
                runtimes = emptyMap(),
                discover = { ProviderCapability(it) },
                graphOwner = { ownerGraph },
            ).use {
                AgentWorkspaceConnection.open(root.toFile(), root.resolve("state"), allowStart = false).use { client ->
                    val link = client.contractLink()
                    assertEquals("local", link.transport)
                    val remote = EchoContract() over link
                    val reply = withContext(CallAttributes(mapOf(OperationGate.CallerAttribute to CallCaller("fixture")))) {
                        remote.echo("ping")
                    }
                    assertEquals("echo:ping", reply)
                    assertFailsWith<Rejected> { remote.echo("missing-caller") }
                    assertEquals(before, httpClients())
                    assertFails { client.get("0".repeat(64)) }
                    assertEquals(0, client.activeRunTransferCount)
                }
            }
        } finally {
            ownerGraph.close()
            koin.close()
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
