package dev.shibasis.reaktor.state

/** One directed step along a shortest path discovered by [explore]. */
data class MoveStep<S : Enum<S>>(
    val from: S,
    val move: Move<S>,
    val to: S,
)

/**
 * Exhaustive breadth-first simulation results for a [StateMachine].
 *
 * Every machine should assert [isValid] (via [assertValid]) in a unit test so unreachable states,
 * unintentional non-final dead ends and live-locks are caught at build time.
 *
 * [cannotFinish] holds the reachable states from which no final state can ever be reached — a
 * cycle that spins forever, or a dead end. A machine that declares no finals makes no promise to
 * finish, so it is empty for one.
 */
data class Exploration<S : Enum<S>>(
    val machineName: String,
    val unreachable: Set<S>,
    val sinks: Set<S>,
    val untimedInFlight: Set<S>,
    val paths: Map<S, List<MoveStep<S>>>,
    val cannotFinish: Set<S> = emptySet(),
) {
    val isValid: Boolean
        get() = unreachable.isEmpty() && sinks.isEmpty() && untimedInFlight.isEmpty() && cannotFinish.isEmpty()

    fun shortestPath(to: S): List<MoveStep<S>>? = paths[to]

    fun findings(): List<String> = buildList {
        if (unreachable.isNotEmpty()) {
            add("$machineName has unreachable states: ${unreachable.joinToString(", ") { it.name }}")
        }
        if (sinks.isNotEmpty()) {
            add("$machineName has non-final sink states: ${sinks.joinToString(", ") { it.name }}")
        }
        if (untimedInFlight.isNotEmpty()) {
            add("$machineName has untimed in-flight states: ${untimedInFlight.joinToString(", ") { it.name }}")
        }
        if (cannotFinish.isNotEmpty()) {
            add("$machineName can never finish from: ${cannotFinish.joinToString(", ") { it.name }}")
        }
    }
}

/** Explores every reachable state breadth-first from [StateMachine.entry] and builds shortest paths. */
fun <S : Enum<S>> StateMachine<S>.explore(): Exploration<S> {
    val compiled = table
    val visited = BooleanArray(compiled.states)
    val paths = collectShortestPaths(compiled, visited)
    return buildExploration(compiled, visited, paths)
}

/** Runs [explore] and throws [IllegalStateException] if any reachability or liveness finding exists. */
fun <S : Enum<S>> StateMachine<S>.assertValid(): Exploration<S> {
    val result = explore()
    check(result.isValid) { result.findings().joinToString("\n") }
    return result
}

private fun <S : Enum<S>> StateMachine<S>.collectShortestPaths(
    compiled: Table,
    visited: BooleanArray,
): Map<S, List<MoveStep<S>>> {
    val all = allMoves()
    val paths = LinkedHashMap<S, List<MoveStep<S>>>()
    val queue = ArrayDeque<Int>()
    for (state in 0 until compiled.states) {
        if (!compiled.isEntry(state)) continue
        visited[state] = true
        paths[states[state]] = emptyList()
        queue.addLast(state)
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        val currentPath = paths.getValue(states[current])
        for (offset in 0 until compiled.openMoveCount(current)) {
            val moveIndex = compiled.openMoveAt(current, offset)
            visitTargets(compiled, current, moveIndex) { next ->
                if (!visited[next]) {
                    visited[next] = true
                    paths[states[next]] = currentPath + MoveStep(states[current], all[moveIndex], states[next])
                    queue.addLast(next)
                }
            }
        }
    }
    return paths
}

private fun <S : Enum<S>> StateMachine<S>.buildExploration(
    compiled: Table,
    visited: BooleanArray,
    paths: Map<S, List<MoveStep<S>>>,
): Exploration<S> {
    val unreachable = LinkedHashSet<S>()
    val sinks = LinkedHashSet<S>()
    val untimedInFlight = LinkedHashSet<S>()
    for (state in 0 until compiled.states) {
        val enumState = states[state]
        if (!visited[state]) {
            unreachable += enumState
            continue
        }
        if (!compiled.isFinal(state) && compiled.openMoveCount(state) == 0) sinks += enumState
        if (compiled.isInFlight(state) && !hasTimedExit(compiled, state)) untimedInFlight += enumState
    }
    return Exploration(
        machineName = machineName,
        unreachable = unreachable,
        sinks = sinks,
        untimedInFlight = untimedInFlight,
        paths = paths,
        cannotFinish = cannotFinish(compiled, visited),
    )
}

private fun <S : Enum<S>> StateMachine<S>.cannotFinish(compiled: Table, visited: BooleanArray): Set<S> {
    if (finals.isEmpty()) return emptySet()
    val finishes = statesThatReachAFinal(compiled)
    return (0 until compiled.states)
        .filter { visited[it] && !finishes[it] }
        .mapTo(LinkedHashSet()) { states[it] }
}

/** Backwards fixpoint over the reach relation: a state finishes when it is final or steps to one that does. */
private fun statesThatReachAFinal(compiled: Table): BooleanArray {
    val finishes = BooleanArray(compiled.states) { compiled.isFinal(it) }
    do {
        val grew = markFinishers(compiled, finishes)
    } while (grew)
    return finishes
}

private fun markFinishers(compiled: Table, finishes: BooleanArray): Boolean {
    var grew = false
    for (from in 0 until compiled.states) {
        if (!finishes[from] && stepsIntoAFinisher(compiled, finishes, from)) {
            finishes[from] = true
            grew = true
        }
    }
    return grew
}

private fun stepsIntoAFinisher(compiled: Table, finishes: BooleanArray, from: Int): Boolean =
    (0 until compiled.states).any { to -> finishes[to] && compiled.allows(from, to) }

private fun hasTimedExit(compiled: Table, state: Int): Boolean {
    val count = compiled.openMoveCount(state)
    for (offset in 0 until count) {
        if (compiled.isTimedMove(compiled.openMoveAt(state, offset))) return true
    }
    return false
}

internal inline fun visitTargets(compiled: Table, state: Int, move: Int, visit: (Int) -> Unit) {
    val single = compiled.next(state, move)
    if (single >= 0) {
        visit(single)
        return
    }
    if (single != Table.CHOICE) return
    val base = (state * compiled.moves + move) * compiled.words
    for (to in 0 until compiled.states) {
        if (bitIsSet(compiled.choice, base, to)) visit(to)
    }
}
