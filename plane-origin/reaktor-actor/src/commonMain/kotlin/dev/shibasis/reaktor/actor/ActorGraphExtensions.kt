package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.tree
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.portgraph.port.PortDelegate
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.flattenedValues
import dev.shibasis.reaktor.portgraph.port.registerConsumer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

val Graph.actors: List<ActorNode<*>>
    get() = nodes.filterIsInstance<ActorNode<*>>()

/** Call from the host before closing the graph. Every actor begins its drain in the same shutdown window. */
suspend fun Graph.drainActors(within: Duration = 5.seconds) {
    val mode = StopMode.Drain(within)
    val hosted = tree().flatMap { it.actors }.distinct()
    coroutineScope {
        for (actor in hosted) {
            launch(start = CoroutineStart.UNDISPATCHED) { actor.stop(mode) }
        }
    }
}

@Suppress("UNCHECKED_CAST")
fun <M : Any> Graph.findActorNode(key: ActorKey<M>): ActorNode<M>? =
    node(key.nodeId)
        ?.also { node ->
            require(node is ActorNode<*>) {
                "Actor key '${key.qualifiedName}' resolved to non-actor node ${node::class.simpleName}."
            }
            require(node.key == key) {
                "Actor key '${key.qualifiedName}' resolved to actor key '${node.key.qualifiedName}'."
            }
        } as? ActorNode<M>

inline fun <M : Any, reified A : ActorNode<M>> Graph.findActor(key: ActorKey<M>): A? {
    val actor = findActorNode(key) ?: return null
    require(actor is A) {
        "Actor '${key.qualifiedName}' resolved to ${actor::class.simpleName}, expected ${A::class.simpleName}."
    }
    return actor
}

inline fun <M : Any, reified A : ActorNode<M>> Graph.provides(
    key: ActorKey<M>,
    create: (Graph) -> A,
): A {
    findActor<M, A>(key)?.let { return it }

    val actor = create(this)
    require(actor.key == key) {
        "Actor '${actor.key.qualifiedName}' cannot be provided for key '${key.qualifiedName}'."
    }
    attach(actor)
    return actor
}

inline fun <M : Any, reified A : ActorNode<M>> PortCapability.consumes(
    key: ActorKey<M>,
) = PropertyDelegateProvider<PortCapability, PortDelegate<ConsumerPort<A>>> { thisRef, _ ->
    val port = thisRef.registerConsumer<A>(
        key = Key(key.qualifiedName),
        type = Type.create(A::class),
    )
    ReadOnlyProperty { _, _ -> port }
}

/**
 * Static ask-cycle detector over wired actor consumer ports (Paper rule:no-ask-cycles / Step S4).
 * Returns every elementary cycle of actor addresses where each actor holds a wired consumer port
 * pointing to the next actor in the cycle.
 */
fun Graph.findActorPortCycles(): List<List<ActorAddress>> {
    val graphActors = tree().flatMap { it.actors }.distinct()
    if (graphActors.isEmpty()) return emptyList()

    val actorSet = graphActors.toSet()
    val adjacency = LinkedHashMap<ActorNode<*>, List<ActorNode<*>>>(graphActors.size)
    for (actor in graphActors) {
        val targets = mutableListOf<ActorNode<*>>()
        for (port in actor.consumerPorts.flattenedValues()) {
            val target = port.impl
            if (target is ActorNode<*> && target in actorSet) {
                targets.add(target)
            }
        }
        adjacency[actor] = targets
    }

    val color = HashMap<ActorNode<*>, Int>(graphActors.size) // 0=unvisited, 1=visiting, 2=done
    val stack = ArrayList<ActorNode<*>>()
    val cycles = mutableListOf<List<ActorAddress>>()
    val seenCanonical = HashSet<List<ActorAddress>>()

    fun dfs(current: ActorNode<*>) {
        color[current] = 1
        stack.add(current)
        for (next in adjacency[current].orEmpty()) {
            when (color[next] ?: 0) {
                1 -> {
                    val idx = stack.indexOf(next)
                    if (idx >= 0) {
                        val cycle = stack.subList(idx, stack.size).map { it.address } + next.address
                        val canonical = canonicalCycle(cycle)
                        if (seenCanonical.add(canonical)) {
                            cycles.add(cycle)
                        }
                    }
                }
                0 -> dfs(next)
            }
        }
        stack.removeAt(stack.lastIndex)
        color[current] = 2
    }

    for (actor in graphActors) {
        if ((color[actor] ?: 0) == 0) {
            dfs(actor)
        }
    }
    return cycles
}

private fun canonicalCycle(cycle: List<ActorAddress>): List<ActorAddress> {
    if (cycle.size <= 1) return cycle
    val body = cycle.dropLast(1)
    var minIdx = 0
    for (i in 1 until body.size) {
        if (body[i].toString() < body[minIdx].toString()) minIdx = i
    }
    return List(body.size) { offset -> body[(minIdx + offset) % body.size] }
}
