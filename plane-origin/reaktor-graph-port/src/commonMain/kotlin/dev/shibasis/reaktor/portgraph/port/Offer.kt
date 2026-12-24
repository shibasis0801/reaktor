package dev.shibasis.reaktor.portgraph.port

import dev.shibasis.reaktor.portgraph.Unique
import dev.shibasis.reaktor.portgraph.attach.AttachmentKey
import dev.shibasis.reaktor.portgraph.attach.attach
import dev.shibasis.reaktor.portgraph.attach.attachment
import kotlin.js.JsExport

/** How many providers a consumer port takes. */
@JsExport
enum class Cardinality {
    /** Exactly one. Wiring fails while it has none. */
    One,

    /** At most one active provider. Wiring leaves it empty when nothing offers the contract. */
    Optional,

    /** Every provider offered in its partition: fan-in, ranked, possibly none. */
    Many,
}

/**
 * How a provider port offers itself to consumers.
 *
 * A consumer only sees providers offered in its own [partition], so two tenants, regions or
 * environments can expose the same contract in one graph without seeing each other. Among those,
 * the higher [priority] wins and [ordinal] breaks ties in ascending order. Remaining ties break
 * deterministically by key, owner identity, and registration order.
 */
@JsExport
data class Offer(
    val partition: String = "",
    val priority: Int = 0,
    val ordinal: Int = 0,
) {
    companion object {
        val Default: Offer = Offer()
    }
}

private val OfferKey = AttachmentKey<Offer>("reaktor.port.offer")

/** The offer this provider was declared with; [Offer.Default] when it never declared one. */
val ProviderPort<*>.offer: Offer
    get() = if (hasAttachments) attachment(OfferKey) ?: Offer.Default else Offer.Default

/** Declares how this provider is offered and re-ranks every consumer it already serves. */
fun <Functionality : Any> ProviderPort<Functionality>.offered(offer: Offer): ProviderPort<Functionality> = apply {
    attach(OfferKey, offer)
    edges.keys.forEach { it.rerank() }
}

/** Deterministic total ordering for offers: priority desc, ordinal asc, then stable port identity. */
val OfferRanking: Comparator<ProviderPort<*>> =
    compareByDescending<ProviderPort<*>> { it.offer.priority }
        .thenBy { it.offer.ordinal }
        .thenBy { it.key.key }
        .thenBy { (it.owner as? Unique)?.label.orEmpty() }
        .thenBy { (it.owner as? Unique)?.id?.toString().orEmpty() }
        .thenBy { it.registrationOrder }

/** True when two providers rank level, so a single-provider consumer could not choose between them. */
fun ranksLevel(first: ProviderPort<*>, second: ProviderPort<*>): Boolean =
    first.offer.priority == second.offer.priority && first.offer.ordinal == second.offer.ordinal
