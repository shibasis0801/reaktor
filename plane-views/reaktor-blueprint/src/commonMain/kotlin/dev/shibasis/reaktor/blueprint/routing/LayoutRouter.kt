package dev.shibasis.reaktor.blueprint.routing

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Bounds
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link

/**
 * Routes the wires of a finished layout. Wires inside a region go around its cards and titles. Wires between two
 * regions leave through gates and share one trunk for each relation and direction, which keeps every member's id.
 * Give the same [memo] to later calls and only the regions that changed are solved again.
 */
class LayoutRouter(
    private val layout: BlueprintLayout<*>,
    private val options: RouteOptions = RouteOptions(),
    private val memo: RouteMemo = RouteMemo(),
) {
    private val regions = layout.frames.filter { it.parent == null }.associateBy(Frame::key)
    private val home = regions.keys.flatMap { key -> layout.frameMembers[key].orEmpty().map { it to key } }.toMap()
    private val nested = layout.frames.associateBy(Frame::key)

    fun route(edges: List<BlueprintEdge>): List<Link> {
        val work = plan(edges)
        return work.links(work.scenes.flatMap { scene ->
            memo.recall(scene) ?: scene.router(options).route(scene.requests).also { memo.keep(scene, it) }
        })
    }

    /** Same answer as [route], with [pause] called between wires so that a single-threaded host stays responsive. */
    suspend fun route(edges: List<BlueprintEdge>, pause: suspend () -> Unit): List<Link> {
        val work = plan(edges)
        return work.links(work.scenes.flatMap { scene ->
            memo.recall(scene) ?: scene.router(options).route(scene.requests, pause).also { memo.keep(scene, it) }
        })
    }

    private fun plan(edges: List<BlueprintEdge>): RouteWork {
        val drawn = edges.filter { it.from in layout.cards && it.to in layout.cards }
        val (crossing, inside) = drawn.partition(::crosses)
        val trunks = RegionGates(regions).trunks(crossing.groupBy(::trunkOf) { it.id })
        val requests = HashMap<String?, MutableList<RouteRequest>>()
        inside.forEach { edge ->
            val region = home[edge.from]?.takeIf { it == home[edge.to] }
            requests.getOrPut(region, ::mutableListOf) += RouteRequest(edge.id, exit(edge), entry(edge))
        }
        val gates = trunks.associateBy(Trunk::key)
        crossing.forEach { edge ->
            val trunk = gates.getValue(trunkOf(edge))
            val leaving = RouteRequest(departure(edge.id), exit(edge), inward(trunk.exit))
            val coming = RouteRequest(arrival(edge.id), inward(trunk.entry), entry(edge))
            requests.getOrPut(trunk.key.from, ::mutableListOf) += leaving
            requests.getOrPut(trunk.key.to, ::mutableListOf) += coming
        }
        val scenes = requests.map { (region, wires) -> RouteScene(boxes(region), wires, regions[region]?.let(::box)) }
        val streets = RouteScene(regions.values.map(::box), trunks.map(Trunk::request), bounds = null)
        return RouteWork(drawn, trunks, scenes + streets)
    }

    private fun crosses(edge: BlueprintEdge): Boolean {
        val from = home[edge.from]
        val to = home[edge.to]
        return from != null && to != null && from != to
    }

    private fun trunkOf(edge: BlueprintEdge) = TrunkKey(home.getValue(edge.from), home.getValue(edge.to), edge.family)

    private fun exit(edge: BlueprintEdge): RouteEnd = end(edge.from, edge.fromPort, provides = true)

    private fun entry(edge: BlueprintEdge): RouteEnd = end(edge.to, edge.toPort, provides = false)

    private fun end(card: String, port: String?, provides: Boolean): RouteEnd {
        val (x, y) = BlueprintEngine.anchor(layout.cards, card, port, provides)
        return RouteEnd(x, y, if (provides) RouteSide.Right else RouteSide.Left, card)
    }

    /** A gate seen from inside its region, where the wire meets it from the other side. */
    private fun inward(gate: RouteEnd): RouteEnd = RouteEnd(gate.x, gate.y, gate.side.opposite)

    /** The cards and title strips of a region. Without a region, every card and title of the layout. */
    private fun boxes(region: String?): List<RouteBox> {
        val cards = layout.cards.values.filter { region == null || home[it.id] == region }.map { box(it.id, it) }
        val titles = layout.frames.filter { region == null || rootOf(it) == region }.map { frame ->
            val bottom = frame.y + BlueprintEngine.FrameTop - TitleGap
            RouteBox("title:${frame.key}", frame.x, frame.y, frame.x + frame.width, bottom)
        }
        return cards + titles
    }

    private fun rootOf(frame: Frame): String =
        generateSequence(frame) { inner -> inner.parent?.let(nested::get) }.last().key

    private fun box(frame: Frame) = box(frame.key, frame)

    private fun box(id: String, bounds: Bounds) =
        RouteBox(id, bounds.x, bounds.y, bounds.x + bounds.width, bounds.y + bounds.height)

    companion object {
        /** A title strip keeps its clearance inside its own frame top, so the first row's ports stay reachable. */
        private const val TitleGap = 10.0

        fun departure(edge: String): String = "$edge@out"

        fun arrival(edge: String): String = "$edge@in"
    }
}
