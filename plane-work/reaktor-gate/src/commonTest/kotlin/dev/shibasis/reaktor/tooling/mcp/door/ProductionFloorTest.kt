package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.narrowedBy
import dev.shibasis.reaktor.tooling.operation.Access
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProductionFloorTest {
    @Test
    fun allEffectPairsRespectTheIndependentCoverageMatrixAndFloor() {
        val masks = listOf(1, 3, 7, 15, 31, 33, 127, 255, 511, 1023, 2047, 4095)
        assertEquals(12, SafetyClass.entries.size)
        for (ceiling in SafetyClass.entries) {
            val seat = OperationSeatPolicy(SeatMode.OrganizationPolicy, ceiling, ceiling)
            for (effect in SafetyClass.entries) {
                val allowed = masks[ceiling.ordinal] and (1 shl effect.ordinal) != 0
                assertEquals(allowed, ceiling.covers(effect))
                assertEquals(allowed, ceiling.raisedBy(effect) == ceiling)
                assertEquals(allowed, ceiling.narrowedBy(effect) == effect)
                assertEquals(if (allowed) Access.Allowed else Access.Refused, seat.access(effect))
                val red = seat.assess(effect, ProductionAction.CriticalIdentityOrBilling)
                assertEquals(if (allowed) Access.Ask else Access.Refused, red)
            }
        }
    }

    @Test
    fun internalStoreBuildsAndLocalSourceEditsAreSeparateFromProductionRollout() {
        fun release(stage: String) = ProductionTargets.action(
            SafetyClass.ProductionReversibleWrite,
            JsonObject(mapOf("toStage" to JsonPrimitive(stage))),
            TargetLocality.Remote,
            "release.promote",
        )
        assertEquals(ProductionAction.Ordinary, release("ProdInternal"))
        assertEquals(ProductionAction.StoreRelease, release("ProdPartial"))
        assertEquals(ProductionAction.StoreRelease, release("ProdAll"))
        val prod = JsonObject(mapOf("environment" to JsonPrimitive("production")))
        val edit = ProductionTargets.action(SafetyClass.SourceWrite, prod, TargetLocality.InProcess, "source.edit")
        assertEquals(ProductionAction.Ordinary, edit)
        val auth = ProductionTargets.action(
            SafetyClass.CredentialWrite, prod, TargetLocality.Remote, "provider_iam_set",
        )
        assertEquals(ProductionAction.CriticalIdentityOrBilling, auth)
    }

    @Test
    fun deepBindingsCriticalWritesAndReadsStayDistinct() {
        val prod = JsonObject(mapOf("target_env" to JsonArray(listOf(JsonPrimitive("PROD-eu")))))
        val nested = (1..24).fold(prod) { child, _ -> JsonObject(mapOf("nested" to JsonArray(listOf(child)))) }
        assertTrue(ProductionTargets.boundToProduction(nested))
        assertFalse(ProductionTargets.namesProduction("pre-prod"))
        fun action(id: String, effect: SafetyClass) =
            ProductionTargets.action(effect, nested, TargetLocality.Remote, id)
        assertEquals(ProductionAction.StoreRelease, action("release.deploy", SafetyClass.Destructive))
        assertEquals(ProductionAction.ProductionDeployment, action("web.deploy", SafetyClass.NonProductionWrite))
        for (id in listOf("auth.apply", "billing.update", "iam.grant")) {
            assertEquals(ProductionAction.CriticalIdentityOrBilling, action(id, SafetyClass.CredentialWrite))
            assertEquals(ProductionAction.Ordinary, action(id, SafetyClass.LiveRead))
        }
        for (engine in listOf("postgres", "clickhouse", "memgraph", "d1", "sqlite")) {
            assertEquals(ProductionAction.ProductionDatabaseWrite, action("$engine.write", SafetyClass.SourceWrite))
            assertEquals(ProductionAction.Ordinary, action("$engine.read", SafetyClass.ReadOnly))
        }
    }
}
