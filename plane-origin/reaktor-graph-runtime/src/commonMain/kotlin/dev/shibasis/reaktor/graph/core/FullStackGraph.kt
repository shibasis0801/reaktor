package dev.shibasis.reaktor.graph.core

import dev.shibasis.reaktor.graph.ContractNode
import dev.shibasis.reaktor.graph.Provides
import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.Root
import dev.shibasis.reaktor.graph.core.node.Route
import dev.shibasis.reaktor.graph.core.node.RouteBinding
import dev.shibasis.reaktor.graph.core.node.RouteNode
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.graph.remote
import dev.shibasis.reaktor.graph.serve
import dev.shibasis.reaktor.portgraph.attach.AttachmentKey
import dev.shibasis.reaktor.portgraph.attach.attachment
import dev.shibasis.reaktor.portgraph.attach.update
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.flattenedValues
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.state.StateMachine
import kotlin.jvm.JvmName

/** Selects which sides of a full-stack feature graph materialize in the active runtime. */
enum class Placement {
    Client,
    Server,
    FullStack,
}

private val PlacementKey = AttachmentKey<Placement>("reaktor.graph.placement")

var Graph.placement: Placement
    get() = generateSequence(this) { it.parentGraph }
        .firstNotNullOfOrNull { it.attachment(PlacementKey) }
        ?: Placement.FullStack
    set(value) {
        update(PlacementKey) { value }
    }

val Graph.includesClient: Boolean
    get() = placement == Placement.Client || placement == Placement.FullStack

val Graph.includesServer: Boolean
    get() = placement == Placement.Server || placement == Placement.FullStack

/**
 * Nearest ancestor (or self) that hosts a navigation backstack.
 *
 * Feature [Subgraph]s share their enclosing tab or application [Graph]'s backstack so routes and
 * backstack observers stay unified while domain state, services, and actors stay modular.
 */
val Graph.navigationGraph: Graph
    get() = generateSequence(this) { it.parentGraph }.firstOrNull { it !is Subgraph } ?: this

/**
 * Typed child [Graph] representing a cohesive feature or subsystem.
 *
 * Subgraphs must be declared as concrete Kotlin classes rather than anonymous string-labelled
 * blocks so humans and agents can Cmd+Click directly into every layer of the application graph.
 */
open class Subgraph(
    parent: Graph,
    label: String = "",
    placement: Placement = parent.placement,
) : Graph(parentGraph = parent, label = label) {
    override val label: String = label.ifEmpty {
        this::class.simpleName?.removeSuffix("Graph")?.replaceFirstChar(Char::lowercase) ?: ""
    }

    init {
        this.placement = placement
    }

    protected fun <P : Payload, B : RouteBinding<P>> route(
        pattern: String,
        binding: () -> B,
        screen: (Graph) -> Node,
        exposeAs: String? = null,
    ): RouteNode<P, B> = navigationGraph.Route(pattern, binding, screen).also {
        if (exposeAs != null) navigationGraph.export(it, name = exposeAs)
    }

    protected fun <B : RouteBinding<Payload>> rootRoute(
        pattern: String,
        binding: () -> B,
        screen: (Graph) -> Node,
        exposeAs: String? = null,
    ): RouteNode<Payload, B> = navigationGraph.Root(pattern, binding, screen).also {
        if (exposeAs != null) navigationGraph.export(it, name = exposeAs)
    }
}

/** Instantiates and attaches a typed [Subgraph] class to this graph. */
fun <G : Graph> Graph.subgraph(factory: (Graph) -> G): G = Graph(factory)

/** Imports all exported ports of sibling or upstream graphs into this graph's wiring scope. */
fun Graph.dependsOn(vararg dependencies: Graph): Graph = apply {
    dependencies.forEach(::importGraph)
}

/** Exports all provider ports of [node] from this subgraph so parent or dependent graphs can wire to them. */
fun <N : Node> Graph.export(node: N, name: String = node.label): N = node.also {
    offer(name, it, it.providerPorts.flattenedValues())
}

/** Exports the provider ports of a service/channel node from this subgraph. */
@JvmName("exportServiceNode")
fun <S> Graph.export(service: S, name: String = service.label): S where S : Node, S : Provides<*> = service.also {
    offer(name, it, it.providerPorts.flattenedValues())
}

/** Exports the provider ports of a service/channel handle from this subgraph. */
fun <S : Provides<*>> Graph.export(service: S, name: String = service.port.key.key): S = service.also {
    val owner = service.port.owner
    offer(name, owner, owner.providerPorts.flattenedValues())
}

/** Exports a single [ProviderPort] from this subgraph. */
fun <T : Any> Graph.export(port: ProviderPort<T>, name: String = port.key.key): ProviderPort<T> = port.also {
    @Suppress("UNCHECKED_CAST")
    offer(name, port.owner, listOf(port as ProviderPort<Any>))
}

/** Re-exports every exported port of a child [subgraph] from this parent graph. */
fun <G : Graph> Graph.reexport(subgraph: G): G = subgraph.also {
    it.outputs.forEach { output ->
        if (output.ports.isNotEmpty()) offer(output.name, output.ports.first().owner, output.ports)
    }
}

/** Runs [block] only when this graph materializes client nodes, returning its value or null. */
inline fun <T> Graph.client(block: Graph.() -> T): T? =
    if (includesClient) block() else null

/** Runs [block] only when this graph materializes server nodes, returning its value or null. */
inline fun <T> Graph.server(block: Graph.() -> T): T? =
    if (includesServer) block() else null

/**
 * Declares a full-stack service boundary on a single feature graph.
 *
 * When [includesServer] is true, serves [server] (wiring local clients through `LocalLink` in
 * [Placement.FullStack]); otherwise binds a [remote] client contract.
 */
fun <S : Service> Graph.bind(
    server: () -> S,
    remote: () -> S,
    vararg interceptors: Interceptor,
): ContractNode<S> =
    if (includesServer) serve(server(), *interceptors) else remote(remote(), *interceptors)

/** Declares a full-stack service boundary using a pre-wrapped [Served] implementation. */
fun <S : Service> Graph.bindServed(
    server: () -> Served<S>,
    remote: () -> S,
    vararg interceptors: Interceptor,
): ContractNode<S> =
    if (includesServer) serve(server(), *interceptors) else remote(remote(), *interceptors)

/** Wires the entire graph tree and transitions every graph from [Lifecycle.Created] to [Lifecycle.Attaching]. */
fun Graph.start(): Graph = apply {
    wire()
    tree().forEach { graph ->
        if (graph.lifecycle.value == Lifecycle.Created) graph.transition(Lifecycle.Restoring)
        if (graph.lifecycle.value == Lifecycle.Restoring) graph.transition(Lifecycle.Attaching)
    }
}

/** Projects a [StateMachine] declaration into [GraphShape] for graphs or interactors that host it. */
class MachineNode(
    graph: Graph,
    val machine: StateMachine<*>,
) : BasicNode(graph), ShapeAttributes {
    override val kind: NodeKind = NodeKind.Service
    override val label: String = machine.machineName
    override val shapeAttributes: Map<String, String> = mapOf(
        "machine" to machine.machineName,
        "entry" to machine.entry.joinToString(",") { it.name },
        "states" to machine.table.stateNames.joinToString(","),
        "moves" to machine.table.moveNames.joinToString(","),
    )
}

/** Attaches a [StateMachine] to this graph so tools and Blueprint visualize its states and moves. */
fun Graph.machine(machine: StateMachine<*>): MachineNode = Node { MachineNode(it, machine) }
