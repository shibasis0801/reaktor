package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.lifecycle.InertialLifecycle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TableAdmissionTest {
    private val kernel = StateKernel.select(KernelBackend.PureKotlin)
    private val table = InertialLifecycle(kernelBackend = KernelBackend.PureKotlin).table

    @Test
    fun aCompiledTableIsAdmitted() {
        assertNull(table.admissionRefusal())
        assertEquals(KernelBackend.PureKotlin, kernel.load(table).backend)
    }

    @Test
    fun aCellOutsideTheStatesIsRefused() = refusesAfter { target[0] = states }

    @Test
    fun aChoiceSetOnADeterministicCellIsRefused() = refusesAfter { choice[0] = 1 }

    @Test
    fun aReachSetItsMovesContradictIsRefused() = refusesAfter { reach[0] = reach[0] xor 1 }

    @Test
    fun aBitPastTheStatesIsRefused() = refusesAfter { finalMask[0] = finalMask[0] or (1 shl 31) }

    @Test
    fun aFinalStateWithAnOpenMoveIsRefused() = refusesAfter { finalMask[0] = finalMask[0] or 1 }

    @Test
    fun arraysTheShapeDoesNotAccountForAreRefused() {
        assertFailsWith<IllegalArgumentException> { kernel.load(table.with(target = IntArray(1))) }
    }

    @Test
    fun indicesOutsideTheTableAreRefused() {
        val transitions = kernel.load(table)
        assertFailsWith<IllegalArgumentException> { transitions.next(table.states, 0) }
        assertFailsWith<IllegalArgumentException> { transitions.next(0, table.moves) }
        assertFailsWith<IllegalArgumentException> { transitions.allows(0, 0, -2) }
        assertFailsWith<IllegalArgumentException> { transitions.step(0, 0, table.states) }
        assertEquals(Table.CLOSED, transitions.step(0, 0, 0))
    }

    private fun refusesAfter(corrupt: Table.() -> Unit) {
        val broken = table.with()
        broken.corrupt()
        assertFailsWith<IllegalArgumentException> { kernel.load(broken) }
    }
}

internal fun Table.with(
    target: IntArray = this.target.copyOf(),
    choice: IntArray = this.choice.copyOf(),
    reach: IntArray = this.reach.copyOf(),
    finals: IntArray = finalMask.copyOf(),
): Table = Table(
    machineName = machineName,
    stateNames = stateNames,
    moveNames = moveNames,
    target = target,
    choice = choice,
    reach = reach,
    open = open,
    after = after,
    entryMask = entryMask,
    finalMask = finals,
    inFlightMask = inFlightMask,
)
