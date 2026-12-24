package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.mcp.door.CallLog
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorPolicy
import dev.shibasis.reaktor.tooling.mcp.door.PresenceAttestation
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import dev.shibasis.reaktor.tooling.mcp.door.SeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.TestDoorApprovals
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.dsl.koinApplication
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SuperadminGateTest {
    private val administrator = SeatPolicy(superadmin = true)
    private val policy = DoorPolicy(mapOf("*" to SeatPolicy.Guarded, "codex" to administrator, "claude-code" to administrator))
    private fun invocation(seat: String, plan: String = "reviewed") = Invocation(OperationId("ship.apply"),
        buildJsonObject { put("plan", plan); put("environment", "dev") }, CallCaller(seat))

    @Test fun bothExplicitSuperadminSeatsShipWithoutAPromptAndKeepReceipts() = fixture(policy) { kernel, approvals, calls, log ->
        for (seat in listOf("codex", "claude-code")) {
            assertIs<Outcome.Completed>(kernel.invoke(invocation(seat)))
            assertEquals(Access.Allowed, kernel.access(listOf(seat)).single { it.id.value == "ship.apply" }.seats[seat])
        }
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.superadmin && it.approval == null })
        assertTrue(approvals.pending().isEmpty())
        assertTrue(log.readText().contains("superadmin policy"))
        assertIs<Outcome.Failed>(kernel.invoke(invocation("codex", "stale")))
        assertEquals(2, calls.size)
    }

    @Test fun guardedAndOrdinaryFullAccessSeatsKeepTheirApprovalPath() = fixture(
        policy.copy(seats = policy.seats + ("ordinary" to SeatPolicy()))) { kernel, approvals, calls, _ ->
        for (seat in listOf("spawned", "ordinary")) assertIs<Outcome.ApprovalRequired>(kernel.invoke(invocation(seat)))
        assertEquals(2, approvals.pending().size)
        assertTrue(calls.isEmpty())
    }

    @Test fun superadminCannotExceedItsEffectCeilingOrAnEnforcedModelDenial() = fixture(
        policy.copy(seats = policy.seats + ("limited" to SeatPolicy(SafetyClass.ReadOnly, SafetyClass.ReadOnly, superadmin = true))),
        OperationModel { caller, _, _ -> ModelVerdict(caller.seat != "codex", enforced = true, rule = "fixture grant", record = JsonObject(emptyMap())) }
    ) { kernel, approvals, calls, _ ->
        assertIs<Outcome.Refused>(kernel.invoke(invocation("limited")))
        assertIs<Outcome.Refused>(kernel.invoke(invocation("codex")))
        assertTrue(calls.isEmpty())
        assertTrue(approvals.pending().isEmpty())
    }

    @Test fun aProductionMigrationNeedsHardwareEvenForASuperadmin() = fixture(policy) { kernel, approvals, calls, _ ->
        fun apply(environment: String, plan: String = environment) = Invocation(
            OperationId("auth.apply"),
            buildJsonObject {
                put("plan", plan)
                put("environment", environment)
            },
            CallCaller("codex"),
        )
        assertIs<Outcome.Completed>(kernel.invoke(apply("dev")))
        assertTrue(calls.single().superadmin)
        val mismatched = assertIs<Outcome.ApprovalRequired>(kernel.invoke(apply("dev", "prod")))
        assertNotNull(mismatched.proofBinding)
        val ambiguous = assertIs<Outcome.ApprovalRequired>(kernel.invoke(apply("dev", "unclassified")))
        assertEquals(SafetyClass.DataMigration, ambiguous.effect)
        assertNotNull(ambiguous.proofBinding)
        val waiting = assertIs<Outcome.ApprovalRequired>(kernel.invoke(apply("prod")))
        assertEquals(SafetyClass.DataMigration, waiting.effect)
        val binding = assertNotNull(waiting.proofBinding)
        assertEquals(1, calls.size)
        approvals.decide(waiting.approval, approve = true, by = "owner")
        assertIs<Outcome.ApprovalRequired>(kernel.invoke(apply("prod")), "a click approval is not hardware presence")
        assertEquals(1, calls.size)
        val attestation = PresenceAttestation("owner", "device-key", binding, "nonce", "signature", 10)
        val presence = CallerProof.DesktopTouchId(attestation)
        assertIs<Outcome.Completed>(kernel.invokeWithProof(apply("prod"), presence))
        assertEquals("owner", calls.last().approval?.decidedBy)
        assertEquals(presence, calls.last().verifiedProof)
        assertFalse(calls.last().superadmin)
        assertIs<Outcome.ApprovalRequired>(kernel.invoke(apply("prod")))
        assertEquals(2, calls.size)
        assertEquals(Access.Ask, kernel.access(listOf("codex")).single { it.id.value == "auth.apply" }.seats["codex"])
        assertEquals(Access.Allowed, kernel.access(listOf("codex")).single { it.id.value == "ship.apply" }.seats["codex"])
    }

    @Test fun workspacePolicyCannotGrantMachineSuperadminAndCanNarrowIt() {
        val root = Files.createTempDirectory("superadmin-policy").toFile()
        try {
            val home = File(root, "home").apply { mkdirs() }
            val workspace = File(root, "workspace").apply { mkdirs() }
            fun write(folder: File, enabled: Boolean) {
                File(folder, DoorPolicy.PATH).apply { parentFile.mkdirs() }.writeText(
                    """{"seats":{"codex":{"superadmin":$enabled}}}""")
            }
            write(workspace, true)
            assertFalse(DoorPolicy.load(workspace, home).seat("codex").superadmin)
            write(home, false)
            assertFalse(DoorPolicy.load(workspace, home).seat("codex").superadmin)
            write(home, true)
            assertTrue(DoorPolicy.load(workspace, home).seat("codex").superadmin)
            write(workspace, false)
            assertFalse(DoorPolicy.load(workspace, home).seat("codex").superadmin)
            File(workspace, DoorPolicy.PATH).delete()
            assertTrue(DoorPolicy.load(workspace, home).seat("codex").superadmin)
        } finally {
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private fun authApply(calls: MutableList<OperationCall>) = Operation(
        OperationId("auth.apply"), "Apply fixture", SafetyClass.DataMigration,
        JsonObject.serializer(), JsonObject.serializer(),
        effectFor = { arguments, _ ->
            if (arguments["plan"] == JsonPrimitive("dev")) {
                SafetyClass.NonProductionWrite
            } else {
                SafetyClass.DataMigration
            }
        },
        personFor = { arguments -> arguments["plan"] == JsonPrimitive("prod") },
    ) { arguments ->
        calls += this
        arguments
    }

    private fun fixture(policy: DoorPolicy, model: OperationModel? = null,
        body: suspend (OperationKernel, TestDoorApprovals, List<OperationCall>, File) -> Unit) = runTest {
        val directory = Files.createTempDirectory("superadmin-gate")
        val dependencies = koinApplication {}
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), dependencyAdapter = KoinDependencyAdapter(dependencies))
        val calls = mutableListOf<OperationCall>()
        val shipApply = Operation(
            OperationId("ship.apply"), "Ship fixture",
            SafetyClass.ProductionReversibleWrite, JsonObject.serializer(), JsonObject.serializer(),
            effectFor = { arguments, _ ->
                require(arguments["plan"] == JsonPrimitive("reviewed") && arguments["environment"] == JsonPrimitive("dev"))
                SafetyClass.ProductionReversibleWrite
            },
            confirmationPhraseFor = { "ship fixture" },
        ) { arguments ->
            calls += this
            arguments
        }
        graph.attach(OperationNode(graph, "workspace", listOf(shipApply, authApply(calls))))
        val approvals = TestDoorApprovals()
        val log = directory.resolve("calls.jsonl").toFile()
        try {
            val presence = PresenceVerifier { proof, digest ->
                proof is CallerProof.DesktopTouchId && proof.attestation.bindingDigest == digest
            }
            val authority = OperationAuthority(
                policy,
                approvals,
                CallLog(log.toPath(), CallCaller()),
                model = model,
                presenceVerifier = presence,
            )
            body(OperationKernel(graph, authority), approvals, calls, log)
        } finally {
            graph.close()
            dependencies.close()
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
