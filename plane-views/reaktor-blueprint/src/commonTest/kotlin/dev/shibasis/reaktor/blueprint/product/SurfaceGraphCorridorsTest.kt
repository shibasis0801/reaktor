package dev.shibasis.reaktor.blueprint.product

import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SurfaceGraphCorridorsTest {
    private fun frame(key: String, nodes: Set<String>, parent: String? = null) =
        Frame(key, key, 0.0, 0.0, 400.0, 300.0, nodes, emptyList(), false, parent)

    private fun wire(
        id: String,
        from: String,
        to: String,
        members: Int = 1,
        cross: Boolean = false,
        curve: Boolean = true,
    ) = Link(
        id, from, to, null, null, LinkKind.Wire, List(members) { "$id-$it" }, emptyList(), cross = cross, curve = curve,
    )

    private val frames = listOf(
        frame("system", setOf("gateway")),
        frame("api", setOf("router"), parent = "system"),
        frame("handlers", setOf("login", "logout"), parent = "api"),
        frame("store", setOf("users", "tokens"), parent = "system"),
        frame("billing", setOf("ledger")),
        frame("worker", setOf("charge"), parent = "billing"),
    )
    private val bannered = BooleanArray(frames.size) { frames[it].parent == null }

    private fun pairs(plan: SurfaceGraphCorridors, within: List<Frame> = frames) = (0 until plan.size).map { n ->
        val ends = setOf(within[plan.from(n)].key, within[plan.to(n)].key)
        Triple(ends, plan.hub(n).takeIf { it >= 0 }?.let { within[it].key }, plan.counts[n])
    }

    @Test fun wiresBetweenBanneredFramesShareOneCorridorWhetherOrNotTheyCrossARoot() {
        val links = listOf(wire("w1", "login", "charge", members = 2, cross = true), wire("w2", "users", "ledger"))
        val plan = SurfaceGraphCorridors.plan(frames, links, bannered)
        assertEquals(listOf(Triple(setOf("system", "billing"), null, 3)), pairs(plan))
        assertTrue(plan.ride.all { it })
    }

    @Test fun wiresInsideOneFrameBundleBetweenTheChildrenOfTheirLowestCommonFrame() {
        val links = listOf(
            wire("a", "login", "users"),
            wire("b", "logout", "tokens"),
            wire("c", "router", "users"),
            wire("d", "tokens", "login"),
        )
        val plan = SurfaceGraphCorridors.plan(frames, links, bannered)
        assertEquals(listOf(Triple(setOf("api", "store"), "system", 4)), pairs(plan),
            "Handlers sits inside Api, so every wire meets Store at Api, under System")
        assertTrue(plan.ride.all { it })
    }

    @Test fun corridorsAreOrderedByHowManyWiresRideThem() {
        val links = listOf(wire("one", "users", "ledger"), wire("many", "login", "users", members = 5))
        val plan = SurfaceGraphCorridors.plan(frames, links, bannered)
        assertEquals(listOf(5, 1), plan.counts.toList())
        assertEquals("system", frames[plan.hub(0)].key)
        assertEquals(-1, plan.hub(1))
    }

    @Test fun aWireWithoutTwoDistinctFramesKeepsItsOwnLine() {
        val links = listOf(
            wire("same-frame", "login", "logout"),
            wire("into-ancestor", "gateway", "login"),
            wire("loose", "login", "outside"),
            wire("straight", "login", "charge", cross = true, curve = false),
        )
        val plan = SurfaceGraphCorridors.plan(frames, links, bannered)
        assertEquals(0, plan.size)
        assertFalse(plan.ride.any { it }, "${plan.ride.toList()}")
    }

    @Test fun aNodeListedByNestedFramesBelongsToTheDeepestOne() {
        val nested = frames + listOf(
            frame("again", setOf("login"), parent = "handlers"),
            frame("beside", setOf("x"), parent = "handlers"),
        )
        val tops = BooleanArray(nested.size) { nested[it].parent == null }
        val plan = SurfaceGraphCorridors.plan(nested, listOf(wire("w", "login", "x")), tops)
        assertEquals(listOf(Triple(setOf("again", "beside"), "handlers", 1)), pairs(plan, nested),
            "Read from Handlers, login would sit in the common frame and keep its own line")
    }

    @Test fun aMalformedParentCycleEndsInsteadOfLooping() {
        val looped = listOf(frame("x", setOf("p"), parent = "y"), frame("y", setOf("q"), parent = "x"))
        val plan = SurfaceGraphCorridors.plan(looped, listOf(wire("w", "p", "q")), booleanArrayOf(false, false))
        assertEquals(0, plan.size)
    }

    @Test fun highFanoutOrthogonalInterFrameTrunksCollapseIntoCorridors() {
        val bundledOrthogonal = listOf(wire("trunk", "login", "charge", members = 6, cross = true, curve = false))
        val bundledPlan = SurfaceGraphCorridors.plan(frames, bundledOrthogonal, bannered)
        assertEquals(listOf(Triple(setOf("system", "billing"), null, 6)), pairs(bundledPlan))
        assertTrue(bundledPlan.ride.all { it })

        val multiOrthogonal = listOf(
            wire("o1", "login", "charge", cross = true, curve = false),
            wire("o2", "logout", "charge", cross = true, curve = false),
            wire("o3", "users", "ledger", cross = true, curve = false),
        )
        val multiPlan = SurfaceGraphCorridors.plan(frames, multiOrthogonal, bannered)
        assertEquals(listOf(Triple(setOf("system", "billing"), null, 3)), pairs(multiPlan))
        assertTrue(multiPlan.ride.all { it })
    }

    @Test fun fiveThousandCardsAndTenThousandWiresPlanIntoBoundedCorridors() {
        val big = buildList {
            for (system in 0 until 10) {
                add(frame("s$system", setOf("s$system-gate")))
                for (part in 0 until 5) {
                    val members = (0 until 100).map { "s$system-p$part-n$it" }.toSet()
                    add(frame("s$system-p$part", members, "s$system"))
                }
            }
        }
        val links = (0 until 10_000).map { i ->
            wire("w$i", "s${i % 10}-p${i % 5}-n${i % 100}", "s${(i / 7) % 10}-p${(i / 3) % 5}-n${(i / 11) % 100}")
        }
        val plan = SurfaceGraphCorridors.plan(big, links, BooleanArray(big.size) { big[it].parent == null })
        assertTrue(plan.size <= 45 + 100, "At most one corridor per pair of systems and per pair of parts in a system")
        assertEquals(links.size, plan.counts.sum() + plan.ride.count { !it })
    }
}
