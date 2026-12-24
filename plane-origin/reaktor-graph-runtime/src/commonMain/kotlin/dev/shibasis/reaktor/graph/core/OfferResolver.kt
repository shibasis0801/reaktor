package dev.shibasis.reaktor.graph.core

import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.kernel.Candidate
import dev.shibasis.reaktor.graph.kernel.GraphKernel
import dev.shibasis.reaktor.graph.kernel.OfferQuery
import dev.shibasis.reaktor.graph.kernel.Verdict
import dev.shibasis.reaktor.graph.kernel.WiringPass
import dev.shibasis.reaktor.portgraph.graph.connectRanked
import dev.shibasis.reaktor.portgraph.port.Cardinality
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.OfferRanking
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.flattenedValues
import dev.shibasis.reaktor.portgraph.port.offer

/**
 * Resolves consumer ports against the providers each graph can see.
 *
 * The search order is the one `wire()` has always used — the nearest scope with a candidate wins,
 * and a pass that honours port keys runs before one that does not. Within that scope a consumer
 * only sees providers offered in its own partition that satisfy its key contract, ordered by
 * [OfferRanking] so ties are deterministic across platforms and runs.
 */
internal class OfferResolver(
    private val kernel: GraphKernel,
    private val selects: (ConsumerPort<Any>) -> Boolean = { true },
    private val includeConnected: Boolean = false,
    private val retiring: Set<Graph> = emptySet(),
) {
    private val reach = HashMap<Graph, List<ProviderPort<Any>>>()
    private val partitions = HashMap<String, Int>()

    fun connectKeyed(graph: Graph) = pending(graph).forEach { resolve(graph, it, WiringPass.Keyed) }

    fun connectAny(graph: Graph) = pending(graph).forEach { resolve(graph, it, WiringPass.Any) }

    private fun pending(graph: Graph): List<ConsumerPort<Any>> = graph.nodes
        .flatMap { it.consumerPorts.flattenedValues() }
        .filter { (includeConnected || it.cardinality == Cardinality.Many || !it.isConnected()) && selects(it) }

    private fun resolve(graph: Graph, consumer: ConsumerPort<Any>, pass: WiringPass) {
        val offered = offered(graph, consumer)
        val resolution = kernel.resolve(query(consumer, pass, offered))
        require(resolution.verdict != Verdict.Ambiguous) {
            val nearest = resolution.chosen.sorted().joinToString { offered[it].provider.owner.toString() }
            "${consumer.owner} can take ${consumer.type.type} from $nearest"
        }
        resolution.chosen.forEach { connectRanked(consumer, offered[it].provider).getOrThrow() }
    }

    private fun offered(graph: Graph, consumer: ConsumerPort<Any>): List<Offered> =
        generateSequence(graph) { it.parentGraph }.withIndex().flatMap { (distance, scope) ->
            val visible = reach.getOrPut(scope) { activeVisible(scope) }
            visible
                .filter { it.type == consumer.type && consumer.admitsKey(it) }
                .sortedWith(OfferRanking)
                .map { Offered(distance, it) }
        }.toList()

    private fun activeVisible(scope: Graph): List<ProviderPort<Any>> = scope.visible().filter { provider ->
        if (provider.isClosed) return@filter false
        if (retiring.isEmpty()) return@filter true
        val home = (provider.owner as? Node)?.graph ?: provider.owner as? Graph
        home == null || home !in retiring
    }

    private fun query(consumer: ConsumerPort<Any>, pass: WiringPass, offered: List<Offered>) = OfferQuery(
        cardinality = consumer.cardinality,
        partition = interned(consumer.partition),
        unkeyed = consumer.key.key.isEmpty(),
        pass = pass,
        candidates = offered.map { candidate(consumer, it) },
    )

    private fun candidate(consumer: ConsumerPort<Any>, offered: Offered): Candidate {
        val offer = offered.provider.offer
        val keyed = offered.provider.key == consumer.key
        return Candidate(offered.scope, interned(offer.partition), offer.priority, offer.ordinal, keyed)
    }

    private fun interned(partition: String): Int = partitions.getOrPut(partition) { partitions.size }

    private class Offered(val scope: Int, val provider: ProviderPort<Any>)
}

/** The contracts some visible provider offers with a partition, priority or ordinal of its own. */
internal fun Graph.rankedTypes(): Set<Type> = generateSequence(this) { it.parentGraph }
    .flatMap { scope -> scope.visible() }
    .filter { it.offer != Offer.Default }
    .mapTo(HashSet()) { it.type }

/** True when this consumer has to be resolved by offer rather than by the legacy first-match cascade. */
internal fun ConsumerPort<Any>.resolvesByOffer(rankedTypes: Set<Type>): Boolean =
    cardinality != Cardinality.One || partition.isNotEmpty() || strictKey || type in rankedTypes
