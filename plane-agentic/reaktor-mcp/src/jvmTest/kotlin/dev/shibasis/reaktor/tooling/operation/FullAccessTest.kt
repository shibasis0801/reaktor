package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.intercept
import dev.shibasis.reaktor.graph.serve
import dev.shibasis.reaktor.mcp.Tool
import dev.shibasis.reaktor.mcp.ToolDefinition
import dev.shibasis.reaktor.mcp.ToolNode
import dev.shibasis.reaktor.mcp.ToolResult
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.exchange
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorPolicy
import dev.shibasis.reaktor.tooling.mcp.door.MobileBiometricKind
import dev.shibasis.reaktor.tooling.mcp.door.PresenceAttestation
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.SeatMode
import dev.shibasis.reaktor.tooling.mcp.door.SeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.TestDoorApprovals
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FullAccessTest {
    @Test
    fun localCodingBuildAndStagingDoNotPrompt() = withKernel { fixture ->
        for (name in listOf("claude", "gemini", "gemini-neon", "codex", "antigravity", "agy")) {
            for (operation in listOf("write", "build", "stage")) {
                assertIs<Outcome.Completed>(fixture.kernel.invoke(request(operation, name)))
            }
        }
        assertTrue(fixture.approvals.pending().isEmpty())
        assertEquals(18, fixture.calls.size)
    }

    @Test
    fun legacySuperadminSeatWithoutExplicitModeRunsFullAccessAndStillEnforcesRedList() = withKernel(
        DoorPolicy(mapOf("claude-code" to SeatPolicy(superadmin = true))),
    ) { fixture ->
        for (operation in listOf("write", "build", "stage")) {
            assertIs<Outcome.Completed>(fixture.kernel.invoke(request(operation, "claude-code")))
        }
        assertTrue(fixture.approvals.pending().isEmpty())
        assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(request("app-store", "claude-code")))
    }

    @Test
    fun desktopAndMobileStoreReleasesAndProductionDatabaseMutationsRequireVerifiedHardware() = withKernel { fixture ->
        for (operation in listOf("app-store", "play-store", "database")) {
            val invocation = request(operation)
            val required = assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(invocation))
            val digest = assertNotNull(required.proofBinding)
            assertEquals("publish reviewed production change", required.confirmationPhrase)
            fixture.approvals.decide(required.approval, true, "operator", required.confirmationPhrase)
            assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(invocation))
            assertIs<Outcome.ApprovalRequired>(
                fixture.kernel.invokeWithProof(invocation, CallerProof.LocalUserClick("operator", digest, "clicked")),
            )
            val forged = CallerProof.DesktopTouchId(PresenceAttestation("operator", "forged", digest, "bad", "bad", 0))
            assertIs<Outcome.ApprovalRequired>(fixture.kernel.invokeWithProof(invocation, forged))
            val checks = fixture.verified.size
            val verified = fixture.proof(digest, operation)
            val edited = invocation.copy(arguments = buildJsonObject { put("different", operation) })
            assertIs<Outcome.ApprovalRequired>(fixture.kernel.invokeWithProof(edited, verified))
            assertEquals(checks, fixture.verified.size)
            assertIs<Outcome.Completed>(fixture.kernel.invokeWithProof(invocation, verified))
            assertEquals(verified, fixture.calls.last().verifiedProof)
            assertIs<Outcome.ApprovalRequired>(fixture.kernel.invokeWithProof(invocation, verified))
        }
        assertEquals(3, fixture.calls.size)
    }

    @Test
    fun destructiveAndMigratingCallsOutsideTheDataDomainsStillNeedVerifiedHardware() = withKernel { fixture ->
        for (operation in listOf("purge", "migrate")) {
            val invocation = request(operation)
            val required = assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(invocation))
            val digest = assertNotNull(required.proofBinding)
            assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(invocation))
            assertIs<Outcome.Completed>(fixture.kernel.invokeWithProof(invocation, fixture.proof(digest, operation)))
        }
        assertEquals(listOf("purge", "migrate"), fixture.calls.map { it.invocation.operation.verb })
        val access = fixture.kernel.access(listOf("codex")).associate { it.id.value to it.seats.getValue("codex") }
        assertEquals(Access.Ask, access.getValue("fixture.purge"))
        assertEquals(Access.Ask, access.getValue("fixture.migrate"))
        assertEquals(Access.Allowed, access.getValue("fixture.write"))
        assertEquals(Access.Allowed, access.getValue("fixture.stage"))
    }

    @Test
    fun anUnknownRemoteEffectNeedsHardwareOnlyWhenItsEnvironmentIsProduction() = withKernel { fixture ->
        fun remote(environment: String) =
            request("remote").copy(
                arguments = buildJsonObject { putJsonObject("target") { put("environment", environment) } },
            )
        for (environment in listOf("staging", "pre-prod", "development")) {
            assertIs<Outcome.Completed>(fixture.kernel.invoke(remote(environment)))
        }
        for (environment in listOf("production", "prod-eu", "Live")) {
            assertNotNull(assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(remote(environment))).proofBinding)
        }
        assertEquals(3, fixture.calls.size)
    }

    @Test
    fun anInProcessToolsDestructiveHintStaysPromptFreeButAnOpenWorldOneDoesNot() = withKernel { fixture ->
        fun tool(id: String) = Invocation(OperationId(id), caller = CallCaller("codex", principal = "codex:session"))
        assertIs<Outcome.Completed>(fixture.kernel.invoke(tool("queue.turn")))
        assertNotNull(assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(tool("vendor.wipe"))).proofBinding)
        assertEquals(listOf("queue_turn"), fixture.tools)
    }

    @Test
    fun optInGuardedAndTypedPersonReviewAreEnforced() = withKernel(
        DoorPolicy(mapOf("codex" to SeatPolicy(mode = SeatMode.Guarded))),
    ) { fixture ->
        val guarded = assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(request("write")))
        assertEquals(SafetyClass.SourceWrite, guarded.effect)
        val person = assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(request("person", "gemini")))
        assertEquals("review this call", person.confirmationPhrase)
        assertTrue(fixture.calls.isEmpty())
    }

    @Test
    fun guardedPlanSeatsCanPrepareArtifactsWithoutGainingSourceWrite() = withKernel(DoorPolicy.Guarded) { fixture ->
        assertIs<Outcome.Completed>(fixture.kernel.invoke(request("build")))
        assertIs<Outcome.ApprovalRequired>(fixture.kernel.invoke(request("write")))
        val access = fixture.kernel.access(listOf("codex")).associate { it.id.value to it.seats.getValue("codex") }
        assertEquals(Access.Allowed, access.getValue("fixture.build"))
        assertEquals(Access.Ask, access.getValue("fixture.write"))
    }

    private fun withKernel(policy: DoorPolicy = DoorPolicy(), block: suspend (Fixture) -> Unit) = runTest {
        val dependencies = koinApplication {}
        val graph = Graph(
            dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies),
        )
        val fixture = Fixture(graph, policy)
        try {
            block(fixture)
        } finally {
            graph.close()
            dependencies.close()
        }
    }

    private class Fixture(graph: Graph, policy: DoorPolicy) {
        val approvals = TestDoorApprovals()
        val calls = mutableListOf<OperationCall>()
        val tools = mutableListOf<String>()
        private val trusted = mutableSetOf<CallerProof>()
        val verified = mutableListOf<CallerProof>()
        private val verifier = PresenceVerifier { proof, _ ->
            verified.add(proof)
            trusted.remove(proof)
        }
        val kernel = OperationKernel(graph, OperationAuthority(policy, approvals, presenceVerifier = verifier))

        init {
            graph.intercept(kernel.gate)
            graph.serve(FixtureApi(calls::add))
            val fixtureTools = listOf(tool("queue_turn", openWorld = false), tool("vendor_wipe", openWorld = true))
            graph.attach(ToolNode(graph, fixtureTools))
            kernel.connectContracts()
        }

        private fun tool(name: String, openWorld: Boolean) =
            Tool(ToolDefinition(name, "Fixture $name", destructive = true, openWorld = openWorld)) {
                tools += name
                ToolResult(JsonPrimitive(name))
            }

        fun proof(binding: String, nonce: String): CallerProof {
            val attestation = PresenceAttestation("operator", "device-key", binding, nonce, "fixture-signature", 10)
            val proof = if (nonce == "play-store") {
                CallerProof.MobileBiometric(MobileBiometricKind.FaceId, attestation)
            } else {
                CallerProof.DesktopTouchId(attestation)
            }
            return proof.also(trusted::add)
        }
    }

    private open class FixtureContract : Service("reaktor.fixture") {
        open val write by call<JsonObject, String>(effect = Effect.SourceWrite, summary = "Write")
        open val build by call<JsonObject, String>(effect = Effect.LocalArtifactWrite, summary = "Build")
        open val stage by call<JsonObject, String>(effect = Effect.NonProductionWrite, summary = "Stage")
        open val appStore by call<JsonObject, String>(
            name = "app-store", effect = Effect.ProductionReversibleWrite, summary = "Publish to iOS",
        )
        open val playStore by call<JsonObject, String>(
            name = "play-store", effect = Effect.ProductionReversibleWrite, summary = "Publish to Android",
        )
        open val database by call<JsonObject, String>(effect = Effect.DataMigration, summary = "Migrate database")
        open val person by call<JsonObject, String>(effect = Effect.ReadOnly, summary = "Request presence")
        open val purge by call<JsonObject, String>(effect = Effect.Destructive, summary = "Purge remote rows")
        open val migrate by call<JsonObject, String>(effect = Effect.DataMigration, summary = "Migrate remote data")
        open val remote by call<JsonObject, String>(effect = Effect.UnknownRemoteEffect, summary = "Call a remote API")
    }

    private class FixtureApi(private val recordCall: (OperationCall) -> Unit) :
        FixtureContract(), OperationGate.Classifier {
        override val write = super.write.handle { record("write") }
        override val build = super.build.handle { record("build") }
        override val stage = super.stage.handle { record("stage") }
        override val appStore = super.appStore.handle { record("app-store") }
        override val playStore = super.playStore.handle { record("play-store") }
        override val database = super.database.handle { record("database") }
        override val person = super.person.handle { record("person") }
        override val purge = super.purge.handle { record("purge") }
        override val migrate = super.migrate.handle { record("migrate") }
        override val remote = super.remote.handle { record("remote") }

        private suspend fun record(name: String): String {
            recordCall(exchange().attributes.getValue(OperationGate.CallAttribute) as OperationCall)
            return name
        }

        override fun effect(operation: String, arguments: JsonObject, caller: CallCaller) = SafetyClass.ReadOnly
        override fun person(operation: String, arguments: JsonObject, caller: CallCaller) = operation == "person"

        override fun confirmationPhrase(operation: String, arguments: JsonObject, caller: CallCaller): String? =
            when (operation) {
                "app-store", "play-store", "database" -> "publish reviewed production change"
                "person" -> "review this call"
                "stage" -> "optional staging review"
                else -> null
            }

        override fun productionAction(operation: String, arguments: JsonObject, caller: CallCaller): ProductionAction =
            when (operation) {
                "app-store" -> ProductionAction.AppStoreRelease
                "play-store" -> ProductionAction.PlayStoreRelease
                "database" -> ProductionAction.IrreversibleDatabaseMutation
                else -> ProductionAction.Ordinary
            }
    }

    companion object {
        private fun request(verb: String, seat: String = "codex") =
            Invocation(OperationId("fixture.$verb"), caller = CallCaller(seat, principal = "$seat:session"))
    }
}
