package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.lifecycle.InertialLifecycle
import dev.shibasis.reaktor.state.lifecycle.InertialPhase
import dev.shibasis.reaktor.state.lifecycle.InertialSignal

internal object PureStateKernel : StateKernel {
    override val backend: KernelBackend = KernelBackend.PureKotlin

    private val lifecycle: Table by lazy { InertialLifecycle(kernelBackend = KernelBackend.PureKotlin).table }

    override fun load(table: Table): Transitions {
        val refusal = table.admissionRefusal()
        require(refusal == null) { "${table.machineName} $refusal" }
        return TableTransitions(table)
    }

    override fun inertialStep(phase: InertialPhase, signal: InertialSignal): InertialPhase? =
        lifecycle.next(phase.ordinal, signal.ordinal).takeIf { it >= 0 }?.let(InertialPhase.entries::get)
}

private class TableTransitions(override val table: Table) : Transitions {
    override val backend: KernelBackend = KernelBackend.PureKotlin

    override fun next(state: Int, move: Int): Int = table.next(state(state), move(move))

    override fun allows(state: Int, move: Int, to: Int): Boolean = table.allows(state(state), move(move), state(to))

    override fun reaches(state: Int, to: Int): Boolean = table.allows(state(state), state(to))

    override fun step(state: Int, move: Int, into: Int): Int {
        val cell = next(state, move)
        if (into != Transitions.ANY) state(into)
        return when {
            cell >= 0 -> if (into == Transitions.ANY || into == cell) cell else Table.CLOSED
            cell == Table.CHOICE && into != Transitions.ANY && table.allows(state, move, into) -> into
            else -> Table.CLOSED
        }
    }

    override fun isFinal(state: Int): Boolean = table.isFinal(state(state))

    private fun state(index: Int): Int {
        require(index in 0 until table.states) { "${table.machineName} has no state $index" }
        return index
    }

    private fun move(index: Int): Int {
        require(index in 0 until table.moves) { "${table.machineName} has no move $index" }
        return index
    }
}
