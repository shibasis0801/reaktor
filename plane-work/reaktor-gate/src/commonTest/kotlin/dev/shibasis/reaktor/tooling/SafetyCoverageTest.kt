package dev.shibasis.reaktor.tooling

import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.SeatMode
import dev.shibasis.reaktor.tooling.operation.Access
import dev.shibasis.reaktor.tooling.operation.Invocation
import dev.shibasis.reaktor.tooling.operation.OperationId
import dev.shibasis.reaktor.tooling.operation.rawOperation
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafetyCoverageTest {
    private val effects = SafetyClass.entries

    @Test
    fun liveReadsAndLocalWritesHaveIndependentCeilings() {
        assertTrue(covers(SafetyClass.LiveRead, SafetyClass.ReadOnly))
        assertFalse(covers(SafetyClass.LiveRead, SafetyClass.LocalArtifactWrite))
        assertFalse(covers(SafetyClass.LocalArtifactWrite, SafetyClass.LiveRead))
        assertEquals(SafetyClass.NonProductionWrite, SafetyClass.LiveRead.raisedBy(SafetyClass.DeviceWrite))
    }

    @Test
    fun coversIsAPartialOrderAcrossAllPairs() {
        for (higher in effects) {
            assertTrue(covers(higher, higher))
            for (lower in effects.filter(higher::covers)) {
                assertEquals(higher == lower, covers(lower, higher), "$higher / $lower")
                assertTrue(effects.filter(lower::covers).all(higher::covers), "$higher / $lower")
            }
        }
    }

    @Test
    fun smallerSeatCeilingsNeverGrantMoreAccessForAnyEffect() {
        for (higher in effects) {
            for (lower in effects.filter(higher::covers)) {
                assertSeatOrder(guarded(lower), guarded(higher))
                assertSeatOrder(guarded(SafetyClass.ReadOnly, lower), guarded(SafetyClass.ReadOnly, higher))
            }
        }
    }

    @Test
    fun anExplicitProhibitionAlsoRejectsEveryEffectThatCoversIt() {
        for (blocked in effects) {
            val seat = OperationSeatPolicy(
                SeatMode.OrganizationPolicy, allow = effects.last(), prohibited = setOf(blocked),
            )
            for (effect in effects) {
                assertEquals(if (covers(effect, blocked)) Access.Refused else Access.Allowed, seat.access(effect))
            }
        }
    }

    @Test
    fun effectForReturnsTheLeastCeilingOfTheDeclarationAndClassifierAcrossAllPairs() {
        for (declared in effects) {
            for (classified in effects) {
                val raised = classify(declared, classified)
                assertTrue(raised.covers(declared) && raised.covers(classified), "$declared / $classified: $raised")
                assertTrue(effects.filter { it.covers(declared) && it.covers(classified) }.all { it.covers(raised) })
            }
        }
    }

    private fun classify(declared: SafetyClass, classified: SafetyClass): SafetyClass {
        val arguments = JsonObject(emptyMap())
        val operation = rawOperation(
            "change.apply", "Apply a change", declared, { arguments }, effectFor = { _, _ -> classified },
        ) { it }
        val invocation = Invocation(OperationId("change.apply"))
        return operation.gateRequest(invocation, "binding", ProductionAction.Ordinary).effect
    }

    private fun guarded(allow: SafetyClass, ask: SafetyClass = SafetyClass.UnknownRemoteEffect): OperationSeatPolicy =
        OperationSeatPolicy(SeatMode.Guarded, allow = allow, ask = ask)

    private fun assertSeatOrder(stricter: OperationSeatPolicy, broader: OperationSeatPolicy) {
        val access = listOf(Access.Refused, Access.Ask, Access.Allowed)
        for (effect in effects) {
            assertTrue(access.indexOf(stricter.access(effect)) <= access.indexOf(broader.access(effect)), "$effect")
        }
    }
}
