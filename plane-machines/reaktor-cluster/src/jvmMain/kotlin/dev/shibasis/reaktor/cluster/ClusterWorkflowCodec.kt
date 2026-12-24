package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.NodeShape
import dev.shibasis.reaktor.graph.core.RouteShape
import dev.shibasis.reaktor.graph.core.ScopeShape
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

internal object ClusterWorkflowCodec : KSerializer<GraphShape> {
    @Serializable
    private data class Step(
        val id: String, val title: String, val action: String,
        val agent: String? = null, val state: String? = null,
    )

    @Serializable
    private data class Dependency(val from: String, val to: String, val condition: String)

    @Serializable
    private data class Workflow(
        val id: String, val title: String,
        val stages: List<Step>, val edges: List<Dependency>,
    )

    override val descriptor = Workflow.serializer().descriptor

    override fun serialize(encoder: Encoder, value: GraphShape) {
        val scope = value.scopes.single()
        encoder.encodeSerializableValue(Workflow.serializer(), Workflow(scope.id, scope.label,
            value.nodes.map { Step(it.id, it.label, it.type, it.attributes["agent"], it.attributes["state"]) },
            value.routes.map { Dependency(it.from, it.to, it.exit) }))
    }

    override fun deserialize(decoder: Decoder): GraphShape = decoder.decodeSerializableValue(Workflow.serializer()).let { wire ->
        GraphShape(listOf(ScopeShape(wire.id, wire.title)),
            wire.stages.map { stage ->
                val attributes = buildMap {
                    stage.agent?.let { put("agent", it) }
                    stage.state?.let { put("state", it) }
                }
                NodeShape(stage.id, wire.id, stage.title, stage.action, NodeKind.Workflow, attributes = attributes)
            }, emptyList(), wire.edges.map { RouteShape(it.from, it.to, it.condition) })
    }
}
