package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.state.kernel.StateKernel
import dev.shibasis.reaktor.state.kernel.Transitions
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Witness
import kotlin.time.Duration

/**
 * Declarative control-state machine backed by V3 graph semantics and compiled into a flat [Table].
 *
 * Subclasses declare moves via `by move(...)` property delegates. On first use, the declaration
 * compiles once into an immutable [Table]; further move registration is refused so a machine can
 * never compile half-declared.
 *
 * Use [StateMachine] for control-flow lifecycles (actors, release rungs, graph nodes, durable
 * workflows). Pair with Kotlin `sealed interface` ADTs in hosts for typed payload/extended state.
 *
 * Every move the machine checks runs on the [StateKernel] core [kernelBackend] selects: the pure Kotlin
 * table, or the C++23 one in `libreaktor_state` where it loads. Both answer every move alike.
 */
abstract class StateMachine<S : Enum<S>>(
    val states: List<S>,
    val entry: Set<S>,
    val finals: Set<S> = emptySet(),
    val inFlight: Set<S> = emptySet(),
    name: String? = null,
    val kernelBackend: KernelBackend = KernelBackend.Auto,
) {
    val machineName: String = name ?: this::class.simpleName ?: "StateMachine"

    private val registeredMoves = mutableListOf<Move<S>>()
    private val moveSpecs = mutableListOf<MoveSpec>()
    private val compiled: Lazy<CompiledMachine<S>> = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        compileStateMachine(machineName, states, entry, finals, inFlight, moveSpecs, registeredMoves)
    }
    private val bound: Lazy<Transitions> = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        StateKernel.select(kernelBackend).load(table)
    }

    init {
        require(states.isNotEmpty()) { "$machineName must declare at least one state" }
        states.forEachIndexed { index, state ->
            require(state.ordinal == index) {
                "$machineName requires states in enum ordinal order " +
                    "(expected $index for ${state.name}, got ${state.ordinal})"
            }
        }
    }

    /**
     * Immutable compiled table for this machine, compiled once on first access. Compilation is
     * synchronized, so threads racing the first access share one table and its move indexes.
     */
    val table: Table
        get() = compiled.value.table

    /** [table] bound to the kernel core [kernelBackend] selects, loaded once on first use. */
    val transitions: Transitions
        get() = bound.value

    protected fun move(
        from: S,
        into: S,
        after: Duration? = null,
    ): MoveDelegate<S, Move.To<S>> = declareTo(listOf(from.ordinal to into.ordinal), after)

    protected fun move(
        from: Set<S>,
        into: S,
        after: Duration? = null,
    ): MoveDelegate<S, Move.To<S>> = declareTo(from.map { it.ordinal to into.ordinal }, after)

    protected fun move(
        vararg pairs: Pair<S, S>,
        after: Duration? = null,
    ): MoveDelegate<S, Move.To<S>> = declareTo(
        pairs.map { (source, target) ->
            source.ordinal to target.ordinal
        },
        after,
    )

    protected fun move(
        from: S,
        into: Set<S>,
        after: Duration? = null,
    ): MoveDelegate<S, Move.Choice<S>> = declareChoice(listOf(from to into), after)

    protected fun move(
        from: Set<S>,
        into: Set<S>,
        after: Duration? = null,
    ): MoveDelegate<S, Move.Choice<S>> = declareChoice(from.map { source -> source to into }, after)

    protected fun choice(
        vararg branches: Pair<S, Set<S>>,
        after: Duration? = null,
    ): MoveDelegate<S, Move.Choice<S>> = declareChoice(branches.toList(), after)

    /** Returns the next state for a deterministic [Move.To], or `null` when not open from [from]. */
    fun next(from: S, move: Move.To<S>): S? {
        if (!owns(move)) return null
        val index = transitions.step(from.ordinal, move.index)
        return if (index >= 0) states[index] else null
    }

    /** Returns [into] when [move] allows transitioning from [from] to [into], or `null` otherwise. */
    fun next(from: S, move: Move.Choice<S>, into: S): S? =
        if (owns(move) && transitions.step(from.ordinal, move.index, into.ordinal) >= 0) into else null

    /** Advances [from] via deterministic [move], throwing V3 [Refusal] with a `VALIDITY` witness if illegal. */
    fun step(from: S, move: Move.To<S>): S = next(from, move) ?: throw Refusal(
        Witness(
            clause = Clause.VALIDITY,
            reason = "$machineName cannot take ${move.name} from ${from.name}",
        ),
    )

    /** Advances [from] to [into] via branching [move], throwing V3 [Refusal] if illegal. */
    fun step(from: S, move: Move.Choice<S>, into: S): S = next(from, move, into) ?: throw Refusal(
        Witness(
            clause = Clause.VALIDITY,
            reason = "$machineName cannot take ${move.name} from ${from.name} to ${into.name}",
        ),
    )

    /** Returns `true` when [move] permits transitioning from [from] to [to]. */
    fun allows(from: S, move: Move<S>, to: S): Boolean =
        owns(move) && transitions.allows(from.ordinal, move.index, to.ordinal)

    /** Returns `true` when any move permits transitioning from [from] to [to]. */
    fun allows(from: S, to: S): Boolean = transitions.reaches(from.ordinal, to.ordinal)

    /** Returns `true` when [move] has at least one open target from [from]. */
    fun isOpen(from: S, move: Move<S>): Boolean =
        owns(move) && transitions.next(from.ordinal, move.index) != Table.CLOSED

    private fun owns(move: Move<S>): Boolean = allMoves().getOrNull(move.index) === move

    /** Returns the precomputed immutable list of moves open from [from] without allocating. */
    fun moves(from: S): List<Move<S>> = compiled.value.openMoves[from.ordinal]

    /** Looks up a declared move by its property name for patches, stored data, or wire inputs. */
    fun move(name: String): Move<S>? = compiled.value.movesByName[name]

    /** Returns all moves declared on this machine in declaration order. */
    fun allMoves(): List<Move<S>> = compiled.value.moves

    private fun declareTo(
        edges: List<Pair<Int, Int>>,
        after: Duration?,
    ): MoveDelegate<S, Move.To<S>> = MoveDelegate { moveName ->
        validateRegistration(machineName, compiled.isInitialized(), registeredMoves, moveName)
        require(edges.isNotEmpty()) { "$machineName.$moveName must declare at least one edge" }
        val delayMillis = positiveDelayMillis(machineName, moveName, after)
        val index = registeredMoves.size
        Move.To<S>(index, moveName, delayMillis).also { move ->
            registeredMoves += move
            moveSpecs += MoveSpec(index, moveName, isChoice = false, afterMillis = delayMillis, edges = edges)
        }
    }

    private fun declareChoice(
        branches: List<Pair<S, Set<S>>>,
        after: Duration?,
    ): MoveDelegate<S, Move.Choice<S>> = MoveDelegate { moveName ->
        validateRegistration(machineName, compiled.isInitialized(), registeredMoves, moveName)
        val edges = expandChoiceEdges(machineName, moveName, branches)
        val delayMillis = positiveDelayMillis(machineName, moveName, after)
        val index = registeredMoves.size
        Move.Choice<S>(index, moveName, delayMillis).also { move ->
            registeredMoves += move
            moveSpecs += MoveSpec(index, moveName, isChoice = true, afterMillis = delayMillis, edges = edges)
        }
    }
}

