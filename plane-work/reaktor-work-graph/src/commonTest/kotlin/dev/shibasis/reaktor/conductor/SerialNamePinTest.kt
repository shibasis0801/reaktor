package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SerialNamePinTest {
    @Test
    fun persistedPlanAndCheckTypesPinCanonicalWireNames() {
        assertEquals("dev.shibasis.reaktor.conductor.CheckCoverage.Complete", CheckCoverage.Complete.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.conductor.CheckCoverage.Partial", CheckCoverage.Partial.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.conductor.CheckCoverage.Unparsed", CheckCoverage.Unparsed.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.conductor.CheckResult", CheckResult.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.conductor.workspace.WorkPlan", WorkPlan.serializer().descriptor.serialName)

        val partial: CheckCoverage = CheckCoverage.Partial(unrecognisedLines = 2, reason = "tail")
        val encoded = Json.encodeToString(CheckCoverage.serializer(), partial)
        assertTrue(encoded.contains("dev.shibasis.reaktor.conductor.CheckCoverage.Partial"), encoded)
        assertEquals(partial, Json.decodeFromString(CheckCoverage.serializer(), encoded))

        val op: PlanOp = PlanOp.Status(item = "a", status = dev.shibasis.reaktor.conductor.workspace.PlanStatus.Done)
        val opJson = Json.encodeToString(PlanOp.serializer(), op)
        assertEquals(op, Json.decodeFromString(PlanOp.serializer(), opJson))
    }
}
