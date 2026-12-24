package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.GoldenVector
import dev.shibasis.reaktor.core.backend.GoldenVectors
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.lifecycle.InertialPhase
import dev.shibasis.reaktor.state.lifecycle.InertialSignal

/** Answers `parity/vectors.txt` rows the way `ParityCli` answers them through the C11 ABI. */
internal class StateParityLanguage(vectors: GoldenVectors) {
    private val tables: Map<String, Table> = vectors.rows
        .filter { it.operation == "table" }
        .associate { row -> row.words[1] to fixture(row.words) }
    private val loaded = mutableMapOf<Pair<StateKernel, String>, Transitions>()

    fun answer(kernel: StateKernel, row: GoldenVector): String = try {
        when (row.operation) {
            "table" -> admission(kernel, tables.getValue(row.words[1]))
            "inertial" -> inertial(kernel, row.words.drop(1).map(::index))
            else -> query(transitions(kernel, row.words[1]), row.operation, row.words.drop(2).map(::index))
        }
    } catch (_: IllegalArgumentException) {
        "invalid"
    }

    private fun transitions(kernel: StateKernel, name: String): Transitions =
        loaded.getOrPut(kernel to name) { kernel.load(tables.getValue(name)) }
}

private fun admission(kernel: StateKernel, table: Table): String {
    kernel.load(table)
    return "ok"
}

private fun inertial(kernel: StateKernel, codes: List<Int>): String {
    val phase = requireNotNull(InertialPhase.entries.getOrNull(codes[0])) { "No phase has code ${codes[0]}" }
    val signal = requireNotNull(InertialSignal.entries.getOrNull(codes[1])) { "No signal has code ${codes[1]}" }
    return kernel.inertialStep(phase, signal)?.ordinal?.toString() ?: "rejected"
}

private fun query(transitions: Transitions, operation: String, at: List<Int>): String = when (operation) {
    "next" -> transitions.next(at[0], at[1]).toString()
    "allows" -> transitions.allows(at[0], at[1], at[2]).bit()
    "reaches" -> transitions.reaches(at[0], at[1]).bit()
    "step" -> transitions.step(at[0], at[1], at[2]).takeIf { it >= 0 }?.toString() ?: "rejected"
    else -> transitions.isFinal(at[0]).bit()
}

private fun Boolean.bit(): String = if (this) "1" else "0"

private fun index(word: String): Int = if (word == "any") Transitions.ANY else word.toLong().toInt()

private fun fixture(words: List<String>): Table {
    val states = words[2].toInt()
    val moves = words[3].toInt()
    val bits = (states + Int.SIZE_BITS - 1) / Int.SIZE_BITS
    return Table(
        machineName = words[1],
        stateNames = Array(states) { "s$it" },
        moveNames = Array(moves) { "m$it" },
        target = dense(words[4]),
        choice = sparse(words[5], states.toLong() * moves * bits),
        reach = sparse(words[6], states.toLong() * bits),
        open = IntArray(states + 1),
        after = DoubleArray(moves) { Double.NaN },
        entryMask = IntArray(bits),
        finalMask = sparse(words[7], bits.toLong()),
        inFlightMask = IntArray(bits),
    )
}

private fun dense(word: String): IntArray =
    if (word == "-" || word == "null") IntArray(0) else word.split(',').map(String::toInt).toIntArray()

private fun sparse(word: String, length: Long): IntArray {
    if (word == "null") return IntArray(0)
    val set = IntArray(length.toInt())
    if (word == "-") return set
    for (entry in word.split(',')) {
        set[entry.substringBefore('=').toInt()] = entry.substringAfter('=').toLong(radix = 16).toInt()
    }
    return set
}
