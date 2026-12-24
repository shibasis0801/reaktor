package dev.shibasis.reaktor.blueprint.graph

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import dev.shibasis.reaktor.graph.core.NodeShape

data class GraphSourceContribution(
    val id: String,
    val label: String,
    val source: GraphSource,
    val description: String = "",
)

data class GraphProjectionContribution(
    val id: String,
    val label: String,
    val level: C4Level? = null,
    val project: (AppGraph) -> AppGraph,
)

data class GraphLensContribution(
    val id: String,
    val label: String,
    val description: String = "",
    val badge: (AppGraph, NodeShape) -> String? = { _, _ -> null },
    val facet: String = id,
    val accepts: (GraphSource) -> Boolean = { true },
    val identity: (AppGraph, NodeShape) -> String? = { _, node -> node.id },
    val provided: (AppGraph) -> Boolean = { true },
)

data class GraphVerbContribution(
    val id: String,
    val label: String,
    val shortcut: String? = null,
    val appliesTo: (AppGraph, NodeShape?) -> Boolean = { _, _ -> true },
    val invoke: (AppGraph, NodeShape?) -> Unit,
)

/**
 * Open extension bundle allowing products, plugins, and panes to contribute
 * graph sources, architectural projections, overlays/lenses, and contextual verbs
 * without modifying closed enums inside `reaktor-blueprint`.
 */
data class GraphContributions(
    val sources: List<GraphSourceContribution> = emptyList(),
    val projections: List<GraphProjectionContribution> = emptyList(),
    val lenses: List<GraphLensContribution> = emptyList(),
    val verbs: List<GraphVerbContribution> = emptyList(),
) {
    operator fun plus(other: GraphContributions): GraphContributions = GraphContributions(
        sources = (sources + other.sources).distinctBy { it.id },
        projections = (projections + other.projections).distinctBy { it.id },
        lenses = (lenses + other.lenses).distinctBy { it.id },
        verbs = (verbs + other.verbs).distinctBy { it.id },
    )

    fun sourceById(id: String): GraphSourceContribution? = sources.firstOrNull { it.id == id }

    fun projectionById(id: String): GraphProjectionContribution? = projections.firstOrNull { it.id == id }

    fun lensById(id: String): GraphLensContribution? = lenses.firstOrNull { it.id == id }

    fun applicableVerbs(graph: AppGraph, subject: NodeShape?): List<GraphVerbContribution> =
        verbs.filter { it.appliesTo(graph, subject) }

    fun lensComposition(graph: AppGraph, chosen: Set<String>? = null): GraphLensComposition =
        GraphLensComposition(graph, lenses.filter { chosen == null || it.id in chosen })

    companion object {
        val Empty = GraphContributions()

        fun standardC4Projections(): List<GraphProjectionContribution> =
            C4Level.entries.map { level ->
                GraphProjectionContribution(
                    id = "c4:${level.name.lowercase()}",
                    label = level.label,
                    level = level,
                    project = { graph -> C4Projection.project(graph, level) },
                )
            }
    }
}

val LocalGraphContributions: ProvidableCompositionLocal<GraphContributions> =
    staticCompositionLocalOf { GraphContributions.Empty }
