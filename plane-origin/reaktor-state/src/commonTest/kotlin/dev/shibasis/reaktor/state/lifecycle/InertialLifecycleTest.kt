package dev.shibasis.reaktor.state.lifecycle

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.kernel.StateKernel
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Activating
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Active
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Deactivating
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Failed
import dev.shibasis.reaktor.state.lifecycle.InertialPhase.Inactive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InertialLifecycleTest {
    private val lifecycle = InertialLifecycle(kernelBackend = KernelBackend.PureKotlin)

    @Test
    fun everyPhaseIsReachableAndEveryPhaseCanStillFail() {
        val exploration = lifecycle.assertValid()
        assertEquals(InertialPhase.entries.toSet(), exploration.paths.keys + lifecycle.entry)
    }

    @Test
    fun movesAreDeclaredInSignalOrder() = assertEquals(
        InertialSignal.entries.map { it.name.replaceFirstChar(Char::lowercaseChar) },
        lifecycle.allMoves().map { it.name },
    )

    @Test
    fun aFullCycleSettlesWhereItBegan() {
        val instance = MachineInstance(lifecycle)
        val cycle = listOf(lifecycle.activate, lifecycle.activated, lifecycle.deactivate, lifecycle.deactivated)
        cycle.forEach { move -> instance.fire(move) }
        assertEquals(Inactive, instance.state)
        assertEquals(4L, instance.position.value.taken)
    }

    @Test
    fun aPhaseInFlightDoesNotHearTheOppositeIntent() {
        assertNull(lifecycle.next(Activating, lifecycle.deactivate))
        assertNull(lifecycle.next(Deactivating, lifecycle.activate))
    }

    @Test
    fun onlyAPhaseInFlightStallsAndItStallsAfterTheSettleTime() {
        val slow = InertialLifecycle(settle = 5.seconds, kernelBackend = KernelBackend.PureKotlin)
        assertEquals(Failed, slow.next(Activating, slow.stall))
        assertEquals(Failed, slow.next(Deactivating, slow.stall))
        assertNull(slow.next(Active, slow.stall))
        assertEquals(5_000.0, slow.stall.afterMillis)
    }

    @Test
    fun failureIsFinal() {
        val instance = MachineInstance.resume(lifecycle, Active)
        instance.fire(lifecycle.fail)
        assertTrue(instance.isFinished)
        assertTrue(lifecycle.allMoves().none { lifecycle.isOpen(Failed, it) })
    }

    @Test
    fun theKernelStepsTheDeclaredLifecycle() {
        val kernel = StateKernel.select(KernelBackend.PureKotlin)
        for (phase in InertialPhase.entries) {
            for (signal in InertialSignal.entries) {
                val declared = lifecycle.allMoves()[signal.ordinal]
                val expected = InertialPhase.entries.firstOrNull { lifecycle.allows(phase, declared, it) }
                assertEquals(expected, kernel.inertialStep(phase, signal), "$phase hears $signal")
            }
        }
    }
}
