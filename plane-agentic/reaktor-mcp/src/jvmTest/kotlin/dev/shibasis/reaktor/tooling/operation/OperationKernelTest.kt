package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.exchange
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.mcp.Tool
import dev.shibasis.reaktor.mcp.ToolDefinition
import dev.shibasis.reaktor.mcp.ToolNode
import dev.shibasis.reaktor.mcp.ToolResult
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.CallLog
import dev.shibasis.reaktor.tooling.mcp.door.TestDoorApprovals
import dev.shibasis.reaktor.tooling.mcp.door.DoorPolicy
import dev.shibasis.reaktor.tooling.mcp.door.SeatPolicy
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.koin.dsl.koinApplication
import java.nio.file.Files
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

@Serializable @JvmInline value class NodeRef(val value: String)

@Serializable enum class Detail { Summary, Full }

@Serializable sealed interface Target {
    @Serializable @SerialName("node") data class Node(val ref: NodeRef) : Target
    @Serializable @SerialName("all") data object All : Target
}

@Serializable sealed interface Step {
    @Serializable @SerialName("leaf") data class Leaf(val text: String) : Step
    @Serializable @SerialName("group") data class Group(val steps: List<Step>) : Step
}

@Serializable data class Steps(val steps: List<Step>)

@Serializable
@Describe("Show one build node")
data class ShowRequest(
    @Subject @Describe("Declared build node id") val node: NodeRef,
    val detail: Detail = Detail.Summary,
    val tags: List<String> = emptyList(),
    val limits: Map<String, Int> = emptyMap(),
    val note: String?,
    val defaultNote: String? = null,
    val target: Target = Target.All,
)

@Serializable data class Shown(val node: String, val detail: Detail)

@Serializable data class Write(val path: String)

