package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.setBit

/** Why this table breaks an admission rule of `spec/state.spec.json`, or null when it keeps every rule. */
internal fun Table.admissionRefusal(): String? = when {
    states == 0 -> "has no states"
    states.toLong() * maxOf(moves, 1) * words > Table.MAX_CHOICE_CELLS -> "is past ${Table.MAX_CHOICE_CELLS} words"
    !isShaped() -> "has arrays its shape does not account for"
    !cellsAdmissible() -> "has a cell outside its states or a choice set that does not match its cell"
    !bounded(finalMask, 0) -> "marks a final state past its states"
    (0 until states).any { !stateAdmissible(it) } -> "has a reach set or a final state that its moves contradict"
    else -> null
}

/** True when every array is as long as the shape makes it, so no core reads past one. */
internal fun Table.isShaped(): Boolean {
    val cells = states.toLong() * moves
    return target.size.toLong() == cells &&
        choice.size.toLong() == cells * words &&
        reach.size.toLong() == states.toLong() * words &&
        finalMask.size == words
}

private fun Table.cellsAdmissible(): Boolean = target.indices.all { cell ->
    val value = target[cell]
    val base = cell * words
    value >= Table.CHOICE && value < states && bounded(choice, base) && (value == Table.CHOICE) != isEmpty(choice, base)
}

private fun Table.stateAdmissible(state: Int): Boolean {
    val row = state * moves
    val landed = IntArray(words)
    for (move in 0 until moves) land(target[row + move], (row + move) * words, landed)
    val reachMatches = (0 until words).all { word -> reach[state * words + word] == landed[word] }
    return reachMatches && (!isFinal(state) || (0 until moves).all { target[row + it] == Table.CLOSED })
}

private fun Table.land(cell: Int, choiceBase: Int, landed: IntArray) {
    if (cell >= 0) setBit(landed, 0, cell)
    if (cell != Table.CHOICE) return
    for (word in 0 until words) landed[word] = landed[word] or choice[choiceBase + word]
}

private fun Table.bounded(set: IntArray, base: Int): Boolean {
    val spare = words * Int.SIZE_BITS - states
    return spare == 0 || (set[base + words - 1] ushr (Int.SIZE_BITS - spare)) == 0
}

private fun Table.isEmpty(set: IntArray, base: Int): Boolean = (0 until words).all { set[base + it] == 0 }
