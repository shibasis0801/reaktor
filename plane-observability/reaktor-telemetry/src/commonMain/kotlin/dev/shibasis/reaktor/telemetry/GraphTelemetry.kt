package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.tree
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.tracing.Span
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch

@OptIn(ExperimentalApi::class)
class GraphTelemetry(
    val graph: Graph,
    val rootSpan: Span,
    val nodeSpans: MutableMap<Uuid, Span> = mutableMapOf(),
)

/** Instruments this [Graph] and all nested child graphs for OpenTelemetry spans and analytics. */
@OptIn(ExperimentalApi::class)
fun Graph.instrument(parentContext: Context? = null): GraphTelemetry? {
    val adapter = Feature.Telemetry ?: return null
    val rootSpan = adapter.tracer.startSpan(
        name = "graph:${label.ifEmpty { id.toString() }}",
        parentContext = parentContext,
    )
    observeLifecycle(rootSpan)
    observeNavigation(rootSpan)
    observePorts(rootSpan)
    instrumentChildren(parentContext)
    return GraphTelemetry(this, rootSpan)
}

@OptIn(ExperimentalApi::class)
private fun Graph.observeLifecycle(rootSpan: Span) {
    coroutineScope.launch {
        lifecycle.collect { state ->
            rootSpan.addEvent("lifecycle:${state::class.simpleName.orEmpty()}")
        }
    }
}

@OptIn(ExperimentalApi::class)
private fun Graph.observeNavigation(rootSpan: Span) {
    coroutineScope.launch {
        backStack.top.collect { entry ->
            val route = entry?.edge?.end?.pattern?.toString() ?: return@collect
            rootSpan.addEvent("navigation:$route")
            Feature.Analytics?.logEvent(
                "screen_view",
                mapOf("screen_name" to route, "graph" to label),
            )
        }
    }
}

@OptIn(ExperimentalApi::class)
private fun Graph.observePorts(rootSpan: Span) {
    nodes.forEach { node ->
        node.addPortEventListener { event ->
            val nodeName = node.label.ifEmpty { node.id.toString() }
            rootSpan.addEvent("port:${event::class.simpleName.orEmpty()}:${event.port.key.key}@$nodeName")
        }
    }
}

@OptIn(ExperimentalApi::class)
private fun Graph.instrumentChildren(parentContext: Context?) {
    tree().drop(1).filter { it.parentGraph === this }.forEach { child ->
        child.instrument(parentContext)
    }
}
