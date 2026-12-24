package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkPart

/** Ties the pieces of each routed wire together, so that lighting one piece lights the whole way to the far card. */
internal class WireParts(private val links: List<Link>) {
    private val split = links.any { it.part != LinkPart.Whole }
    private val pieces: Map<String, List<Int>> = if (!split) emptyMap() else buildMap<String, MutableList<Int>> {
        links.forEachIndexed { at, link ->
            if (link.part != LinkPart.Whole) link.members.forEach { getOrPut(it) { mutableListOf() } += at }
        }
    }

    /** The given links with every piece that carries the same wires on. */
    fun whole(chosen: Collection<Int>): Collection<Int> {
        if (!split) return chosen
        val lit = LinkedHashSet(chosen)
        chosen.map(links::get).filter { it.part != LinkPart.Whole }.forEach { link ->
            link.members.forEach { lit += pieces.getValue(it) }
        }
        return lit
    }

    /** The piece that leaves the first card, for a piece at either end of a wire. Alone, a piece is its own head. */
    fun head(at: Int): Int = sibling(at) { it.leaves }

    /** The piece that reaches the last card. */
    fun tail(at: Int): Int = sibling(at) { it.arrives }

    fun shared(at: Int): Boolean = links[at].part == LinkPart.Trunk

    /** Whether the wire at [at] runs away from [card], or into it. A trunk runs the way its first wire there does. */
    fun leaves(at: Int, card: String): Boolean? {
        val link = links[at]
        val wire = if (link.part != LinkPart.Trunk) link else link.members.asSequence()
            .mapNotNull { pieces[it]?.firstOrNull { piece -> links[piece].part != LinkPart.Trunk } }.map(links::get)
            .firstOrNull { it.from == card || it.to == card }
        return when (card) {
            wire?.from -> true
            wire?.to -> false
            else -> null
        }
    }

    private fun sibling(at: Int, wanted: (LinkPart) -> Boolean): Int {
        val link = links[at]
        if (link.part == LinkPart.Whole || link.part == LinkPart.Trunk) return at
        return pieces.getValue(link.members.first()).firstOrNull { wanted(links[it].part) } ?: at
    }
}
