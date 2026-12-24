package dev.shibasis.reaktor.tooling.operation.authorization

import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.operation.Invocation
import dev.shibasis.reaktor.tooling.operation.Operation
import dev.shibasis.reaktor.tooling.operation.OperationId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IndirectEffectTest {
    private val id = OperationId("change.execute")
    private val caller = CallCaller("executor")
    private val empty = JsonObject(emptyMap())
    private fun option(name: String) = JsonObject(mapOf(name to JsonPrimitive(true)))

    private fun action(declared: SafetyClass, dynamic: SafetyClass) = Operation(
        id, "Apply a change", declared, JsonObject.serializer(), JsonObject.serializer(),
        effectFor = { args, who ->
            if ("apply" in args && who == caller) dynamic else SafetyClass.ReadOnly
        },
        personFor = { "person" in it },
        confirmationPhraseFor = { if ("confirm" in it) "apply" else null },
        productionActionFor = { args, _ ->
            if ("deploy" in args) ProductionAction.ProductionDeployment else ProductionAction.Ordinary
        },
    ) { it }

    @Test
    fun everyIndirectGateRequestPreservesBothClassificationsAndTheTarget() {
        val request = Invocation(id, option("apply"), caller)
        for (declared in SafetyClass.entries) {
            for (classified in SafetyClass.entries) {
                val op = action(declared, classified).withMetadata(OperationMetadata(purpose = "change"))
                val gate = op.gateRequest(request, "bound", ProductionAction.Ordinary)
                assertEquals(classified, op.classifiedEffect(request.arguments, caller))
                assertTrue(gate.effect.covers(declared), "$declared / $classified")
                assertTrue(gate.effect.covers(classified), "$declared / $classified")
                assertEquals("bound", gate.bindingDigest)
                assertEquals(declared, op.effectFor(empty, caller))
                assertEquals(declared, op.effectFor(request.arguments, CallCaller()))
                assertEquals(gate.effect == SafetyClass.ReadOnly, op.isUnreviewedRead(request.arguments, caller))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            action(SafetyClass.ReadOnly, SafetyClass.Destructive)
                .gateRequest(Invocation(OperationId("change.preview")), "bound", ProductionAction.Ordinary)
        }
    }

    @Test
    fun indirectReadsCannotBypassPersonConfirmationOrProductionRequirements() {
        val read = action(SafetyClass.ReadOnly, SafetyClass.Destructive)
        assertTrue(read.isUnreviewedRead(empty, caller))
        for (key in listOf("person", "confirm", "deploy", "apply")) {
            assertFalse(read.isUnreviewedRead(option(key), caller))
        }
        val deploy = Invocation(id, option("deploy"), caller)
        val target = read.gateRequest(deploy, "target", ProductionAction.Ordinary)
        assertEquals(ProductionAction.ProductionDeployment, target.productionAction)
        assertFailsWith<IllegalStateException> {
            read.gateRequest(deploy, "target", ProductionAction.AppStoreRelease)
        }
        for (mode in ConfirmationMode.entries) {
            val guarded = read.withMetadata(OperationMetadata(confirmation = mode))
            assertEquals(mode == ConfirmationMode.None, guarded.isUnreviewedRead(empty, caller))
        }
        for (principal in listOf(PrincipalKind.Owner, PrincipalKind.Operator)) {
            val guarded = read.withMetadata(OperationMetadata(principal = principal))
            assertFalse(guarded.isUnreviewedRead(empty, caller))
        }
    }
}
