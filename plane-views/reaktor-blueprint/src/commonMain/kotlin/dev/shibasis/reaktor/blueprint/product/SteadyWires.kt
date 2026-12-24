package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.LinkPart
import dev.shibasis.reaktor.blueprint.PinRef
import dev.shibasis.reaktor.blueprint.canvas.LinkStyle
import dev.shibasis.reaktor.blueprint.canvas.WireLight

/** What the reader is looking at: one port, one item, or a group of cards. */
internal class WireFocus(val item: String?, val port: PinRef?, val group: Set<String>) {
    val active: Boolean get() = item != null || port != null || group.isNotEmpty()
}

/** Which way a wire runs, seen from the end that is in focus. */
internal enum class WireDirection { Arriving, Leaving }

/**
 * Wire styles for a map whose zoom changes sizes only. A wire keeps one strength at every zoom: its own at rest, full
 * when it is in focus, and quiet while something else is. A trunk lights up with any wire it carries. A layer that is
 * switched off stays off while a whole card is in focus. Only its own ports and rows bring its wires out.
 */
internal class SteadyWires(
    private val items: SurfaceGraphExplorerPresentation<*>,
    private val focus: WireFocus,
    private val ink: Color,
    private val wiring: SurfaceGraphWiring = SurfaceGraphWiring.Standard,
    private val shows: (Link) -> Boolean,
) {
    private val card = items.owner(focus.item)
    private val pieces = items.full.links.filter { it.part != LinkPart.Trunk }.associateBy { it.members.first() }
    private val unit = focus.item?.takeIf { it != card && items.edges.any(::endsAtItem) }

    /** Whether the reader asked for particular wires, by pressing a port or choosing a row. */
    private val asked = focus.port != null || unit != null

    fun style(link: Link): LinkStyle {
        val edge = items.source(link)
        val trunk = link.part == LinkPart.Trunk
        val base = (edge?.width ?: WireWidth) * if (trunk) TrunkWidth else 1f
        val arrives = link.reachesLast
        val own = LinkStyle(
            color = edge?.color ?: ink,
            width = base,
            alpha = resting(link, edge),
            dash = edge?.dash,
            head = edge?.head?.takeIf { arrives } ?: 0f,
            light = edge?.light,
            open = edge?.open == true,
            cased = wiring.restingCasing,
        )
        if (!lights(link)) return own
        val light = edge?.light
        return own.copy(
            color = light?.let { lit(link, it) } ?: own.color,
            width = base + LitWidth,
            alpha = if (asked) wiring.focused else if (shows(link)) light?.strength ?: wiring.focused else 0f,
            lifted = true,
            head = light?.head?.takeIf { arrives } ?: own.head,
            cased = true,
        )
    }

    private fun resting(link: Link, edge: SurfaceGraphLink?): Float {
        if (!shows(link)) return 0f
        val strength = when {
            focus.active -> wiring.quiet
            link.part == LinkPart.Trunk -> wiring.trunk
            else -> wiring.resting
        }
        return strength * (edge?.weight ?: 1f)
    }

    private fun lit(link: Link, light: WireLight): Color? = when (direction(link)) {
        WireDirection.Arriving -> light.arriving
        WireDirection.Leaving -> light.leaving
        null -> null
    }

    /** What a wire says about itself: how many it stands for, or where a cut one leads. */
    fun label(link: Link): String? = when (link.part) {
        LinkPart.Trunk -> link.members.size.takeIf { it > 1 && wiring.restingLabels }?.toString()
        LinkPart.CutStart -> items.nodes[link.to]?.title
        LinkPart.CutEnd -> items.nodes[link.from]?.title
        LinkPart.Arrival -> null
        else -> items.source(link)?.label?.takeIf(String::isNotBlank)
    }

    private fun lights(link: Link): Boolean = carried(link).any(::carries)

    /** Which way a lit wire runs. A wire between two highlighted cards has no end of its own in focus. */
    private fun direction(link: Link): WireDirection? {
        val wire = carried(link).firstOrNull(::carries) ?: return null
        val edge = items.source(wire)
        return when {
            focus.port?.provides != null -> if (focus.port.provides) WireDirection.Leaving else WireDirection.Arriving
            unit != null && edge?.from == unit || wire.from == card -> WireDirection.Leaving
            unit != null && edge?.to == unit || wire.to == card -> WireDirection.Arriving
            else -> null
        }
    }

    /** The wires a piece stands for: itself, or every wire of a trunk. */
    private fun carried(link: Link): List<Link> =
        if (link.part != LinkPart.Trunk) listOf(link) else link.members.mapNotNull { pieces[it] ?: unrouted(it) }

    /** A wire of a trunk whose own pieces are not in the layout, as when only a part of a large map is loaded. */
    private fun unrouted(wire: String): Link? = items.edge(wire)?.let {
        val from = items.owner(it.from) ?: it.from
        val to = items.owner(it.to) ?: it.to
        Link(it.id, from, to, it.fromPort, it.toPort, LinkKind.Wire, listOf(it.id), emptyList())
    }

    private fun carries(link: Link): Boolean = when {
        focus.port != null -> focus.port.carries(link)
        unit != null -> items.source(link)?.let(::endsAtItem) == true
        card != null -> link.from == card || link.to == card
        focus.group.size > 1 -> link.from in focus.group && link.to in focus.group
        else -> false
    }

    private fun endsAtItem(edge: SurfaceGraphLink): Boolean =
        edge.from == focus.item || edge.to == focus.item || focus.item in edge.gathers

    private companion object {
        const val WireWidth = 1.6f
        const val LitWidth = 0.7f
        const val TrunkWidth = 1.6f
    }
}
