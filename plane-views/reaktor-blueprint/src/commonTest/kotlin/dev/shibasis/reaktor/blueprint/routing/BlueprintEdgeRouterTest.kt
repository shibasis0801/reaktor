package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlueprintEdgeRouterTest {
    @Test
    fun aClearRowIsOneStraightLine() {
        val boxes = lattice(columns = 2, rows = 1)
        val route = route(boxes, "card0", "card1")
        assertEquals(RouteTier.Direct, route.tier)
        assertEquals(listOf(272.0 to 18.0, 360.0 to 18.0), route.points)
    }

    @Test
    fun neighbouringColumnsNeedOneLane() {
        val boxes = lattice(columns = 2, rows = 3)
        val route = route(boxes, "card0", "card5")
        assertEquals(RouteTier.ThreeSegment, route.tier)
        assertEquals(4, route.points.size)
        assertTrue(route.points[1].first in 290.0..342.0, "the lane keeps both stubs: ${route.points}")
    }

    @Test
    fun aCardInTheWayIsGoneAround() {
        val boxes = lattice(columns = 3, rows = 3)
        val route = route(boxes, "card3", "card5")
        assertEquals(RouteTier.FiveSegment, route.tier)
        assertEquals(emptyList(), pierced(route.points, boxes))
    }

    @Test
    fun aWireKeepsItsDirectionWhenTheTargetIsBehind() {
        val boxes = lattice(columns = 3, rows = 3)
        val route = route(boxes, "card5", "card3")
        val from = boxes.first { it.id == "card5" }
        val to = boxes.first { it.id == "card3" }
        assertEquals(from.right to from.top + 18.0, route.points.first())
        assertEquals(to.left to to.top + 18.0, route.points.last())
        assertTrue(route.points[1].first > from.right && route.points[route.points.size - 2].first < to.left)
        assertEquals(emptyList(), pierced(route.points, boxes))
    }

    @Test
    fun aWallTakesASearch() {
        val from = RouteBox("from", 0.0, 0.0, 100.0, 60.0)
        val to = RouteBox("to", 600.0, 0.0, 700.0, 60.0)
        val walls = listOf(
            RouteBox("high", 200.0, -400.0, 230.0, 80.0),
            RouteBox("low", 300.0, -20.0, 330.0, 500.0),
            RouteBox("last", 420.0, -400.0, 450.0, 90.0),
        )
        val request = RouteRequest("wire", from.out(), to.into())
        val route = BlueprintEdgeRouter(listOf(from, to) + walls).route(listOf(request)).single()
        assertEquals(RouteTier.Search, route.tier)
        assertEquals(emptyList(), pierced(route.points, listOf(from, to) + walls))
        assertSquare(route)
    }

    @Test
    fun aSealedCardGetsStubsInsteadOfAWireThroughTheWall() {
        val from = RouteBox("from", 0.0, 0.0, 100.0, 60.0)
        val to = RouteBox("to", 900.0, 0.0, 1000.0, 60.0)
        val cell = listOf(
            RouteBox("top", 800.0, -120.0, 1100.0, -60.0),
            RouteBox("bottom", 800.0, 120.0, 1100.0, 180.0),
            RouteBox("left", 800.0, -120.0, 840.0, 180.0),
            RouteBox("right", 1060.0, -120.0, 1100.0, 180.0),
        )
        val request = RouteRequest("wire", from.out(), to.into())
        val route = BlueprintEdgeRouter(listOf(from, to) + cell).route(listOf(request)).single()
        assertEquals(RouteTier.Stub, route.tier)
        assertEquals(listOf(100.0 to 18.0, 118.0 to 18.0), route.points)
        assertEquals(listOf(882.0 to 18.0, 900.0 to 18.0), route.arrival)
        assertEquals(emptyList(), pierced(route.points, cell) + pierced(route.arrival, cell))
    }

    @Test
    fun wiresFromOnePortFanOutWithoutCrossing() {
        val boxes = lattice(columns = 2, rows = 7)
        val source = boxes.first { it.id == "card6" }
        val requests = listOf(1, 3, 5, 9, 11, 13)
            .map { slot -> RouteRequest("to$slot", source.out(), boxes[slot].into()) }
        val routes = BlueprintEdgeRouter(boxes).route(requests)
        routes.forEachIndexed { at, first ->
            routes.drop(at + 1).forEach { assertEquals(0, crossings(first, it), "${first.id} × ${it.id}") }
        }
        val down = routes.filter { it.id in setOf("to9", "to11", "to13") }.map { it.points[1].first }
        val apart = down.zipWithNext().all { (near, far) -> near - far >= 7.0 - 1e-6 }
        assertTrue(apart, "the farthest turns off first: $down")
    }

    @Test
    fun aBusyRegionNeverTouchesACard() {
        val random = Random(7)
        val boxes = lattice(columns = 8, rows = 12, missing = setOf(5, 17, 40, 41, 77))
        val requests = List(260) { at ->
            val from = boxes.random(random)
            val to = boxes.filter { it.id != from.id }.random(random)
            RouteRequest("wire$at", from.out(random.nextInt(1, 5)), to.into(random.nextInt(1, 5)))
        }
        val routes = BlueprintEdgeRouter(boxes).route(requests)
        assertEquals(requests.map { it.id }, routes.map { it.id })
        routes.zip(requests).forEach { (route, request) ->
            assertTrue(route.tier != RouteTier.Stub, "${route.id} found no path")
            assertSquare(route)
            assertEquals(emptyList(), pierced(route.points, boxes), "${route.id} ${route.tier}")
            assertEquals(request.from.x to request.from.y, route.points.first())
            assertEquals(request.to.x to request.to.y, route.points.last())
        }
        val grown = boxes.map { RouteBox(it.id, it.left - 9.9, it.top - 9.9, it.right + 9.9, it.bottom + 9.9) }
        routes.forEach { route ->
            val between = route.points.drop(1).dropLast(1)
            assertEquals(emptyList(), pierced(between, grown), "${route.id} keeps its distance")
        }
    }

    @Test
    fun theSameSceneAlwaysGivesTheSameWires() {
        val boxes = lattice(columns = 5, rows = 5)
        val requests = List(40) { at -> RouteRequest("w$at", boxes[at % 25].out(), boxes[(at * 7 + 3) % 25].into()) }
            .filter { it.from.owner != it.to.owner }
        assertEquals(BlueprintEdgeRouter(boxes).route(requests), BlueprintEdgeRouter(boxes).route(requests))
    }

    @Test
    fun closeCardsShareTheGapBetweenThem() {
        val from = RouteBox("from", 0.0, 0.0, 100.0, 60.0)
        val to = RouteBox("to", 124.0, 100.0, 224.0, 160.0)
        val request = RouteRequest("wire", from.out(), to.into())
        val route = BlueprintEdgeRouter(listOf(from, to)).route(listOf(request)).single()
        assertTrue(route.points.drop(1).dropLast(1).all { abs(it.first - 112.0) < 1e-6 }, "${route.points}")
    }

    private fun route(boxes: List<RouteBox>, from: String, to: String): EdgeRoute {
        val byId = boxes.associateBy(RouteBox::id)
        return BlueprintEdgeRouter(boxes)
            .route(listOf(RouteRequest("wire", byId.getValue(from).out(), byId.getValue(to).into()))).single()
    }

    @Test
    fun aStubWithNoRoomStopsAtTheBoxInItsWay() {
        val wall = RouteBox("wall", 2.0, -20.0, 20.0, 20.0)
        val request = RouteRequest("w", RouteEnd(0.0, 0.0, RouteSide.Right), RouteEnd(80.0, 0.0, RouteSide.Left))
        val route = BlueprintEdgeRouter(listOf(wall)).route(listOf(request)).single()
        assertEquals(RouteTier.Stub, route.tier)
        assertTrue(route.points.all { (x, _) -> x <= wall.left }, "${route.points}")
        assertTrue(route.arrival.all { (x, _) -> x >= wall.right }, "${route.arrival}")
        assertEquals(0.0 to 0.0, route.points.first())
        assertEquals(80.0 to 0.0, route.arrival.last())
    }

    @Test
    fun aHugeGridIsRefusedInsteadOfAllocated() {
        val boxes = (0 until 60).flatMap { row ->
            (0 until 60).map { at ->
                val x = at * 40.0 + (row % 7) * 3
                val y = row * 40.0 + (at % 5) * 3
                RouteBox("$row:$at", x, y, x + 20, y + 20)
            }
        }
        val start = RouteEnd(-60.0, 300.0, RouteSide.Right)
        val request = RouteRequest("w", start, RouteEnd(2600.0, 2100.0, RouteSide.Left))
        val route = BlueprintEdgeRouter(boxes, RouteOptions(gridLimit = 1)).route(listOf(request)).single()
        assertTrue(route.tier != RouteTier.Search)
        assertTrue(route.points.isNotEmpty())
    }
}
