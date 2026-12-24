package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Law
import dev.shibasis.reaktor.work.graph.Listener
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.TransitionEdge
import dev.shibasis.reaktor.work.graph.Witness
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val IN_FLIGHT_RULE: String = "in-flight"
internal const val EXTENT_AFTER: String = "after"
internal const val EXTENT_KIND: String = "kind"
internal const val EXTENT_CHOICE: String = "choice"

/** V3 graph elements representing a [StateMachine] under [machine] Scope. */
data class MachineFragment(
    val machine: WorkId,
    val elements: List<Pair<WorkId, Element>>,
) {
    fun toWriteMap(): Map<WorkId, Element> = LinkedHashMap<WorkId, Element>(elements.size).apply {
        for ((id, element) in elements) put(id, element)
    }
}

/** Record emitted by [drift] when a committed store patch violates a [StateMachine]. */
data class DriftFinding<S : Enum<S>>(
    val id: WorkId,
    val from: S,
    val to: S,
    val move: Move<S>?,
    val revision: Long,
    val verb: String,
)

/**
 * Unfolds this machine into canonical V3 elements: one machine [Scope], child state [Scope]s,
 * move [Subject]s of [Kind.TYPE], [TransitionEdge]s for entries/finals/moves, and in-flight
 * [Proposition]s.
 */
fun <S : Enum<S>> StateMachine<S>.fragment(
    scope: WorkId,
    allocate: () -> WorkId,
): MachineFragment {
    val compiled = table
    val all = allMoves()
    val elements = mutableListOf<Pair<WorkId, Element>>()

    val machineId = allocate()
    elements += machineId to Scope(machineName, scope)
    val stateIds = allocateStateScopes(machineId, states, allocate, elements)
    val moveIds = allocateMoveSubjects(machineId, all, allocate, elements)
    appendStateMarkers(compiled, states, machineId, stateIds, allocate, elements)
    appendMoveEdges(compiled, all, machineId, stateIds, moveIds, allocate, elements)

    return MachineFragment(machineId, elements)
}

/**
 * Builds a V3 admission [Law] that enforces this machine whenever a patch changes the state
 * extracted by [stateOf]. Reads join the patch's read set so freshness (A2) protects them.
 *
 * State changes must name a declared move. Only explicit legacy adapters may opt out with
 * strict = false. Creation and state-preserving metadata updates do not require a move.
 */
fun <S : Enum<S>> StateMachine<S>.law(
    stateOf: (Element) -> S?,
    moveOf: (Patch) -> Move<S>? = { patch -> move(patch.verb) },
    strict: Boolean = true,
): Law = Law { patch, before, after ->
    val move = moveOf(patch)
    patch.writes.keys.firstNotNullOfOrNull { id ->
        val previous = before.read(id)?.let(stateOf)
        val next = after.read(id)?.let(stateOf) ?: return@firstNotNullOfOrNull null
        validateLawWrite(id, patch.verb, move, previous, next, strict)
    }
}

/**
 * Builds a shadow [Listener] that observes committed store transitions and reports violations
 * without refusing patches. Useful for verifying zero unexplained drift before enabling [law].
 */
fun <S : Enum<S>> StateMachine<S>.drift(
    stateOf: (Element) -> S?,
    moveOf: (String) -> Move<S>? = ::move,
    capacity: Int = 4096,
    onEvicted: (WorkId) -> Unit = {},
    report: (DriftFinding<S>) -> Unit,
): Listener {
    require(capacity > 0)
    val lastKnown = LinkedHashMap<WorkId, S>()
    return Listener { _, commit ->
        val verb = commit.entry.transition.verb
        val move = moveOf(verb)
        for (write in commit.entry.writes) {
            val previous = lastKnown.remove(write.id)
            val next = stateOf(write.element) ?: continue
            val evicted = if (lastKnown.size >= capacity) lastKnown.keys.first() else null
            if (evicted != null) lastKnown.remove(evicted)
            lastKnown[write.id] = next
            if (evicted != null) onEvicted(evicted)
            if (previous == null || previous == next) continue
            if (move == null || !allows(previous, move, next)) {
                report(DriftFinding(write.id, previous, next, move, commit.entry.revision, verb))
            }
        }
    }
}

