package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkId

/**
 * Immutable flat-array executable form of a state machine.
 *
 * All hot-path queries operate on `Int` and `IntArray` with zero allocations on JVM, JS, and Native.
 * Delays are stored in [after] as `Double` milliseconds so web targets with `-Xes-long-as-bigint`
 * avoid `BigInt` allocations.
 */
class Table internal constructor(
    val machineName: String,
    val stateNames: Array<String>,
    val moveNames: Array<String>,
    val target: IntArray,
    val choice: IntArray,
    val reach: IntArray,
    val open: IntArray,
    val after: DoubleArray,
    val entryMask: IntArray,
    val finalMask: IntArray,
    val inFlightMask: IntArray,
) {
    val states: Int = stateNames.size
    val moves: Int = moveNames.size
    val words: Int = (states + 31) ushr 5

    private val stateIndexByName: Map<String, Int> = buildMap(states) {
        for (index in 0 until states) put(stateNames[index], index)
    }

    private val moveIndexByName: Map<String, Int> = buildMap(moves) {
        for (index in 0 until moves) put(moveNames[index], index)
    }

    /** Returns the target state index for a `Move.To`, [CHOICE] for a `Move.Choice`, or [CLOSED] when unavailable. */
    fun next(state: Int, move: Int): Int = target[state * moves + move]

    /** Returns `true` when [move] is open from [state] and permits transitioning to [to]. */
    fun allows(state: Int, move: Int, to: Int): Boolean {
        val cell = state * moves + move
        val single = target[cell]
        if (single >= 0) return single == to
        if (single != CHOICE) return false
        return bitIsSet(choice, cell * words, to)
    }

    /** Returns `true` when any declared move joins [state] to [to]. */
    fun allows(state: Int, to: Int): Boolean = bitIsSet(reach, state * words, to)

    /** Returns `true` when [move] has at least one legal target from [state]. */
    fun isOpen(state: Int, move: Int): Boolean = target[state * moves + move] != CLOSED

    /** Number of moves open from [state]. */
    fun openMoveCount(state: Int): Int = open[state + 1] - open[state]

    /** Returns the [offset]-th open move index from [state]. */
    fun openMoveAt(state: Int, offset: Int): Int = open[open[state] + offset]

    fun stateIndex(name: String): Int = stateIndexByName[name] ?: CLOSED

    fun moveIndex(name: String): Int = moveIndexByName[name] ?: CLOSED

    fun isEntry(state: Int): Boolean = bitIsSet(entryMask, 0, state)

    fun isFinal(state: Int): Boolean = bitIsSet(finalMask, 0, state)

    fun isInFlight(state: Int): Boolean = bitIsSet(inFlightMask, 0, state)

    fun isTimedMove(move: Int): Boolean = !after[move].isNaN()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Table) return false
        return sameNames(other) && sameTransitions(other) && sameMasks(other)
    }

    private fun sameNames(other: Table): Boolean =
        machineName == other.machineName &&
            stateNames.contentEquals(other.stateNames) &&
            moveNames.contentEquals(other.moveNames)

    private fun sameTransitions(other: Table): Boolean =
        target.contentEquals(other.target) &&
            choice.contentEquals(other.choice) &&
            reach.contentEquals(other.reach) &&
            open.contentEquals(other.open) &&
            doublesEqual(after, other.after)

    private fun sameMasks(other: Table): Boolean =
        entryMask.contentEquals(other.entryMask) &&
            finalMask.contentEquals(other.finalMask) &&
            inFlightMask.contentEquals(other.inFlightMask)

    override fun hashCode(): Int {
        var result = machineName.hashCode()
        result = 31 * result + stateNames.contentHashCode()
        result = 31 * result + moveNames.contentHashCode()
        result = 31 * result + target.contentHashCode()
        result = 31 * result + choice.contentHashCode()
        result = 31 * result + reach.contentHashCode()
        result = 31 * result + open.contentHashCode()
        result = 31 * result + after.contentHashCode()
        result = 31 * result + entryMask.contentHashCode()
        result = 31 * result + finalMask.contentHashCode()
        result = 31 * result + inFlightMask.contentHashCode()
        return result
    }

    companion object {
        const val CLOSED: Int = -1
        const val CHOICE: Int = -2
        const val MAX_CHOICE_CELLS: Int = 16_000_000

        /**
         * Compiles a state machine stored as V3 [dev.shibasis.reaktor.work.graph.Scope] and
         * [dev.shibasis.reaktor.work.graph.TransitionEdge] elements.
         */
        fun read(snapshot: Snapshot, machine: WorkId): Table = compileFromSnapshot(snapshot, machine)
    }
}

internal fun bitIsSet(words: IntArray, base: Int, bit: Int): Boolean =
    ((words[base + (bit ushr 5)] ushr (bit and 31)) and 1) != 0

internal fun setBit(words: IntArray, base: Int, bit: Int) {
    val slot = base + (bit ushr 5)
    words[slot] = words[slot] or (1 shl (bit and 31))
}

private fun doublesEqual(left: DoubleArray, right: DoubleArray): Boolean {
    if (left.size != right.size) return false
    for (index in left.indices) {
        val a = left[index]
        val b = right[index]
        if (a.isNaN() && b.isNaN()) continue
        if (a != b) return false
    }
    return true
}
