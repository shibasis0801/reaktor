package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeSymbols
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.lifecycle.InertialPhase
import dev.shibasis.reaktor.state.lifecycle.InertialSignal
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

/** [StateKernel] answered by `libreaktor_state` through Panama FFM downcalls. */
internal class CppStateKernel(symbols: NativeSymbols) : StateKernel {
    override val backend: KernelBackend = KernelBackend.NativeCpp

    private val check = symbols.function("rstate_table_check", FunctionDescriptor.of(JAVA_INT, ADDRESS))
    private val inertial = symbols.function("rstate_inertial_step", query(JAVA_INT, JAVA_INT), critical = true)
    private val calls = TableCalls(symbols)

    override fun load(table: Table): Transitions {
        require(table.isShaped()) { "${table.machineName} has arrays its shape does not account for" }
        val view = Arena.ofAuto().view(table)
        val code = check.invokeExact(view) as Int
        require(code == OK) { "${table.machineName} breaks an admission rule of libreaktor_state" }
        return CppTransitions(table, view, calls)
    }

    override fun inertialStep(phase: InertialPhase, signal: InertialSignal): InertialPhase? {
        val out = resultSlot.get()
        val code = inertial.invokeExact(phase.ordinal, signal.ordinal, out) as Int
        return if (code == REJECTED) null else InertialPhase.entries[out.result(code)]
    }
}

private class TableCalls(symbols: NativeSymbols) {
    val next = symbols.function("rstate_next", query(ADDRESS, JAVA_INT, JAVA_INT), critical = true)
    val allows = symbols.function("rstate_allows", query(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT), critical = true)
    val reaches = symbols.function("rstate_reaches", query(ADDRESS, JAVA_INT, JAVA_INT), critical = true)
    val step = symbols.function("rstate_step", query(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT), critical = true)
    val isFinal = symbols.function("rstate_is_final", query(ADDRESS, JAVA_INT), critical = true)
}

/** [table] copied off-heap; the copy lives as long as [view], which its automatic arena allocated. */
private class CppTransitions(
    override val table: Table,
    private val view: MemorySegment,
    private val calls: TableCalls,
) : Transitions {
    override val backend: KernelBackend = KernelBackend.NativeCpp

    override fun next(state: Int, move: Int): Int {
        val out = resultSlot.get()
        return out.result(calls.next.invokeExact(view, state, move, out) as Int)
    }

    override fun allows(state: Int, move: Int, to: Int): Boolean {
        val out = resultSlot.get()
        return out.result(calls.allows.invokeExact(view, state, move, to, out) as Int) != 0
    }

    override fun reaches(state: Int, to: Int): Boolean {
        val out = resultSlot.get()
        return out.result(calls.reaches.invokeExact(view, state, to, out) as Int) != 0
    }

    override fun step(state: Int, move: Int, into: Int): Int {
        val out = resultSlot.get()
        val code = calls.step.invokeExact(view, state, move, into, out) as Int
        return if (code == REJECTED) Table.CLOSED else out.result(code)
    }

    override fun isFinal(state: Int): Boolean {
        val out = resultSlot.get()
        return out.result(calls.isFinal.invokeExact(view, state, out) as Int) != 0
    }
}

private const val OK = 0
private const val REJECTED = 2

// These downcalls finish synchronously and have no callbacks, so every thread can reuse its result cell.
private val resultSlot = ThreadLocal.withInitial { MemorySegment.ofArray(IntArray(1)) }

private val TABLE: MemoryLayout = MemoryLayout.structLayout(
    JAVA_INT.withName("states"),
    JAVA_INT.withName("moves"),
    ADDRESS.withName("target"),
    ADDRESS.withName("choice"),
    ADDRESS.withName("reach"),
    ADDRESS.withName("finals"),
)

private fun query(vararg arguments: MemoryLayout): FunctionDescriptor = arguments
    .fold(FunctionDescriptor.of(JAVA_INT)) { descriptor, layout -> descriptor.appendArgumentLayouts(layout) }
    .appendArgumentLayouts(ADDRESS)

private fun MemorySegment.result(code: Int): Int {
    require(code == OK) { "libreaktor_state refused the arguments (status $code)" }
    return get(JAVA_INT, 0L)
}

private fun offset(field: String): Long = TABLE.byteOffset(groupElement(field))

private fun Arena.view(table: Table): MemorySegment = allocate(TABLE).also { view ->
    view.set(JAVA_INT, offset("states"), table.states)
    view.set(JAVA_INT, offset("moves"), table.moves)
    view.set(ADDRESS, offset("target"), copy(table.target))
    view.set(ADDRESS, offset("choice"), copy(table.choice))
    view.set(ADDRESS, offset("reach"), copy(table.reach))
    view.set(ADDRESS, offset("finals"), copy(table.finalMask))
}

private fun Arena.copy(words: IntArray): MemorySegment = allocate(JAVA_INT, words.size.toLong()).also { segment ->
    MemorySegment.copy(words, 0, segment, JAVA_INT, 0, words.size)
}