@OptIn(io.opentelemetry.kotlin.ExperimentalApi::class)
class OperationKernelTest {
    @Test
    fun schemaFollowsTheSerializer() {
        val schema = operation<ShowRequest, Shown>("build.show", "Show") { Shown(it.node.value, it.detail) }.describe("build")
        val properties = schema.input.getValue("properties").jsonObject
        assertEquals("node", schema.subject)
        assertEquals("Show one build node", schema.input.getValue("description").jsonPrimitive.content)
        assertEquals(JsonPrimitive("string"), properties.getValue("node").jsonObject["type"])
        assertEquals("Declared build node id", properties.getValue("node").jsonObject.getValue("description").jsonPrimitive.content)
        assertEquals(listOf("Summary", "Full"), properties.getValue("detail").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonPrimitive("array"), properties.getValue("tags").jsonObject["type"])
        assertEquals(JsonPrimitive("integer"), properties.getValue("limits").jsonObject.getValue("additionalProperties").jsonObject["type"])
        assertEquals(JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null"))), properties.getValue("note").jsonObject["type"])
        assertEquals(JsonArray(listOf(JsonPrimitive("string"), JsonPrimitive("null"))), properties.getValue("defaultNote").jsonObject["type"])
        assertEquals(listOf("node"), schema.input.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertNull(OperationJson.decodeFromString(ShowRequest.serializer(), """{"node":"fixture:check"}""").note)
        val variants = properties.getValue("target").jsonObject.getValue("oneOf").jsonArray.map { it.jsonObject }
        assertEquals(setOf("node", "all"), variants.map { it.getValue("properties").jsonObject.getValue("type").jsonObject.getValue("const").jsonPrimitive.content }.toSet())
        assertEquals(JsonPrimitive(false), schema.input["additionalProperties"])
    }

    @Test
    fun schemaOfARecursiveSealedTypeStopsAtItsFirstRepeat() {
        val output = assertNotNull(operation<ShowRequest, Steps>("build.steps", "Steps") { Steps(emptyList()) }.describe("build").output)
        val variants = output.getValue("properties").jsonObject.getValue("steps").jsonObject.getValue("items").jsonObject.getValue("oneOf").jsonArray.map { it.jsonObject }
        val group = variants.single { it.getValue("properties").jsonObject.getValue("type").jsonObject.getValue("const").jsonPrimitive.content == "group" }
        assertEquals(JsonPrimitive("object"), group.getValue("properties").jsonObject.getValue("steps").jsonObject.getValue("items").jsonObject["type"])
    }

    @Test
    fun everySurfaceGoesThroughOneGate() = kernel { kernel, approvals, written ->
        val read = kernel.invoke(Invocation(OperationId("build.show"), buildJsonObject { put("node", "bestbuds:app:check"); put("note", "x") }, CallCaller("cli")))
        assertEquals(JsonPrimitive("bestbuds:app:check"), assertIs<Outcome.Completed>(read).result.jsonObject["node"])

        val request = Invocation(OperationId("code.write"), buildJsonObject { put("path", "a.kt") }, CallCaller("claude"))
        val asked = assertIs<Outcome.ApprovalRequired>(kernel.invoke(request))
        assertEquals(SafetyClass.SourceWrite, asked.effect)
        assertTrue(written.isEmpty())
        approvals.decide(asked.approval, approve = true, by = "terminal")
        assertIs<Outcome.Completed>(kernel.invoke(request))
        assertEquals(listOf("a.kt"), written)
        assertIs<Outcome.ApprovalRequired>(kernel.invoke(request))

        val other = request.copy(arguments = buildJsonObject { put("path", "b.kt") })
        approvals.decide(assertIs<Outcome.ApprovalRequired>(kernel.invoke(other)).approval, approve = false, by = "terminal")
        assertEquals("terminal", assertIs<Outcome.Denied>(kernel.invoke(other)).by)
        assertEquals(listOf("a.kt"), written)
    }

    @Test
    fun servedContractsUseTheSameApprovalAndReceiptPath() = kernel(receipts = { events ->
        assertEquals(2, events.size)
        val started = assertIs<dev.shibasis.reaktor.tooling.RunEvent.Started>(events.first())
        assertTrue(started.run.artifacts.any { it.kind == "approval" })
        assertEquals(dev.shibasis.reaktor.tooling.RunStatus.Succeeded,
            assertIs<dev.shibasis.reaktor.tooling.RunEvent.Completed>(events.last()).run.status)
    }) { kernel, approvals, written ->
        open class CodeApi : Service("reaktor.code") {
            open val write by call<Write, String>(effect = Effect.SourceWrite, summary = "Write source")
        }
        val server = object : CodeApi() {
            override val write = super.write.handle { request ->
                assertNotNull((exchange().attributes[OperationGate.CallAttribute] as? OperationCall)?.approval)
                written += request.path
                request.path
            }
        }
        val served = Served(server).intercept(kernel.gate)
        val request = Write("contract.kt")
        val caller = mapOf(OperationGate.CallerAttribute to CallCaller("claude"))
        val missing = assertFailsWith<Rejected> { served.call(server.write, request) }
        assertIs<Outcome.Refused>(missing.problemAs<Outcome>())
        val asked = assertFailsWith<Rejected> { served.call(server.write, request, attributes = caller) }
        val problem = assertIs<Outcome.ApprovalRequired>(asked.problemAs<Outcome>())
        assertTrue(written.isEmpty())
        approvals.decide(problem.approval, approve = true, by = "Hangar")
        val keyed = caller + (OperationGate.RequestIdAttribute to "contract-1")
        assertEquals("contract.kt", served.call(server.write, request, attributes = keyed))
        assertEquals("contract.kt", served.call(server.write, request, attributes = keyed))
        assertEquals(listOf("contract.kt"), written)
        val deniedRequest = Write("denied.kt")
        val reused = assertIs<Outcome.Failed>(assertFailsWith<Rejected> {
            served.call(server.write, deniedRequest, attributes = keyed)
        }.problemAs<Outcome>())
        assertTrue("only to retry identical arguments" in reused.message)
        val pending = assertIs<Outcome.ApprovalRequired>(assertFailsWith<Rejected> {
            served.call(server.write, deniedRequest, attributes = caller)
        }.problemAs<Outcome>())
        approvals.decide(pending.approval, approve = false, by = "Hangar")
        assertIs<Outcome.Denied>(assertFailsWith<Rejected> {
            served.call(server.write, deniedRequest, attributes = caller)
        }.problemAs<Outcome>())
        assertEquals(listOf("contract.kt"), written)
    }

    @Test
    fun aContractClassifierCanOnlyRaiseItsDeclaredEffect() = kernel { kernel, _, _ ->
        val source = object : Service("reaktor.source") {
            val classify by call<JsonObject, JsonObject>(effect = Effect.SourceWrite)
        }
        val caller = mapOf(OperationGate.CallerAttribute to CallCaller("spawned", "review", "hangar:review"))
        val refused = assertFailsWith<Rejected> {
            Served(source).intercept(kernel.gate).call(source.classify, JsonObject(emptyMap()), attributes = caller)
        }
        assertEquals(SafetyClass.SourceWrite, assertIs<Outcome.ApprovalRequired>(refused.problemAs<Outcome>()).effect)
        val provider = object : Service("reaktor.provider") {
            val call by call<JsonObject, JsonObject>(effect = Effect.ReadOnly)
        }
        val raised = assertFailsWith<Rejected> {
            Served(provider).intercept(kernel.gate).call(provider.call, buildJsonObject { put("tool", "deploy") }, attributes = caller)
        }
        assertEquals(SafetyClass.ProductionReversibleWrite, assertIs<Outcome.ApprovalRequired>(raised.problemAs<Outcome>()).effect)
    }

    @Test
    fun invalidArgumentsFailBeforeAnyEffect() = kernel { kernel, _, _ ->
        val failed = kernel.invoke(Invocation(OperationId("build.show"), buildJsonObject { put("nodes", "x") }))
        assertTrue(assertIs<Outcome.Failed>(failed).message.startsWith("Invalid arguments for build.show"))
        val unknown = assertIs<Outcome.Failed>(kernel.invoke(Invocation(OperationId("build.missing"))))
        assertEquals(UnknownOperation.CODE, unknown.code)
        assertTrue(UnknownOperation.matches(unknown))
        val olderOwner = Outcome.Failed("Unknown operation run.page. operation.catalog lists them.")
        assertTrue(UnknownOperation.matches(olderOwner), "an owner from before the code is still recognised")
        assertTrue(!UnknownOperation.matches(failed), "invalid arguments are not an unknown operation")
    }

    @Test
    fun existingToolNodesJoinTheCatalogWithTheirOwnEffect() = kernel { kernel, approvals, _ ->
        val ids = kernel.catalog().associate { it.id.value to it.effect }
        assertEquals("Snapshot", kernel.describe(OperationId("graph.snapshot"))?.summary)
        assertEquals(SafetyClass.ReadOnly, ids["graph.snapshot"])
        assertEquals(SafetyClass.UnknownRemoteEffect, ids["tool.workspace"])
        assertEquals(SafetyClass.LocalArtifactWrite, ids["board.note"])
        val read = kernel.invoke(Invocation(OperationId("graph.snapshot")))
        assertEquals(JsonPrimitive("apps"), assertIs<Outcome.Completed>(read).result)
        val unbound = Invocation(OperationId("tool.workspace"))
        assertIs<Outcome.Refused>(kernel.invoke(unbound))
        val caller = CallCaller("codex")
        assertIs<Outcome.ApprovalRequired>(kernel.invoke(unbound.copy(caller = caller)))
        val note = Invocation(OperationId("board.note"), caller = caller)
        val waiting = assertIs<Outcome.ApprovalRequired>(kernel.invoke(note))
        assertEquals(SafetyClass.LocalArtifactWrite, waiting.effect)
        approvals.decide(waiting.approval, approve = true, by = "terminal")
        assertEquals(JsonPrimitive("noted"), assertIs<Outcome.Completed>(kernel.invoke(note)).result)
    }

    @Test
    fun aRetriedRequestReturnsTheOriginalOutcome() = kernel(receipts = { events ->
        assertEquals(2, events.size)
        val started = assertIs<dev.shibasis.reaktor.tooling.RunEvent.Started>(events.first())
        val completed = assertIs<dev.shibasis.reaktor.tooling.RunEvent.Completed>(events.last())
        assertEquals(started.runId, completed.runId)
        assertEquals(dev.shibasis.reaktor.tooling.RunStatus.Succeeded, completed.run.status)
        assertTrue(completed.run.artifacts.any { it.kind == "approval" })
        assertTrue("c.kt" !in events.toString())
    }, spans = { spans ->
        fun fields(span: JsonObject) = span.getValue("attributes").jsonArray.associate {
            it.jsonObject.getValue("key").jsonPrimitive.content to it.jsonObject.getValue("value").jsonObject.values.first().jsonPrimitive.content
        }
        assertEquals(3, spans.size)
        assertTrue(fields(spans.single { "reaktor.run.id" in fields(it) }).getValue("reaktor.run.id").startsWith("kernel-"))
        assertEquals(1, spans.count { fields(it)["reaktor.operation.replayed"] == "true" })
        assertTrue(spans.none { "c.kt" in it.toString() })
    }) { kernel, approvals, written ->
        val request = Invocation(OperationId("code.write"), buildJsonObject { put("path", "c.kt") }, CallCaller("cli"), requestId = "r-1")
        approvals.decide(assertIs<Outcome.ApprovalRequired>(kernel.invoke(request.copy(requestId = null))).approval, approve = true, by = "terminal")
        val first = kernel.invoke(request)
        assertEquals(first, kernel.invoke(request))
        assertEquals(listOf("c.kt"), written)
        assertNull(kernel.describe(OperationId("code.absent")))
    }

    @Test
    fun requestReplayBelongsToTheCallingRunRatherThanItsSharedSeat() = kernel(
        DoorPolicy(mapOf("*" to SeatPolicy(allow = SafetyClass.SourceWrite)))) { kernel, _, written ->
        fun request(run: String) = Invocation(OperationId("code.write"), buildJsonObject { put("path", "$run.kt") },
            CallCaller("spawned", run, "hangar:$run"), requestId = "request-1")
        val first = request("first")
        assertIs<Outcome.Completed>(kernel.invoke(first))
        assertIs<Outcome.Completed>(kernel.invoke(request("second")))
        assertEquals(kernel.invoke(first), kernel.invoke(first))
        assertEquals(listOf("first.kt", "second.kt"), written)
    }

    @Test
    fun effectClassificationReceivesTheAuthenticatedCallerBeforeAdmission() = kernel(spans = { spans ->
        fun fields(span: JsonObject) = span.getValue("attributes").jsonArray.associate {
            it.jsonObject.getValue("key").jsonPrimitive.content to it.jsonObject.getValue("value").jsonObject.values.first().jsonPrimitive.content
        }
        assertEquals(mapOf("completed" to ("ReadOnly" to "review"), "approval-required" to ("SourceWrite" to "writer"), "failed" to ("unknown" to null)),
            spans.associate { fields(it).let { values -> values.getValue("reaktor.operation.outcome") to (values["reaktor.operation.effect"] to values["reaktor.caller.run_id"]) } })
        assertEquals(3, spans.size)
        assertTrue(spans.all { fields(it)["reaktor.operation.seat"] == "spawned" })
        assertTrue(spans.all { fields(it).getValue("reaktor.duration_ns").toLong() > 0 })
        assertTrue(spans.none { "arguments" in fields(it) })
    }) { kernel, _, _ ->
        val read = Invocation(OperationId("source.classify"), buildJsonObject { put("tool", "read") }, CallCaller("spawned", "review", "hangar:review"))
        assertIs<Outcome.Completed>(kernel.invoke(read))
        val write = read.copy(caller = read.caller.copy(runId = "writer", principal = "hangar:writer"))
        assertEquals(SafetyClass.SourceWrite, assertIs<Outcome.ApprovalRequired>(kernel.invoke(write)).effect)
        assertEquals("Missing run identity", assertIs<Outcome.Failed>(kernel.invoke(read.copy(caller = CallCaller("spawned")))).message)
    }

    @Test
    fun discoveryIsItselfAnOperation() = kernel { kernel, _, _ ->
        val listed = assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("operation.catalog"), buildJsonObject { put("domain", "code") }))).result.jsonArray
        assertEquals(listOf("code.write"), listed.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        val described = assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("operation.describe"), buildJsonObject { put("operation", "build.show") }))).result.jsonObject
        assertEquals("node", described.getValue("subject").jsonPrimitive.content)
        assertEquals("build", described.getValue("provider").jsonPrimitive.content)
    }

    @Test
    fun theEffectCanDependOnTheArguments() = kernel { kernel, _, _ ->
        val read = Invocation(OperationId("provider.call"), buildJsonObject { put("tool", "list") }, CallCaller("codex"))
        assertEquals(JsonPrimitive("list"), assertIs<Outcome.Completed>(kernel.invoke(read)).result)
        val write = read.copy(arguments = buildJsonObject { put("tool", "deploy") })
        assertEquals(SafetyClass.ProductionReversibleWrite, assertIs<Outcome.ApprovalRequired>(kernel.invoke(write)).effect)
        assertEquals(SafetyClass.ReadOnly, kernel.catalog().single { it.id.value == "provider.call" }.effect)
    }

    @Test
    fun theSpentApprovalReachesTheOperation() = kernel { kernel, approvals, _ ->
        val request = Invocation(OperationId("source.sign"), buildJsonObject { put("path", "d.kt") }, CallCaller("claude"))
        val asked = assertIs<Outcome.ApprovalRequired>(kernel.invoke(request))
        approvals.decide(asked.approval, approve = true, by = "Hangar")
        assertEquals(JsonPrimitive("${asked.approval} Used Hangar"), assertIs<Outcome.Completed>(kernel.invoke(request)).result)
    }

    @Test
    fun accessShowsWhatEachSeatMayDo() = kernel(DoorPolicy(mapOf("codex" to SeatPolicy(allow = SafetyClass.SourceWrite), "gemini" to SeatPolicy(SafetyClass.ReadOnly, SafetyClass.ReadOnly)))) { kernel, approvals, _ ->
        val access = kernel.access(listOf("*", "codex", "gemini")).associateBy { it.id.value }
        assertEquals(mapOf("*" to Access.Allowed, "codex" to Access.Allowed, "gemini" to Access.Allowed), access.getValue("build.show").seats)
        assertEquals(
            mapOf("*" to Access.Refused, "codex" to Access.Allowed, "gemini" to Access.Refused),
            access.getValue("code.write").seats,
        )
        assertEquals(Access.Ask, access.getValue("tool.workspace").seats["codex"])
        assertEquals(kernel.catalog().map { it.id }, access.values.map { it.id })
        assertEquals(Access.Refused, access.getValue("ship.apply").seats["*"])
        val shipping = Invocation(
            OperationId("ship.apply"), buildJsonObject { put("path", "bundle") }, CallCaller("codex"), "ship-reviewed",
        )
        val waiting = assertIs<Outcome.ApprovalRequired>(kernel.invoke(shipping))
        assertEquals("ship fixture", approvals.pending().single().confirmationPhrase)
        assertFailsWith<IllegalArgumentException> { approvals.decide(waiting.approval, true, "terminal") }
        assertFailsWith<IllegalArgumentException> { approvals.decide(waiting.approval, true, "terminal", "wrong") }
        approvals.decide(waiting.approval, true, "terminal", "ship fixture")
        val shipped = assertIs<Outcome.Completed>(kernel.invoke(shipping))
        assertEquals(shipped, kernel.invoke(shipping))
        assertTrue(approvals.pending().isEmpty())
    }

    @Test
    fun aNodesOperationsCanChangeWhileItIsAttached() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        val offered = mutableListOf<Operation<*, *>>()
        val node = object : OperationNode(graph, "hangar") { override val operations: List<Operation<*, *>> get() = offered.toList() }
        graph.attach(node)
        val kernel = OperationKernel(graph, OperationAuthority())
        try {
            assertTrue(kernel.catalog().none { it.provider == "hangar" })
            offered += operation<Write, String>("hangar.read", "Read") { it.path }
            assertEquals(listOf("hangar.read"), kernel.catalog().filter { it.provider == "hangar" }.map { it.id.value })
            assertEquals(JsonPrimitive("e"), assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("hangar.read"), buildJsonObject { put("path", "e") }))).result)
            val started = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            var stopped = 0
            offered += operation<Write, String>("hangar.wait", "Wait") {
                assertEquals("operation-call", currentCoroutineContext()[CoroutineName]?.name)
                started.send(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { stopped++ }
            }
            val waiting = Invocation(OperationId("hangar.wait"), buildJsonObject { put("path", "e") })
            val caller = async(CoroutineName("operation-call")) { kernel.invoke(waiting) }
            started.receive()
            caller.cancelAndJoin()
            assertEquals(1, stopped)
            val owner = async(CoroutineName("operation-call")) { kernel.invoke(waiting) }
            started.receive()
            node.close()
            runCurrent()
            assertTrue(owner.isCancelled, "Closing the operation node must cancel its active invocation")
            assertEquals(2, stopped)
            assertTrue(kernel.catalog().none { it.provider == "hangar" })
        } finally { graph.close(); dependencies.close() }
    }

    @Test
    fun dataAnOperationReadsIsNotBlamedOnItsArguments() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        graph.attach(OperationNode(graph, "store", listOf(
            operation<Write, Shown>("store.read", "Reads a stored node") { OperationJson.decodeFromString(Shown.serializer(), "{}") },
        )))
        val kernel = OperationKernel(graph, OperationAuthority())
        try {
            val stored = assertIs<Outcome.Failed>(kernel.invoke(Invocation(OperationId("store.read"), buildJsonObject { put("path", "a") }))).message
            assertTrue(stored.startsWith("store.read read its arguments but could not decode other data it depends on: "), stored)
            assertTrue(stored.endsWith("newer or older than this store build"), stored)
            val invalid = assertIs<Outcome.Failed>(kernel.invoke(Invocation(OperationId("store.read"), buildJsonObject { put("file", "a") }))).message
            assertTrue(invalid.startsWith("Invalid arguments for store.read: "), invalid)
            assertTrue(invalid.endsWith("operation.describe {operation: store.read} shows what it takes"), invalid)
        } finally { graph.close(); dependencies.close() }
    }

    @Test
    fun theCatalogListsPreferredOperationsBeforeTheAliasesKeptForOlderCallers() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        graph.attach(OperationNode(graph, "code", listOf(
            operation<Write, String>("atlas.read", "Read") { it.path },
            operation<Write, String>("code.read", "Read, the old way") { it.path },
            operation<Write, String>("code.write", "Write") { it.path },
        )))
        val kernel = OperationKernel(graph, OperationAuthority(),
            preferred = mapOf(OperationId("code.read") to OperationId("atlas.read"), OperationId("code.write") to OperationId("change.apply")))
        try {
            assertEquals(listOf("atlas.read" to null, "code.write" to null, "operation.catalog" to null, "operation.describe" to null, "code.read" to "atlas.read"),
                kernel.catalog().map { it.id.value to it.prefer?.value })
            assertEquals(kernel.catalog().map { it.id }, kernel.access(listOf("*")).map { it.id })
        } finally { graph.close(); dependencies.close() }
    }

    @Test
    fun legacyToolsHonorDeclaredEffectsAndAgentShadowsMatchCanonicalOperations() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        graph.attach(OperationNode(graph, "plan", listOf(
            operation<Write, String>("plan.write", "Write plan", SafetyClass.SourceWrite) { it.path },
        )))
        graph.attach(ToolNode(graph, listOf(
            Tool(ToolDefinition("agent_plan_write", "Legacy plan write", readOnly = false)) { ToolResult(JsonPrimitive("ok")) },
            Tool(ToolDefinition("agent_submit", "Submit agent turn", readOnly = false, destructive = false, openWorld = true, effect = "LocalArtifactWrite")) { ToolResult(JsonPrimitive("ok")) },
            Tool(ToolDefinition("agent_taskgraph_land", "Land task", readOnly = false, effect = "SourceWrite")) { ToolResult(JsonPrimitive("ok")) },
        )))
        val kernel = OperationKernel(graph, OperationAuthority())
        try {
            // Default catalog keeps full compatibility entries with synced effects and preferred canonical targets
            val defaultById = kernel.catalog().associateBy { it.id.value }
            assertEquals(SafetyClass.SourceWrite, defaultById.getValue("plan.write").effect)
            assertEquals(SafetyClass.SourceWrite, defaultById.getValue("agent.plan.write").effect)
            assertEquals(OperationId("plan.write"), defaultById.getValue("agent.plan.write").prefer)
            assertEquals(SafetyClass.LocalArtifactWrite, defaultById.getValue("agent.submit").effect)
            assertEquals(SafetyClass.SourceWrite, defaultById.getValue("agent.taskgraph.land").effect)

            // includeAliases=false hides shadowed agent.* duplicates while keeping non-shadowed agent.* tools
            val canonicalById = kernel.catalog(includeAliases = false).associateBy { it.id.value }
            assertTrue("agent.plan.write" !in canonicalById, "Shadowed agent.plan.write should be hidden when includeAliases=false")
            assertEquals(SafetyClass.LocalArtifactWrite, canonicalById.getValue("agent.submit").effect)
            assertEquals(SafetyClass.SourceWrite, canonicalById.getValue("agent.taskgraph.land").effect)

            // Default RPC hides shadowed aliases (includeAliases=false); --all / includeAliases=true reveals them
            val defaultRpc = assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("operation.catalog")))).result.jsonArray
            assertTrue(defaultRpc.none { it.jsonObject["id"]?.jsonPrimitive?.content == "agent.plan.write" })

            val canonicalOnlyRpc = assertIs<Outcome.Completed>(
                kernel.invoke(Invocation(OperationId("operation.catalog"), buildJsonObject { put("includeAliases", false) })),
            ).result.jsonArray
            assertTrue(canonicalOnlyRpc.none { it.jsonObject["id"]?.jsonPrimitive?.content == "agent.plan.write" })

            val allRpc = assertIs<Outcome.Completed>(
                kernel.invoke(Invocation(OperationId("operation.catalog"), buildJsonObject { put("all", true) })),
            ).result.jsonArray
            assertTrue(allRpc.any { it.jsonObject["id"]?.jsonPrimitive?.content == "agent.plan.write" })

            val includeAliasesRpc = assertIs<Outcome.Completed>(
                kernel.invoke(Invocation(OperationId("operation.catalog"), buildJsonObject { put("includeAliases", true) })),
            ).result.jsonArray
            assertTrue(includeAliasesRpc.any { it.jsonObject["id"]?.jsonPrimitive?.content == "agent.plan.write" })

            // Backward-compatible describe, invoke, and security access auditing remain active for shadowed aliases
            assertEquals(SafetyClass.SourceWrite, kernel.describe(OperationId("agent.plan.write"))?.effect)
            assertTrue(kernel.access(listOf("*")).any { it.id == OperationId("agent.plan.write") })
            val allowedKernel = OperationKernel(
                graph,
                OperationAuthority(DoorPolicy(mapOf("*" to SeatPolicy(allow = SafetyClass.SourceWrite)))),
            )
            assertEquals(
                JsonPrimitive("ok"),
                assertIs<Outcome.Completed>(
                    allowedKernel.invoke(
                        Invocation(OperationId("agent.plan.write"), buildJsonObject { put("path", "a") }, CallCaller("codex")),
                    ),
                ).result,
            )
        } finally { graph.close(); dependencies.close() }
    }

    @Test
    fun hangarDevtoolsDuplicatesAreShadowedAndSerializationErrorsAreHumanFriendly() = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        graph.attach(OperationNode(graph, "devtools", listOf(
            operation<Write, String>("devtools.har", "Read HAR") { it.path },
            operation<Write, String>("devtools.action.tap", "Tap") { it.path },
            operation<Write, String>("devtools.action.open-url", "Open URL") { it.path },
            operation<Write, String>("hangar.devtools-har", "Duplicate HAR") { it.path },
            operation<Write, String>("hangar.devtools-action-tap", "Duplicate Tap") { it.path },
            operation<Write, String>("hangar.devtools-action-open-url", "Duplicate Open URL") { it.path },
            operation<Write, String>("hangar.devtools-audit", "Unique audit") { it.path },
        )))
        val kernel = OperationKernel(graph, OperationAuthority())
        try {
            val defaultIds = assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("operation.catalog")))).result.jsonArray
                .map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
            assertTrue("devtools.har" in defaultIds)
            assertTrue("devtools.action.tap" in defaultIds)
            assertTrue("devtools.action.open-url" in defaultIds)
            assertTrue("hangar.devtools-audit" in defaultIds, "Non-duplicated hangar.devtools-audit stays visible")
            assertTrue("hangar.devtools-har" !in defaultIds, "Exact duplicate hangar.devtools-har must be hidden by default")
            assertTrue("hangar.devtools-action-tap" !in defaultIds, "Exact duplicate hangar.devtools-action-tap must be hidden by default")
            assertTrue("hangar.devtools-action-open-url" !in defaultIds, "Exact duplicate hangar.devtools-action-open-url must be hidden by default")

            val allIds = assertIs<Outcome.Completed>(
                kernel.invoke(Invocation(OperationId("operation.catalog"), buildJsonObject { put("all", true) })),
            ).result.jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }.toSet()
            assertTrue("hangar.devtools-har" in allIds)

            // Unknown-key error strips kotlinx.serialization boilerplate
            val unknownErr = assertIs<Outcome.Failed>(
                kernel.invoke(Invocation(OperationId("devtools.har"), buildJsonObject { put("path", "a"); put("lines", "1-10") })),
            ).message
            assertTrue("ignoreUnknownKeys" !in unknownErr, "Must never leak ignoreUnknownKeys hint: $unknownErr")
            assertTrue("SerializersModule" !in unknownErr)

            // PlanOp polymorphic errors distinguish missing discriminator vs unknown type value
            val missingDisc = sanitizeSerializationMessage(
                "Class discriminator was missing and no default serializers were registered in the polymorphic scope of 'PlanOp'.\nJSON input: {\"op\":\"add\"}",
            )
            assertEquals(PLAN_OP_HINT, missingDisc)
            val wrongCase = sanitizeSerializationMessage(
                "Serializer for subclass 'Add' is not found in the polymorphic scope of 'PlanOp'.\nCheck if class with serial name 'Add' exists and serializer is registered in a corresponding SerializersModule.",
            )
            assertEquals(
                "Unknown PlanOp type 'Add'; expected one of: add|update|status|connect|disconnect|relate|unrelate|remove|retire-seat.",
                wrongCase,
            )
            assertTrue("not 'op'" !in wrongCase, "Must not say \"not 'op'\" when 'type' was provided: $wrongCase")
            assertTrue("SerializersModule" !in wrongCase)

            val unknownType = sanitizeSerializationMessage(
                "Serializer for subclass 'explode' is not found in the polymorphic scope of 'dev.shibasis.reaktor.conductor.plan.PlanOp'.\nCheck if class with serial name 'explode' exists.",
            )
            assertEquals(
                "Unknown PlanOp type 'explode'; expected one of: add|update|status|connect|disconnect|relate|unrelate|remove|retire-seat.",
                unknownType,
            )
            assertTrue("not 'op'" !in unknownType, "Must not say \"not 'op'\" when 'type' was provided: $unknownType")

            // Enum deserialization errors format cleanly without leaking internal FQCNs
            val enumWithPath = sanitizeSerializationMessage(
                "dev.shibasis.reaktor.conductor.plan.PlanStatus does not contain element with name 'Finished' at path $.ops[0].status",
            )
            assertTrue(enumWithPath.startsWith("Invalid value 'Finished' for PlanStatus at $.ops[0].status"), enumWithPath)
            assertTrue("dev.shibasis" !in enumWithPath, "Must never leak internal FQCN: $enumWithPath")

            val enumNoPath = sanitizeSerializationMessage(
                "Enum dev.shibasis.reaktor.tooling.operation.Detail does not contain element with name 'Verbose'",
            )
            assertTrue(enumNoPath.startsWith("Invalid value 'Verbose' for Detail"), enumNoPath)
            assertTrue("dev.shibasis" !in enumNoPath, "Must never leak internal FQCN: $enumNoPath")
        } finally { graph.close(); dependencies.close() }
    }

    @Test
    fun invalidEnumArgumentsFormatCleanlyWithoutLeakingFqcn() = kernel { kernel, _, _ ->
        val failed = assertIs<Outcome.Failed>(
            kernel.invoke(
                Invocation(
                    OperationId("build.show"),
                    buildJsonObject {
                        put("node", "fixture:check")
                        put("detail", "Finished")
                    },
                ),
            ),
        )
        assertTrue("Invalid value 'Finished' for Detail" in failed.message, failed.message)
        assertTrue("dev.shibasis" !in failed.message, "Must never leak package FQCN: ${failed.message}")
    }

    @Test
    fun theModelDecidesEveryCallAndOnlyItsEnforcedDenialStopsOne() = runTest {
        val directory = Files.createTempDirectory("operation-model")
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        val written = mutableListOf<String>()
        graph.attach(OperationNode(graph, "build", listOf(
            operation<Write, String>("build.read", "Read") { it.path },
            operation<Write, Unit>("code.write", "Write a file", SafetyClass.SourceWrite) { written += it.path },
        )))
        val decided = mutableListOf<String>()
        val model = OperationModel { caller, provider, operation ->
            if (caller.seat == "claude") error("unreadable model")
            decided += "${caller.seat} $provider $operation"
            val allowed = caller.seat != "gemini"
            ModelVerdict(allowed, enforced = operation.domain == "code", rule = if (allowed) "agent:${caller.seat}" else "Nothing grants can_invoke on operation:$operation",
                record = buildJsonObject { put("subject", "agent:${caller.seat}"); put("allowed", allowed) })
        }
        val log = directory.resolve("calls.jsonl")
        val kernel = OperationKernel(graph, OperationAuthority(DoorPolicy(mapOf("*" to SeatPolicy(allow = SafetyClass.SourceWrite))), log = CallLog(log, CallCaller()), model = model))
        try {
            fun call(id: String, seat: String, path: String) = Invocation(OperationId(id), buildJsonObject { put("path", path) }, CallCaller(seat))
            assertEquals(JsonPrimitive("a"), assertIs<Outcome.Completed>(kernel.invoke(call("build.read", "gemini", "a"))).result)
            assertEquals("Nothing grants can_invoke on operation:code.write", assertIs<Outcome.Refused>(kernel.invoke(call("code.write", "gemini", "b.kt"))).reason)
            assertIs<Outcome.Completed>(kernel.invoke(call("code.write", "codex", "c.kt")))
            assertIs<Outcome.Completed>(kernel.invoke(call("code.write", "claude", "d.kt")))
            assertEquals(listOf("c.kt", "d.kt"), written)
            assertEquals(listOf("gemini build build.read", "gemini build code.write", "codex build code.write"), decided)
            val lines = Files.readAllLines(log).map { Json.parseToJsonElement(it).jsonObject }
            assertEquals(listOf("ok", "refused", "ok", "ok"), lines.map { it.getValue("outcome").jsonPrimitive.content })
            assertEquals(listOf(false, false, true, null), lines.map { line -> line["access"]?.jsonObject?.getValue("allowed")?.jsonPrimitive?.boolean })
        } finally {
            graph.close(); dependencies.close(); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun everyLogLineNamesTheAgentThatCalledAndTheRunsItStarted() = runTest {
        val directory = Files.createTempDirectory("operation-callers")
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        graph.attach(OperationNode(graph, "build", listOf(
            operation<Write, String>("build.read", "Read") { it.path },
            operation<Write, Unit>("code.write", "Write a file", SafetyClass.SourceWrite) {},
        )))
        val log = directory.resolve("calls.jsonl")
        val sink = object : dev.shibasis.reaktor.tooling.RunEventSink {
            override suspend fun append(event: dev.shibasis.reaktor.tooling.RunEvent) {}
        }
        val kernel = OperationKernel(graph, OperationAuthority(DoorPolicy(mapOf("*" to SeatPolicy(allow = SafetyClass.SourceWrite))), log = CallLog(log, CallCaller()),
            runs = dev.shibasis.reaktor.tooling.WorkspaceId("fixture") to sink))
        try {
            assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("build.read"), buildJsonObject { put("path", "a") }, CallCaller("codex", principal = "codex:reader"))))
            assertIs<Outcome.Completed>(kernel.invoke(Invocation(OperationId("code.write"), buildJsonObject { put("path", "b.kt") }, CallCaller("claude-code", principal = "claude:writer"))))
            val lines = Files.readAllLines(log).map { Json.parseToJsonElement(it).jsonObject }
            assertEquals(listOf("build.read ok codex:reader", "code.write Running claude:writer", "code.write Succeeded claude:writer", "code.write ok claude:writer"),
                lines.map { "${it.getValue("call").jsonPrimitive.content} ${it.getValue("outcome").jsonPrimitive.content} ${it["principal"]?.jsonPrimitive?.content}" })
        } finally {
            graph.close(); dependencies.close(); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        }
    }

    private fun kernel(policy: DoorPolicy = DoorPolicy.Guarded, receipts:(List<dev.shibasis.reaktor.tooling.RunEvent>) -> Unit = {}, spans: (List<JsonObject>) -> Unit = {}, body: suspend (OperationKernel, TestDoorApprovals, MutableList<String>) -> Unit) = runTest {
        val directory = Files.createTempDirectory("operation-kernel")
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        val written = mutableListOf<String>()
        val operations = listOf(
            operation<ShowRequest, Shown>("build.show", "Show one build node") { Shown(it.node.value, it.detail) },
            operation<Write, Unit>("code.write", "Write a file", SafetyClass.SourceWrite) { written += it.path },
            operation<Write, String>("source.sign", "Sign a file", SafetyClass.SourceWrite) { "${approval?.id} ${approval?.state} ${approval?.decidedBy}" },
            Operation(
                OperationId("ship.apply"), "Ship a reviewed plan", SafetyClass.ProductionReversibleWrite,
                Write.serializer(), Write.serializer(), confirmationPhraseFor = { "ship fixture" },
            ) { it },
            rawOperation("source.classify", "Classify source access", SafetyClass.ReadOnly, { JsonObject(emptyMap()) },
                effectFor = { _, caller ->
                    require(caller.runId != null) { "Missing run identity" }
                    if (caller.runId == "review") SafetyClass.ReadOnly else SafetyClass.SourceWrite
                }) { it },
            rawOperation("provider.call", "Call a provider tool", SafetyClass.ReadOnly, { JsonObject(emptyMap()) },
                effectFor = { arguments, _ -> if (arguments["tool"] == JsonPrimitive("list")) SafetyClass.ReadOnly else SafetyClass.ProductionReversibleWrite }) { it.getValue("tool") },
        )
        graph.attach(OperationNode(graph, "build", operations))
        graph.attach(ToolNode(graph, listOf(
            Tool(ToolDefinition("graph_snapshot", "Snapshot", readOnly = true)) { ToolResult(JsonPrimitive("apps")) },
            Tool(ToolDefinition("workspace", "Everything", openWorld = true)) { ToolResult(JsonObject(emptyMap())) },
            Tool(ToolDefinition("board_note", "Notes a task on this workspace's board", idempotent = true)) { ToolResult(JsonPrimitive("noted")) },
        )))
        val transport = dev.shibasis.reaktor.telemetry.export.RecordingTransport()
        val installation = dev.shibasis.reaktor.telemetry.export.createReaktorOpenTelemetry("fixture", transport, backgroundScope)
        val telemetry = dev.shibasis.reaktor.telemetry.export.ClientOperations(installation.openTelemetry, { emptyMap() })
        val events = mutableListOf<dev.shibasis.reaktor.tooling.RunEvent>()
        val sink = object : dev.shibasis.reaktor.tooling.RunEventSink {
            override suspend fun append(event: dev.shibasis.reaktor.tooling.RunEvent) { events += event }
        }
        val approvals = TestDoorApprovals(sink)
        try {
            body(OperationKernel(graph, OperationAuthority(policy, approvals, CallLog(directory.resolve("calls.jsonl"), CallCaller()),
                runs = dev.shibasis.reaktor.tooling.WorkspaceId("fixture") to sink, telemetry = telemetry)), approvals, written)
            installation.flush()
            spans(transport.batches.flatMap { body -> Json.parseToJsonElement(body).jsonObject.getValue("resourceSpans").jsonArray.flatMap { resource ->
                resource.jsonObject.getValue("scopeSpans").jsonArray.flatMap { it.jsonObject.getValue("spans").jsonArray.map { it.jsonObject } }
            } })
            receipts(events)
        } finally {
            installation.shutdown()
            graph.close(); dependencies.close(); directory.toFile().deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        }
    }
}
