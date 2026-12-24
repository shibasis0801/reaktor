package dev.shibasis.reaktor.blueprint.routing

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkPart
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LayoutRouterTest {
    private val north = region("north", x = 0.0, y = 0.0)
    private val east = region("east", x = 1500.0, y = 0.0)
    private val south = region("south", x = 0.0, y = 900.0)
    private val regions = listOf(north, east, south)
    private val layout = BlueprintLayout(
        key = "test",
        cards = regions.flatMap { it.second }.associateBy(Card::id),
        frames = regions.map { it.first },
        links = emptyList(),
        width = 3000.0,
        height = 2000.0,
    )
    private val edges = listOf(
        BlueprintEdge("inside", "north0", "north8", family = "solid"),
        BlueprintEdge("a", "north0", "east4", family = "solid"),
        BlueprintEdge("b", "north5", "east1", family = "solid"),
        BlueprintEdge("back", "east3", "north2", family = "solid"),
        BlueprintEdge("other", "north1", "east2", family = "dotted"),
        BlueprintEdge("down", "north7", "south1", family = "solid"),
        BlueprintEdge("up", "south8", "north4", family = "solid"),
    )
    private val links = LayoutRouter(layout).route(edges)

    @Test
    fun everyWireIsDrawnAndEveryTrunkKeepsItsMembers() {
        val drawn = links.filter { it.part != LinkPart.Trunk }.flatMap(Link::members).toSet()
        assertEquals(edges.map { it.id }.toSet(), drawn)
        val trunks = links.filter { it.part == LinkPart.Trunk }.associate { it.id to it.members }
        assertEquals(
            mapOf(
                "trunk:north>east:solid" to listOf("a", "b"),
                "trunk:east>north:solid" to listOf("back"),
                "trunk:north>east:dotted" to listOf("other"),
                "trunk:north>south:solid" to listOf("down"),
                "trunk:south>north:solid" to listOf("up"),
            ),
            trunks,
        )
    }

    @Test
    fun aCrossingWireIsOneUnbrokenLineFromCardToCard() {
        val byId = links.associateBy(Link::id)
        for (edge in edges.filter { it.id != "inside" }) {
            val leaving = byId.getValue(LayoutRouter.departure(edge.id))
            val coming = byId.getValue(LayoutRouter.arrival(edge.id))
            val trunk = links.single { it.part == LinkPart.Trunk && edge.id in it.members }
            assertEquals(layout.cards.getValue(edge.from).let { it.x + it.width }, leaving.points.first().first)
            assertEquals(leaving.points.last(), trunk.points.first(), "${edge.id} reaches its gate")
            assertEquals(trunk.points.last(), coming.points.first(), "${edge.id} enters through its gate")
            assertEquals(layout.cards.getValue(edge.to).x, coming.points.last().first)
            assertEquals(edge.from to edge.to, leaving.from to coming.to)
        }
    }

    @Test
    fun noWirePassesThroughACardOrTitleAndNoTrunkEntersARegion() {
        val cards = layout.cards.values.map { RouteBox(it.id, it.x, it.y, it.x + it.width, it.y + it.height) }
        val titles = layout.frames.map { RouteBox("title:${it.key}", it.x, it.y, it.x + it.width, it.y + 30.0) }
        val areas = layout.frames.map { RouteBox(it.key, it.x, it.y, it.x + it.width, it.y + it.height) }
        links.forEach { link -> assertEquals(emptyList(), pierced(link.points, cards + titles), link.id) }
        links.filter { it.part == LinkPart.Trunk }
            .forEach { assertEquals(emptyList(), pierced(it.points, areas), it.id) }
    }

    @Test
    fun onlyAChangedRegionIsSolvedAgain() {
        val memo = RouteMemo()
        val first = LayoutRouter(layout, memo = memo).route(edges)
        val tall = layout.cards.getValue("south0").let { it.copy(height = 200.0) }
        val second = LayoutRouter(layout.copy(cards = layout.cards + (tall.id to tall)), memo = memo).route(edges)
        val untouched = first.filter { it.members.none { id -> id == "down" || id == "up" } }
        assertTrue(second.containsAll(untouched))
        assertEquals(first, LayoutRouter(layout, memo = memo).route(edges))
    }

    @Test
    fun wiresOfUnknownCardsAreLeftOut() {
        val stray = BlueprintEdge("stray", "north0", "nowhere")
        assertEquals(links, LayoutRouter(layout).route(edges + stray))
    }

    private fun region(key: String, x: Double, y: Double): Pair<Frame, List<Card>> {
        val cards = lattice(columns = 3, rows = 3).map { box ->
            val name = key + box.id.removePrefix("card")
            Card(name, x + box.left + 48.0, y + box.top + 72.0, 272.0, 92.0, emptyList(), 0)
        }
        val frame = Frame(key, key, x, y, 1088.0, 484.0, cards.map(Card::id).toSet(), emptyList(), false)
        return frame to cards
    }
}
