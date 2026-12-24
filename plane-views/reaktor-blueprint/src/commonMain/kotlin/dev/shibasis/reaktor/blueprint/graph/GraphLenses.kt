package dev.shibasis.reaktor.blueprint.graph

import dev.shibasis.reaktor.graph.core.NodeShape

data class LensClaim(val lens: String, val label: String, val source: String, val identity: String, val value: String)

sealed interface LensVerdict {
    val facet: String

    val absent: List<String>

    data class Agreed(
        override val facet: String,
        val value: String,
        val claims: List<LensClaim>,
        override val absent: List<String>,
    ) : LensVerdict

    data class Disputed(
        override val facet: String,
        val claims: List<LensClaim>,
        override val absent: List<String>,
    ) : LensVerdict {
        val values: List<String> get() = claims.map { it.value }.distinct()
    }

    data class Unknown(override val facet: String, override val absent: List<String>) : LensVerdict
}

class GraphLensComposition(val graph: AppGraph, val lenses: List<GraphLensContribution>) {
    val incompatible: List<GraphLensContribution> = lenses.filterNot { it.accepts(graph.source) }
    private val compatible = lenses.filter { it.accepts(graph.source) }
    val absent: List<GraphLensContribution> = compatible.filterNot { it.provided(graph) }
    val applied: List<GraphLensContribution> = compatible.filter { it.provided(graph) }
    val facets: List<String> = compatible.map { it.facet }.distinct()
    private val read = HashMap<String, List<LensVerdict>>()

    fun verdicts(node: NodeShape): List<LensVerdict> = read.getOrPut(node.id) {
        facets.mapNotNull { facet -> verdict(node, facet) }
    }

    fun verdict(node: NodeShape, facet: String): LensVerdict? {
        val missing = absent.filter { it.facet == facet }.map { it.id }
        val claims = applied.filter { it.facet == facet }.mapNotNull { claim(it, node) }
        val values = claims.map { it.value }.distinct()
        return when {
            values.size == 1 -> LensVerdict.Agreed(facet, values.single(), claims, missing)
            values.size > 1 -> LensVerdict.Disputed(facet, claims, missing)
            missing.isNotEmpty() -> LensVerdict.Unknown(facet, missing)
            else -> null
        }
    }

    fun badge(node: NodeShape): String? {
        val shown = verdicts(node).map { verdict ->
            val text = when (verdict) {
                is LensVerdict.Agreed -> verdict.value
                is LensVerdict.Disputed -> verdict.values.joinToString(" ≠ ")
                is LensVerdict.Unknown -> "unavailable"
            }
            if (facets.size > 1) "${verdict.facet}: $text" else text
        }
        return shown.joinToString(" · ").ifEmpty { null }
    }

    fun asLens(id: String, label: String): GraphLensContribution = GraphLensContribution(
        id = id,
        label = label,
        badge = { other, node ->
            if (other === graph) badge(node) else GraphLensComposition(other, lenses).badge(node)
        },
        accepts = { source -> lenses.any { it.accepts(source) } },
    )

    private fun claim(lens: GraphLensContribution, node: NodeShape): LensClaim? {
        val identity = lens.identity(graph, node) ?: return null
        val value = lens.badge(graph, node) ?: return null
        return LensClaim(lens.id, lens.label, graph.source.id, identity, value)
    }
}
