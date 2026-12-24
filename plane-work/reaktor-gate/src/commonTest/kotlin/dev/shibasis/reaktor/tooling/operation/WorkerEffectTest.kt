package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.tooling.SafetyClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkerEffectTest {
    @Test
    fun liveReadsAndReversibleProductionWritesAreTheWorkerEffects() {
        assertEquals("read", SafetyClass.LiveRead.workerEffect())
        assertEquals("write", SafetyClass.ProductionReversibleWrite.workerEffect())
    }

    @Test
    fun everyOtherClassIsRefusedByName() {
        val others = SafetyClass.entries - setOf(SafetyClass.LiveRead, SafetyClass.ProductionReversibleWrite)
        assertEquals(10, others.size)
        others.forEach { safety ->
            val failure = assertFailsWith<IllegalArgumentException> { safety.workerEffect() }
            assertEquals("Unsupported Worker safety classification: $safety", failure.message)
        }
    }
}
