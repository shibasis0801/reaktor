package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.Table

/**
 * A compiled [table] bound to one core of [StateKernel]. A state, move or target outside the table throws
 * [IllegalArgumentException] on either core.
 */
interface Transitions {
    val table: Table
    val backend: KernelBackend

    /** The cell of [state] and [move]: its target state, [Table.CLOSED] or [Table.CHOICE]. */
    fun next(state: Int, move: Int): Int

    /** True when [move] taken from [state] may land in [to]. */
    fun allows(state: Int, move: Int, to: Int): Boolean

    /** True when some move open from [state] may land in [to]. */
    fun reaches(state: Int, to: Int): Boolean

    /**
     * Where [move] lands from [state]: a deterministic move's target when [into] is that target or [ANY], [into]
     * when a branching move may land there, and [Table.CLOSED] when the move cannot be taken.
     */
    fun step(state: Int, move: Int, into: Int = ANY): Int

    fun isFinal(state: Int): Boolean

    companion object {
        /** The [step] target that accepts wherever a deterministic move leads. */
        const val ANY: Int = -1
    }
}
