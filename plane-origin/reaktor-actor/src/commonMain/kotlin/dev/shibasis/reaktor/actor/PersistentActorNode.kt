package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.Activity
import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.ShapeAttributes
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.registerConsumer
import dev.shibasis.reaktor.portgraph.port.registerProvider
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.decision
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Witness

enum class ActorExclusionMode {
    /** Store locks the actor record across processes for the entire transition and commits atomically. */
    Exclusive,

    /**
     * Store orders transitions within one process only (e.g. in-memory mutex);
     * cross-process work must be idempotent.
     */
    Local,

    /**
     * Store applies no lock; actor records state-before/state-after decisions and transitions
     * must be safe under concurrency.
     */
    Recorded,
}

interface ActorStateStore<In, State> {
    val exclusionMode: ActorExclusionMode
        get() = ActorExclusionMode.Recorded

    suspend fun <Out> transact(input: In, execute: suspend (State) -> Out): Out
}

abstract class ActorStore<In, State>(
    graph: Graph,
    override val label: String,
) : BasicNode(graph), ActorStateStore<In, State> {
    override val kind = NodeKind.Store
}

/** Sentinel phase for persistent actors that own durable state without a [StateMachine]. */
enum class StatelessPhase {
    Ready,
}

/**
 * Durable actor backed by an [ActorStateStore].
 *
 * Stateful actors host a compiled [StateMachine] and bind every handler to a typed [Move]; the
 * machine judges every move before and after execution with zero allocations on the hot path and
 * refuses illegal moves with a V3 [Refusal]. Actors with no control states use [stateless] and
 * bind plain message names.
 */
private object InternalConstructor

