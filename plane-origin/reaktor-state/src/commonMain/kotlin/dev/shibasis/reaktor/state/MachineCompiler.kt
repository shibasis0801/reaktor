package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.TransitionEdge
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

internal data class MoveSpec(
    val index: Int,
    val name: String,
    val isChoice: Boolean,
    val afterMillis: Double,
    val edges: List<Pair<Int, Int>>,
)

internal data class MachineDefinition(
    val name: String,
    val stateNames: Array<String>,
    val entries: IntArray,
    val finals: IntArray,
    val inFlight: IntArray,
    val moves: List<MoveSpec>,
)

internal fun compileMachine(definition: MachineDefinition): Table {
    val stateCount = definition.stateNames.size
    val moveCount = definition.moves.size
    require(stateCount > 0) { "${definition.name} must declare at least one state" }
    val words = (stateCount + 31) ushr 5
    validateBounds(definition.name, stateCount, moveCount, words)

    val entryMask = buildStateMask(definition.name, "entry", stateCount, words, definition.entries)
    val finalMask = buildStateMask(definition.name, "final", stateCount, words, definition.finals)
    val inFlightMask = buildStateMask(definition.name, "in-flight", stateCount, words, definition.inFlight)
    require(definition.entries.isNotEmpty()) { "${definition.name} must declare at least one entry state" }

    val cellCount = stateCount * moveCount
    val target = IntArray(cellCount) { Table.CLOSED }
    val choice = IntArray(cellCount * words)
    val reach = IntArray(stateCount * words)
    val after = DoubleArray(moveCount) { Double.NaN }
    val moveNames = Array(moveCount) { index -> definition.moves[index].name }

    populateEdges(definition, stateCount, moveCount, words, finalMask, target, choice, reach, after)
    validateInFlightExits(definition, stateCount, moveCount, inFlightMask, target, after)
    val open = buildOpenIndex(stateCount, moveCount, target)

    return Table(
        machineName = definition.name,
        stateNames = definition.stateNames.copyOf(),
        moveNames = moveNames,
        target = target,
        choice = choice,
        reach = reach,
        open = open,
        after = after,
        entryMask = entryMask,
        finalMask = finalMask,
        inFlightMask = inFlightMask,
    )
}

private fun validateBounds(name: String, stateCount: Int, moveCount: Int, words: Int) {
    val cells = stateCount.toLong() * moveCount.toLong()
    val choiceWords = cells * words.toLong()
    require(cells <= Int.MAX_VALUE && choiceWords <= Table.MAX_CHOICE_CELLS) {
        "$name exceeds table bounds ($stateCount states x $moveCount moves x $words words = $choiceWords)"
    }
}

private fun buildStateMask(
    machineName: String,
    role: String,
    stateCount: Int,
    words: Int,
    indices: IntArray,
): IntArray {
    val mask = IntArray(words)
    for (index in indices) {
        require(index in 0 until stateCount) {
            "$machineName declares $role state index $index outside 0..${stateCount - 1}"
        }
        setBit(mask, 0, index)
    }
    return mask
}

private fun populateEdges(
    definition: MachineDefinition,
    stateCount: Int,
    moveCount: Int,
    words: Int,
    finalMask: IntArray,
    target: IntArray,
    choice: IntArray,
    reach: IntArray,
    after: DoubleArray,
) {
    for (move in definition.moves) {
        after[move.index] = move.afterMillis
        for ((from, to) in move.edges) {
            require(from in 0 until stateCount && to in 0 until stateCount) {
                "${definition.name}.${move.name} references invalid state index ($from -> $to)"
            }
            require(!bitIsSet(finalMask, 0, from)) {
                "${definition.name}.${move.name} leaves final state ${definition.stateNames[from]}"
            }
            val cell = from * moveCount + move.index
            if (move.isChoice) {
                target[cell] = Table.CHOICE
                setBit(choice, cell * words, to)
            } else {
                val existing = target[cell]
                require(existing == Table.CLOSED || existing == to) {
                    val existingName = definition.stateNames[existing]
                    val nextName = definition.stateNames[to]
                    val fromName = definition.stateNames[from]
                    "${definition.name}.${move.name} is a Move.To from $fromName with two targets: $existingName and $nextName"
                }
                target[cell] = to
            }
            setBit(reach, from * words, to)
        }
    }
}

private fun validateInFlightExits(
    definition: MachineDefinition,
    stateCount: Int,
    moveCount: Int,
    inFlightMask: IntArray,
    target: IntArray,
    after: DoubleArray,
) {
    for (state in 0 until stateCount) {
        if (!bitIsSet(inFlightMask, 0, state)) continue
        var hasTimedExit = false
        for (move in 0 until moveCount) {
            if (!after[move].isNaN() && target[state * moveCount + move] != Table.CLOSED) {
                hasTimedExit = true
                break
            }
        }
        require(hasTimedExit) {
            "${definition.name} declares in-flight state ${definition.stateNames[state]} without a timed exit (rule M6)"
        }
    }
}

private fun buildOpenIndex(stateCount: Int, moveCount: Int, target: IntArray): IntArray {
    var totalOpen = 0
    for (cell in target) {
        if (cell != Table.CLOSED) totalOpen++
    }
    val open = IntArray(stateCount + 1 + totalOpen)
    var cursor = stateCount + 1
    for (state in 0 until stateCount) {
        open[state] = cursor
        val row = state * moveCount
        for (move in 0 until moveCount) {
            if (target[row + move] != Table.CLOSED) {
                open[cursor++] = move
            }
        }
    }
    open[stateCount] = cursor
    return open
}

