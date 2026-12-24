package dev.shibasis.reaktor.portgraph.graph

import dev.shibasis.reaktor.portgraph.port.PortCapability

/**
 * Who consumes from whom among a fixed list of members, by position: member `i` consumes from
 * [providers] `offsets[i]` up to, not including, `offsets[i + 1]`, in the order its consumer ports
 * reach them.
 *
 * [teardown], [cycles] and [relied] are the reference answers of the graph kernel, which
 * `spec/graph.spec.json` in reaktor-graph-runtime pins for every core. Each throws
 * [IllegalArgumentException] while the topology breaks an admission rule, which [refusal] names.
 */
class Topology(val offsets: IntArray, val providers: IntArray) {
    /** How many members there are; -1 when [offsets] is empty and so describes none. */
    val size: Int get() = offsets.size - 1

    /** The admission rule this topology breaks, or null when it keeps them all. */
    val refusal: String?
        get() = when {
            offsets.isEmpty() -> "a topology needs offsets"
            size > MAX_NODES || providers.size > MAX_EDGES -> "a topology holds at most $MAX_NODES members"
            offsets.first() != 0 || offsets.last() != providers.size -> "offsets run from 0 to the provider count"
            (1 until offsets.size).any { offsets[it] < offsets[it - 1] } -> "offsets never decrease"
            providers.any { it !in 0 until size } -> "every provider is a member"
            else -> null
        }

    /** The members [member] consumes from, in listed order. */
    fun providersOf(member: Int): List<Int> = (offsets[member] until offsets[member + 1]).map { providers[it] }

    /**
     * Every member once, in the order to take them down: a depth-first walk from each member in turn,
     * visiting providers in listed order, read back from the last member to finish. A member goes
     * before every provider it consumes from unless both sit on one cycle, and members with no
     * dependency between them come out newest first.
     */
    fun teardown(): IntArray = admitted().let { TeardownWalk(it).run() }

    /** For each member, true when it lies on a dependency cycle, a self-loop included. */
    fun cycles(): BooleanArray = admitted().let { CycleComponents(it).run() }

    /**
     * For each member, true when another member that [active] marks consumes from it. A member that
     * is relied on may not drain yet; one relying on itself does not hold itself up.
     */
    fun relied(active: BooleanArray): BooleanArray {
        admitted()
        require(active.size == size) { "Activity covers ${active.size} members of $size" }
        val relied = BooleanArray(size)
        for (member in 0 until size) {
            if (active[member]) markProviders(member, relied)
        }
        return relied
    }

    private fun markProviders(member: Int, relied: BooleanArray) {
        for (at in offsets[member] until offsets[member + 1]) {
            if (providers[at] != member) relied[providers[at]] = true
        }
    }

    private fun admitted(): Topology = apply {
        val reason = refusal
        require(reason == null) { "This topology breaks an admission rule: $reason" }
    }

    companion object {
        const val MAX_NODES: Int = 1_048_576
        const val MAX_EDGES: Int = 16_777_216

        /** The topology of [members]: only edges between them count, each provider once per consumer. */
        fun of(members: List<PortCapability>): Topology {
            val positions = HashMap<PortCapability, Int>(members.size)
            members.forEachIndexed { index, member -> positions[member] = index }
            val offsets = IntArray(members.size + 1)
            val seen = IntArray(members.size)
            var providers = IntArray(0)
            var edgeCount = 0
            members.forEachIndexed { index, member ->
                val stamp = index + 1
                forEachProvider(member, positions) { provider ->
                    if (seen[provider] == stamp) return@forEachProvider
                    seen[provider] = stamp
                    if (edgeCount == providers.size) providers = providers.copyOf(maxOf(16, providers.size * 2))
                    providers[edgeCount++] = provider
                }
                offsets[stamp] = edgeCount
            }
            return Topology(offsets, if (edgeCount == providers.size) providers else providers.copyOf(edgeCount))
        }

        private inline fun forEachProvider(
            node: PortCapability,
            positions: Map<PortCapability, Int>,
            visit: (Int) -> Unit,
        ) {
            for (consumers in node.consumerPorts.values) {
                for (consumer in consumers.values) {
                    for (edge in consumer.edges) {
                        val provider = positions[edge.provider.owner] ?: continue
                        visit(provider)
                    }
                }
            }
        }
    }
}
