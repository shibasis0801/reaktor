package dev.shibasis.reaktor.exemplar.agentic

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.offered
import dev.shibasis.reaktor.portgraph.port.registerProvider
import dev.shibasis.reaktor.tooling.SafetyClass

/** The partition release checks are offered in. A desk gathers only the packs offered here. */
const val RELEASE_CHECKS = "release"

/** One independent check over a proposed change: a finding stops the change, `null` lets it through. */
fun interface CheckPack {
    fun findingFor(change: ProposedChange): String?
}

/**
 * Offers one [CheckPack] into a partition at a priority. Packs never see each other or the desk
 * that gathers them; the graph's fan-in ranks them, highest priority first.
 */
class PackNode(
    graph: Graph,
    name: String,
    offer: Offer,
    pack: CheckPack,
) : BasicNode(graph, label = name) {
    val port: ProviderPort<CheckPack> = registerProvider(name, pack).offered(offer)
}

/** A presence proof binds to a digest, so a change without one could never clear the red-list. */
val BindingPack = CheckPack { change ->
    "binding: ${change.id} carries no binding digest".takeIf { change.bindingDigest.isBlank() }
}

/** Agents declare what a call does; an unknown remote effect is never applied blind. */
val DeclaredEffectPack = CheckPack { change ->
    "declared-effect: ${change.id} has an undeclared remote effect"
        .takeIf { change.effect == SafetyClass.UnknownRemoteEffect }
}
