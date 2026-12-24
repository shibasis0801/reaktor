package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.portgraph.graph.Topology
import dev.shibasis.reaktor.portgraph.port.Cardinality

/** The Kotlin reference core of [GraphKernel]: [Topology]'s own walks and the spec's resolution rules. */
internal object PureGraphKernel : GraphKernel {
    override val backend: KernelBackend = KernelBackend.PureKotlin

    override fun teardown(topology: Topology): IntArray = topology.teardown()

    override fun cycles(topology: Topology): BooleanArray = topology.cycles()

    override fun relied(topology: Topology, active: BooleanArray): BooleanArray = topology.relied(active)

    override fun resolve(query: OfferQuery): Resolution {
        val scopes = query.candidates.map { it.scope.toUInt() }
        require(scopes.zipWithNext().all { (nearer, farther) -> nearer <= farther }) {
            "Candidates are listed nearest scope first"
        }
        val taken = if (query.cardinality == Cardinality.Many) query.fanIn() else query.nearest()
        val ranked = taken.sortedWith(query.ranking())
        return Resolution(query.verdict(ranked), ranked)
    }
}

private fun OfferQuery.admitted(at: Int): Boolean = candidates[at].partition == partition

private fun OfferQuery.fanIn(): List<Int> =
    if (pass == WiringPass.Keyed) emptyList() else candidates.indices.filter { admitted(it) }

private fun OfferQuery.nearest(): List<Int> {
    var start = 0
    while (start < candidates.size) {
        val end = scopeEnd(start)
        val here = (start until end).filter { admitted(it) }
        val matched = if (pass == WiringPass.Any || (unkeyed && here.size == 1)) {
            here
        } else {
            here.filter { candidates[it].keyed }
        }
        if (matched.isNotEmpty()) return matched
        start = end
    }
    return emptyList()
}

private fun OfferQuery.scopeEnd(start: Int): Int {
    var end = start
    while (end < candidates.size && candidates[end].scope == candidates[start].scope) end++
    return end
}

private fun OfferQuery.ranking(): Comparator<Int> =
    compareByDescending<Int> { candidates[it].priority }.thenBy { candidates[it].ordinal }.thenBy { it }

private fun OfferQuery.verdict(ranked: List<Int>): Verdict {
    if (ranked.isEmpty()) return if (cardinality == Cardinality.One) Verdict.Missing else Verdict.Empty
    if (cardinality == Cardinality.Many || ranked.size < 2) return Verdict.Chosen
    val first = candidates[ranked[0]]
    val second = candidates[ranked[1]]
    val level = first.priority == second.priority && first.ordinal == second.ordinal
    return if (level) Verdict.Ambiguous else Verdict.Chosen
}
