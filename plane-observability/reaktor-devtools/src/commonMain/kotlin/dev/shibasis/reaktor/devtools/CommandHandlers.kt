package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.portgraph.attach.Attachable
import dev.shibasis.reaktor.portgraph.graph.PortGraph
import dev.shibasis.reaktor.portgraph.graph.PortGraphNodeListener
import dev.shibasis.reaktor.portgraph.node.PortNode
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.service.contract.Interceptors
import dev.shibasis.reaktor.service.contract.Link
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.serialization.json.JsonElement

/**
 * A command handler assembled from a lambda.
 *
 * Apps have their own idea of what "navigate" means, so the agent supplies the plumbing and the
 * app supplies the verb. This keeps the SDK free of any particular app's navigation model while
 * still giving the workbench a uniform command surface.
 */
fun commandHandler(
    capability: String,
    vararg actions: String,
    execute: suspend (AgentCommand) -> AgentCommandResult,
): CommandHandler = object : CommandHandler {
    override val capability: String = capability
    override val actions: Set<String> = actions.toSet()
    override suspend fun execute(command: AgentCommand): AgentCommandResult = execute(command)
}

/** Wires the traffic tap into one service, for an app that would rather not install it globally. */
fun DevToolsAgent.instrument(link: Link): Link = link.intercept(trafficTap)

/**
 * Captures every service in the process.
 *
 * The default, because the alternative is remembering to instrument each service as it is written,
 * and the call that matters is always the one in the service nobody remembered.
 */
fun DevToolsAgent.instrumentAllServices(): () -> Unit = Interceptors.install(trafficTap)

/**
 * Installs the graph taps on one port owner and everything it owns.
 *
 * Both halves: the K1 interceptor sees calls crossing a port, the lifecycle listener sees the
 * graph change shape. A graph can do either without the other, so neither implies the other.
 */
fun DevToolsAgent.instrumentPorts(owner: PortCapability): () -> Unit =
    installGraphTaps(owner, owner.ownedPorts(), portEvents, watches)

/**
 * Installs the taps across a whole graph AND listens for dynamically mounted child nodes.
 *
 * Every node already in [graph] is instrumented immediately, and any node subsequently attached
 * via `PortGraph.attach(node)` is instrumented automatically until detached or the returned undo
 * callback is invoked.
 */
fun <N : PortNode<*>> DevToolsAgent.instrumentGraph(graph: PortGraph<*, N>): () -> Unit {
    val undos = atomic<Map<N, () -> Unit>>(emptyMap())
    fun attachNode(node: N) {
        val undo = instrumentPorts(node)
        undos.update { current ->
            if (node in current) {
                undo()
                current
            } else {
                current + (node to undo)
            }
        }
    }
    fun detachNode(node: N) {
        var removed: (() -> Unit)? = null
        undos.update { current ->
            removed = current[node]
            if (removed == null) current else current - node
        }
        removed?.invoke()
    }
    graph.nodes.forEach(::attachNode)
    val listener = object : PortGraphNodeListener<N> {
        override fun onAttached(node: N) = attachNode(node)
        override fun onDetached(node: N) = detachNode(node)
    }
    graph.addNodeListener(listener)
    return {
        graph.removeNodeListener(listener)
        val all = undos.getAndSet(emptyMap())
        all.values.forEach { it() }
    }
}

private fun PortCapability.ownedPorts(): List<Attachable> = buildList {
    listOf(consumerPorts.snapshot(), providerPorts.snapshot()).forEach { byType ->
        byType.values.forEach { byKey -> addAll(byKey.values) }
    }
}

/**
 * Runtime overrides the app can read.
 *
 * Scoped to the app rather than to the OS on purpose: changing the device's font scale to test one
 * screen changes it for every app the developer has open, and reverting it is another round trip.
 */
class OverrideStore {
    private val values = mutableMapOf<String, String>()

    operator fun get(key: String): String? = values[key]

    fun snapshot(): Map<String, String> = values.toMap()

    fun handler(
        onChange: (key: String, value: String?) -> Unit = { _, _ -> },
    ): CommandHandler = commandHandler(
        AgentCapability.Overrides,
        "set",
        "clear",
        "list",
    ) { command ->
        when (command.action) {
            "set" -> {
                val key = command.arguments["key"].orEmpty()
                val value = command.arguments["value"].orEmpty()
                if (key.isBlank()) {
                    AgentCommandResult(command.id, false, "An override needs a key")
                } else {
                    values[key] = value
                    onChange(key, value)
                    AgentCommandResult(command.id, true, "$key = $value")
                }
            }

            "clear" -> {
                val key = command.arguments["key"].orEmpty()
                if (key.isBlank()) {
                    val cleared = values.keys.toList()
                    values.clear()
                    cleared.forEach { onChange(it, null) }
                    AgentCommandResult(command.id, true, "Cleared ${cleared.size} overrides")
                } else {
                    values.remove(key)
                    onChange(key, null)
                    AgentCommandResult(command.id, true, "Cleared $key")
                }
            }

            else -> AgentCommandResult(
                command.id,
                true,
                "${values.size} overrides",
                payload = values.entries.joinToString(";") { "${it.key}=${it.value}" },
            )
        }
    }
}

/** Changes what the agent records without a rebuild. */
fun DevToolsAgent.logLevelHandler(): CommandHandler =
    commandHandler(AgentCapability.Logs, "level", "clear") { command ->
        when (command.action) {
            "level" -> {
                val level = command.arguments["level"]
                    ?.let { name -> LogLevel.entries.firstOrNull { it.name.equals(name, true) } }
                if (level == null) {
                    AgentCommandResult(command.id, false, "Unknown level; use one of ${LogLevel.entries}")
                } else {
                    log.setMinimumLevel(level)
                    AgentCommandResult(command.id, true, "Minimum level is now $level")
                }
            }

            else -> {
                logs.clear()
                AgentCommandResult(command.id, true, "Log buffer cleared")
            }
        }
    }

/**
 * Registers an interactive `graph` `"snapshot"` command handler so Studio or DevTools can request
 * a fresh serialized [GraphShape] snapshot at any time without restarting the app.
 */
fun DevToolsAgent.graphSnapshotHandler(snapshot: () -> JsonElement): CommandHandler =
    commandHandler(AgentCapability.GraphShape, "snapshot") { command ->
        val shape = snapshot()
        publishGraph(shape)
        AgentCommandResult(command.id, true, "Published GraphShape snapshot")
    }

/**
 * Instruments every node in [graph] (including dynamically mounted children), publishes the
 * initial [GraphShape] immediately, republishes whenever nodes attach or detach, and registers
 * an on-demand `"snapshot"` command handler. Returns a single undo callback that detaches all hooks.
 */
fun <N : PortNode<*>> DevToolsAgent.attachGraphShape(
    graph: PortGraph<*, N>,
    snapshot: () -> JsonElement,
): () -> Unit {
    val undoPorts = instrumentGraph(graph)
    val handler = graphSnapshotHandler(snapshot)
    register(handler)
    val republish = { runCatching { publishGraph(snapshot()) }.let {} }
    val listener = object : PortGraphNodeListener<N> {
        override fun onAttached(node: N) = republish()
        override fun onDetached(node: N) = republish()
    }
    graph.addNodeListener(listener)
    republish()
    return {
        graph.removeNodeListener(listener)
        unregister(handler)
        undoPorts()
    }
}
