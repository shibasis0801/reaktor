package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.portgraph.port.Cardinality

/** The wiring passes, in the order they run: the one that honours port keys goes first. */
enum class WiringPass { Keyed, Any }

/** How a consumer's resolution came out. */
enum class Verdict {
    /** It takes [Resolution.chosen]: the first is active, the rest standbys or fan-in members. */
    Chosen,

    /** A consumer of [Cardinality.One] found nothing to take. */
    Missing,

    /** A consumer that may stay empty found nothing to take, or a fan-in waits for the any pass. */
    Empty,

    /** Two candidates rank level at the top, so a single-provider consumer cannot choose. */
    Ambiguous,
}

/**
 * One provider a consumer could take: how many [scope]s out from the consumer's graph it is visible, 0
 * for its own; its [partition], interned like the consumer's; its offer's [priority] and [ordinal]; and
 * whether its key equals the consumer's. [scope] and [partition] carry unsigned 32-bit values.
 */
data class Candidate(
    val scope: Int,
    val partition: Int,
    val priority: Int,
    val ordinal: Int,
    val keyed: Boolean,
)

/** What one consumer asks in one wiring pass, with its [candidates] listed nearest scope first. */
data class OfferQuery(
    val cardinality: Cardinality,
    val partition: Int,
    val unkeyed: Boolean,
    val pass: WiringPass,
    val candidates: List<Candidate>,
)

/** The candidates a consumer takes, as indices into [OfferQuery.candidates] in rank order. */
data class Resolution(val verdict: Verdict, val chosen: List<Int>)