private class CompiledMachine<S : Enum<S>>(
    val table: Table,
    val openMoves: Array<List<Move<S>>>,
    val movesByName: Map<String, Move<S>>,
    val moves: List<Move<S>>,
)

private fun <S : Enum<S>> compileStateMachine(
    machineName: String,
    states: List<S>,
    entry: Set<S>,
    finals: Set<S>,
    inFlight: Set<S>,
    moveSpecs: List<MoveSpec>,
    registeredMoves: List<Move<S>>,
): CompiledMachine<S> {
    val definition = MachineDefinition(
        name = machineName,
        stateNames = Array(states.size) { index -> states[index].name },
        entries = entry.map { it.ordinal }.sorted().toIntArray(),
        finals = finals.map { it.ordinal }.sorted().toIntArray(),
        inFlight = inFlight.map { it.ordinal }.sorted().toIntArray(),
        moves = moveSpecs.toList(),
    )
    val built = compileMachine(definition)
    val moves = registeredMoves.toList()
    val byState = Array(states.size) { stateIndex ->
        val count = built.openMoveCount(stateIndex)
        if (count == 0) emptyList() else List(count) { offset -> moves[built.openMoveAt(stateIndex, offset)] }
    }
    return CompiledMachine(built, byState, moves.associateBy { it.name }, moves)
}

private fun <S : Enum<S>> expandChoiceEdges(
    machineName: String,
    moveName: String,
    branches: List<Pair<S, Set<S>>>,
): List<Pair<Int, Int>> {
    require(branches.isNotEmpty()) { "$machineName.$moveName requires non-empty source and target sets" }
    return buildList {
        for ((source, targets) in branches) {
            require(targets.isNotEmpty()) { "$machineName.$moveName requires non-empty targets for ${source.name}" }
            for (target in targets) {
                add(source.ordinal to target.ordinal)
            }
        }
    }
}

private fun <S : Enum<S>> validateRegistration(
    machineName: String,
    alreadyCompiled: Boolean,
    registeredMoves: List<Move<S>>,
    moveName: String,
) {
    check(!alreadyCompiled) {
        "$machineName cannot register move '$moveName' after its table has been compiled"
    }
    require(registeredMoves.none { it.name == moveName }) {
        "$machineName already declares a move named '$moveName'"
    }
}

private fun positiveDelayMillis(
    machineName: String,
    moveName: String,
    after: Duration?,
): Double {
    if (after == null) return Double.NaN
    val millis = after.inWholeMilliseconds.toDouble()
    require(millis > 0.0) { "$machineName.$moveName timed delay must be positive (got $after)" }
    return millis
}