internal fun compileFromSnapshot(snapshot: Snapshot, machine: WorkId): Table {
    val machineScope = snapshot[machine] as? Scope
        ?: throw IllegalArgumentException("$machine is not a machine Scope")
    val stateScopes = snapshot.all<Scope>()
        .filter { (_, scope) -> scope.parent == machine }
        .sortedBy { (id, _) -> id.slot }
        .toList()
    val moveSubjects = snapshot.all<Subject>()
        .filter { (_, subject) -> subject.scope == machine && subject.kind == Kind.TYPE }
        .sortedBy { (id, _) -> id.slot }
        .toList()

    val stateIndexById = stateScopes.mapIndexed { index, (id, _) -> id to index }.toMap()
    val moveIndexById = moveSubjects.mapIndexed { index, (id, _) -> id to index }.toMap()
    val parsed = collectTransitions(
        snapshot = snapshot,
        machine = machine,
        machineName = machineScope.name,
        stateIndexById = stateIndexById,
        moveIndexById = moveIndexById,
        moveCount = moveSubjects.size,
    )
    val inFlight = collectInFlightStates(snapshot, machine, stateIndexById)
    val moveSpecs = buildMoveSpecs(moveSubjects, parsed.edgesByMove)

    return compileMachine(
        MachineDefinition(
            name = machineScope.name,
            stateNames = Array(stateScopes.size) { index -> stateScopes[index].second.name },
            entries = parsed.entries.toIntArray(),
            finals = parsed.finals.toIntArray(),
            inFlight = inFlight.toIntArray(),
            moves = moveSpecs,
        ),
    )
}

private class ParsedTransitions(
    val entries: List<Int>,
    val finals: List<Int>,
    val edgesByMove: Array<MutableList<Pair<Int, Int>>>,
)

private fun collectTransitions(
    snapshot: Snapshot,
    machine: WorkId,
    machineName: String,
    stateIndexById: Map<WorkId, Int>,
    moveIndexById: Map<WorkId, Int>,
    moveCount: Int,
): ParsedTransitions {
    val entries = mutableListOf<Int>()
    val finals = mutableListOf<Int>()
    val edgesByMove = Array(moveCount) { mutableListOf<Pair<Int, Int>>() }
    val transitions = snapshot.all<TransitionEdge>()
        .filter { (_, edge) -> edge.scope == machine }
        .sortedBy { (id, _) -> id.slot }
        .map { it.second }

    for (edge in transitions) {
        require(edge.pre.size == 1 && edge.post.size == 1) {
            "$machineName has a multi-end transition edge not yet supported by flat tables (rule M1)"
        }
        val fromId = edge.pre[0]
        val toId = edge.post[0]
        val triggerId = edge.trigger
        when {
            triggerId == null && fromId == machine -> {
                val targetIndex = requireNotNull(stateIndexById[toId]) {
                    "$machineName entry points outside machine"
                }
                entries += targetIndex
            }

            triggerId == null && toId == machine -> {
                val sourceIndex = requireNotNull(stateIndexById[fromId]) {
                    "$machineName final comes from outside machine"
                }
                finals += sourceIndex
            }

            else -> {
                val moveIndex = requireNotNull(triggerId?.let(moveIndexById::get)) {
                    "$machineName transition references unknown trigger $triggerId"
                }
                val fromIndex = requireNotNull(stateIndexById[fromId]) {
                    "$machineName transition references unknown source $fromId"
                }
                val toIndex = requireNotNull(stateIndexById[toId]) {
                    "$machineName transition references unknown target $toId"
                }
                edgesByMove[moveIndex] += fromIndex to toIndex
            }
        }
    }
    return ParsedTransitions(entries, finals, edgesByMove)
}

private fun collectInFlightStates(
    snapshot: Snapshot,
    machine: WorkId,
    stateIndexById: Map<WorkId, Int>,
): List<Int> = snapshot.all<Proposition>()
    .filter { (_, prop) -> prop.scope == machine }
    .mapNotNull { (_, prop) ->
        val rule = prop.query as? QueryExpr.Rule ?: return@mapNotNull null
        if (rule.name != IN_FLIGHT_RULE) return@mapNotNull null
        rule.subjects.firstOrNull()?.let(stateIndexById::get)
    }
    .toList()

private fun buildMoveSpecs(
    moveSubjects: List<Pair<WorkId, Subject>>,
    edgesByMove: Array<MutableList<Pair<Int, Int>>>,
): List<MoveSpec> = moveSubjects.mapIndexed { index, (_, subject) ->
    val extent = subject.extent as? JsonObject
    val afterMillis = (extent?.get(EXTENT_AFTER) as? JsonPrimitive)?.doubleOrNull ?: Double.NaN
    val declaredChoice = (extent?.get(EXTENT_KIND) as? JsonPrimitive)?.content == EXTENT_CHOICE
    val edges = edgesByMove[index]
    val inferredChoice = edges.groupBy { it.first }.any { (_, list) -> list.map { it.second }.distinct().size > 1 }
    MoveSpec(
        index = index,
        name = subject.name,
        isChoice = declaredChoice || inferredChoice,
        afterMillis = afterMillis,
        edges = edges,
    )
}