open class PersistentActorNode<In, State, Phase : Enum<Phase>> private constructor(
    graph: Graph,
    id: String,
    label: String,
    val machine: StateMachine<Phase>?,
    private val phaseOf: ((State) -> Phase)?,
    store: (Graph) -> ActorStore<In, State>,
    @Suppress("UNUSED_PARAMETER")
    marker: InternalConstructor,
) : Workflow(
    graph,
    id,
    label,
    NodeKind.Actor,
    actorShapeAttributes(id, machine),
) {
    constructor(
        graph: Graph,
        id: String,
        label: String,
        machine: StateMachine<Phase>,
        phaseOf: (State) -> Phase,
        store: (Graph) -> ActorStore<In, State>,
    ) : this(graph, id, label, machine, phaseOf, store, InternalConstructor)

    constructor(
        graph: Graph,
        id: String,
        label: String,
        storeName: String,
        store: ActorStateStore<In, State>,
        machine: StateMachine<Phase>,
        phaseOf: (State) -> Phase,
    ) : this(
        graph = graph,
        id = id,
        label = label,
        machine = machine,
        phaseOf = phaseOf,
        store = { HeldState(it, storeName, id, store) },
        marker = InternalConstructor,
    )

    private val storeType = Type("actor-state:$id")
    private val stored = childGraph.Node(store)
    private val state = registerConsumer<ActorStateStore<In, State>>(Key("state"), storeType)

    val exclusionMode: ActorExclusionMode
        get() = stored.exclusionMode

    override val shapeAttributes
        get() = super.shapeAttributes + mapOf(
            "stateStore" to stored.label,
            "exclusionMode" to stored.exclusionMode.name,
        )

    init {
        val provider = stored.registerProvider<ActorStateStore<In, State>>(Key("state"), storeType, stored)
        connect(state, provider).getOrThrow()
    }

    /** Registers a machine-checked handler bound to a typed [Move] of [machine]. */
    fun <Out> transition(
        move: Move<Phase>,
        effect: Effect,
        execute: suspend (In, State) -> Out,
    ): Activity<In, Out> {
        val hosted = requireNotNull(machine) {
            "PersistentActorNode '$workflowId' has no StateMachine; use transition(message, effect, execute)"
        }
        val readPhase = requireNotNull(phaseOf)
        val declared = hosted.move(move.name)
        require(declared != null && declared.index == move.index) {
            "Move '${move.name}' does not belong to ${hosted.machineName}"
        }
        return activity(move.name, effect) { input ->
            state.suspended {
                transact(input) { value ->
                    runCheckedMove(hosted, move, readPhase, input, value, execute)
                }
            }
        }
    }

    /** Registers a handler for a [stateless] persistent actor without a [StateMachine]. */
    fun <Out> transition(
        message: String,
        effect: Effect,
        execute: suspend (In, State) -> Out,
    ): Activity<In, Out> {
        check(machine == null) {
            "Actor '$workflowId' hosts ${machine?.machineName}; pass a typed Move instead of message '$message'"
        }
        return activity(message, effect) { input ->
            state.suspended {
                transact(input) { value ->
                    decision("move", message)
                    decision("exclusion-mode", stored.exclusionMode.name)
                    var succeeded = false
                    try {
                        val result = execute(input, value)
                        succeeded = true
                        result
                    } finally {
                        decision("supervision", if (succeeded) "completed" else "failed")
                    }
                }
            }
        }
    }

    private suspend fun <Out> runCheckedMove(
        hosted: StateMachine<Phase>,
        move: Move<Phase>,
        readPhase: (State) -> Phase,
        input: In,
        value: State,
        execute: suspend (In, State) -> Out,
    ): Out {
        val before = readPhase(value)
        val table = hosted.table
        if (!hosted.isOpen(before, move)) {
            throw Refusal(
                Witness(
                    clause = Clause.VALIDITY,
                    reason = "Actor $workflowId (${hosted.machineName}) cannot handle " +
                        "${table.moveNames[move.index]} in ${table.stateNames[before.ordinal]}",
                ),
            )
        }
        decision("machine", hosted.machineName)
        decision("move", table.moveNames[move.index])
        decision("state-before", table.stateNames[before.ordinal])
        decision("exclusion-mode", stored.exclusionMode.name)
        var succeeded = false
        try {
            val result = execute(input, value)
            val after = readPhase(value)
            if (!hosted.allows(before, move, after)) {
                throw Refusal(
                    Witness(
                        clause = Clause.VALIDITY,
                        reason = "Actor $workflowId (${hosted.machineName}) cannot enter " +
                            "${table.stateNames[after.ordinal]} from ${table.stateNames[before.ordinal]} " +
                            "via ${table.moveNames[move.index]}",
                    ),
                )
            }
            decision("state-after", table.stateNames[after.ordinal])
            succeeded = true
            return result
        } finally {
            decision("supervision", if (succeeded) "completed" else "failed")
        }
    }

    companion object {
        /** Creates a persistent actor without a control-state machine (keeping plain message names). */
        fun <In, State> stateless(
            graph: Graph,
            id: String,
            label: String,
            storeName: String,
            store: ActorStateStore<In, State>,
        ): PersistentActorNode<In, State, StatelessPhase> = PersistentActorNode(
            graph = graph,
            id = id,
            label = label,
            machine = null,
            phaseOf = null,
            store = { HeldState(it, storeName, id, store) },
            marker = InternalConstructor,
        )
    }
}

private fun actorShapeAttributes(
    id: String,
    machine: StateMachine<*>?,
): Map<String, String> = buildMap {
    put("actor", id)
    if (machine != null) {
        val table = machine.table
        put("machine", machine.machineName)
        put("states", table.stateNames.joinToString(","))
        put("moves", table.moveNames.joinToString(","))
    }
}

private class HeldState<In, State>(
    graph: Graph,
    label: String,
    private val actor: String,
    private val held: ActorStateStore<In, State>,
) : ActorStore<In, State>(graph, label), ShapeAttributes {
    override val exclusionMode: ActorExclusionMode
        get() = held.exclusionMode

    override val shapeAttributes
        get() = mapOf(
            "actorState" to actor,
            "exclusionMode" to held.exclusionMode.name,
        )

    override suspend fun <Out> transact(input: In, execute: suspend (State) -> Out): Out =
        held.transact(input, execute)
}