/** A live case projects to a state subject. Its extent and state name come from the same CAS snapshot. */
fun <S : Enum<S>> MachineInstance<S>.runningSubject(scope: WorkId): Subject {
    val at = position.value
    val timer = machine.timedMoveDue(at.state)
    val extent = buildJsonObject {
        put("machine", machine.machineName)
        put("taken", at.taken)
        put("enteredAtMillis", at.enteredAtMillis)
        put("inFlight", at.state in machine.inFlight)
        put("finished", at.state in machine.finals)
        at.by?.let { put("verb", it.name) }
        timer?.let {
            put("timer", it.name)
            put("dueAtMillis", it.deadline(at.enteredAtMillis))
        }
    }
    return Subject(Kind.STATE, at.state.name, Files, "Subject", extent, scope)
}

private fun <S : Enum<S>> StateMachine<S>.validateLawWrite(
    id: WorkId,
    verb: String,
    move: Move<S>?,
    previous: S?,
    next: S,
    strict: Boolean,
): Witness? {
    if (previous == null) {
        return if (table.isEntry(next.ordinal)) {
            null
        } else {
            Witness(
                clause = Clause.VALIDITY,
                predicate = id,
                reason = "$machineName cannot start $id in non-entry state ${next.name}",
            )
        }
    }
    if (previous == next) return null
    if (strict && move == null) {
        return Witness(
            clause = Clause.VALIDITY,
            predicate = id,
            reason = "$machineName declares no move '$verb' to take $id from ${previous.name} to ${next.name}",
        )
    }
    val legal = if (move != null) allows(previous, move, next) else allows(previous, next)
    return if (legal) {
        null
    } else {
        val detail = move?.name ?: verb
        Witness(
            clause = Clause.VALIDITY,
            predicate = id,
            reason = "$machineName refuses $detail on $id from ${previous.name} to ${next.name}",
        )
    }
}

private fun <S : Enum<S>> allocateStateScopes(
    machineId: WorkId,
    states: List<S>,
    allocate: () -> WorkId,
    elements: MutableList<Pair<WorkId, Element>>,
): Array<WorkId> = Array(states.size) { index ->
    val id = allocate()
    elements += id to Scope(states[index].name, machineId)
    id
}

private fun <S : Enum<S>> allocateMoveSubjects(
    machineId: WorkId,
    moves: List<Move<S>>,
    allocate: () -> WorkId,
    elements: MutableList<Pair<WorkId, Element>>,
): Array<WorkId> = Array(moves.size) { index ->
    val move = moves[index]
    val id = allocate()
    elements += id to Subject(
        kind = Kind.TYPE,
        name = move.name,
        vocabulary = Files,
        level = "Subject",
        extent = moveExtent(move),
        scope = machineId,
    )
    id
}

private fun <S : Enum<S>> appendStateMarkers(
    compiled: Table,
    states: List<S>,
    machineId: WorkId,
    stateIds: Array<WorkId>,
    allocate: () -> WorkId,
    elements: MutableList<Pair<WorkId, Element>>,
) {
    for (state in 0 until compiled.states) {
        if (compiled.isEntry(state)) {
            elements += allocate() to TransitionEdge(
                pre = listOf(machineId),
                post = listOf(stateIds[state]),
                trigger = null,
                scope = machineId,
            )
        }
        if (compiled.isFinal(state)) {
            elements += allocate() to TransitionEdge(
                pre = listOf(stateIds[state]),
                post = listOf(machineId),
                trigger = null,
                scope = machineId,
            )
        }
        if (compiled.isInFlight(state)) {
            elements += allocate() to Proposition(
                statement = "${states[state].name} is left within its timeout",
                scope = machineId,
                query = QueryExpr.Rule(IN_FLIGHT_RULE, listOf(stateIds[state])),
            )
        }
    }
}

private fun <S : Enum<S>> appendMoveEdges(
    compiled: Table,
    moves: List<Move<S>>,
    machineId: WorkId,
    stateIds: Array<WorkId>,
    moveIds: Array<WorkId>,
    allocate: () -> WorkId,
    elements: MutableList<Pair<WorkId, Element>>,
) {
    for (move in moves) {
        for (from in 0 until compiled.states) {
            visitTargets(compiled, from, move.index) { to ->
                elements += allocate() to TransitionEdge(
                    pre = listOf(stateIds[from]),
                    post = listOf(stateIds[to]),
                    trigger = moveIds[move.index],
                    scope = machineId,
                )
            }
        }
    }
}

private fun <S : Enum<S>> moveExtent(move: Move<S>): JsonElement? {
    val isChoice = move is Move.Choice<*>
    if (!move.isTimed && !isChoice) return null
    return buildJsonObject {
        if (isChoice) put(EXTENT_KIND, EXTENT_CHOICE)
        if (move.isTimed) put(EXTENT_AFTER, move.afterMillis)
    }
}
