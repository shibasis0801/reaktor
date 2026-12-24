package dev.shibasis.reaktor.blueprint.canvas

import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphHopsTest {
    private fun card(id: String, column: Int, row: Int) =
        Card(id, column * 300.0, row * 140.0, 240.0, 96.0, emptyList(), 0)

    private fun link(from: String, to: String, reversed: Boolean = false) =
        Link("$from>$to", from, to, null, null, LinkKind.Wire, listOf("$from>$to"), emptyList(), reversed = reversed)

    private fun fifty(): Pair<List<Card>, List<Link>> {
        val cards = (0 until 50).map { card("n$it", it % 8, it / 8) }
        val links = buildList {
            for (chain in 0 until 5) {
                for (step in 0 until 7) add(link("n${chain * 8 + step}", "n${chain * 8 + step + 1}"))
            }
            add(link("n0", "n9"))
            add(link("n9", "n18"))
            add(link("n17", "n2"))
            add(link("n30", "n25"))
            add(link("n33", "n41", reversed = true))
            add(link("n44", "n44"))
        }
        return cards to links
    }

    @Test fun tabAloneVisitsEveryOneOfFiftyCardsOnceThenWraps() {
        val (cards, links) = fifty()
        val hops = GraphHops.of(cards, links)
        var at: String? = null
        val visited = (0 until 50).map { hops.downstream(at)!!.also { next -> at = next } }
        assertEquals(cards.map { it.id }.toSet(), visited.toSet(), "Every card must be reachable with Tab alone")
        assertEquals(50, visited.distinct().size, "No card may be visited twice before the walk wraps")
        assertEquals(visited.first(), hops.downstream(at), "The walk wraps from the last card to the first")
        val back = (0 until 50).map { hops.upstream(at)!!.also { previous -> at = previous } }
        assertEquals(visited.reversed().drop(1) + visited.last(), back, "Shift+Tab retraces Tab exactly")
    }

    @Test fun everyWireOutsideACyclePointsDownstreamInTheWalk() {
        val (cards, links) = fifty()
        val order = GraphHops.of(cards, links).order
        val place = order.withIndex().associate { it.value to it.index }
        val cycle = (25..30).map { "n$it" }.toSet()
        links.filter { it.from != it.to && !(it.from in cycle && it.to in cycle) }.forEach { wire ->
            val from = if (wire.reversed) wire.to else wire.from
            val to = if (wire.reversed) wire.from else wire.to
            assertTrue(place.getValue(from) < place.getValue(to), "$from feeds $to, so it must come first: $order")
        }
    }

    @Test fun theWalkFollowsAChainBeforeBackingUpToTheNextBranch() {
        val cards = listOf(card("root", 0, 0), card("left", 1, 0), card("leaf", 2, 0), card("right", 1, 1))
        val links = listOf(link("root", "left"), link("left", "leaf"), link("root", "right"))
        assertEquals(listOf("root", "left", "leaf", "right"), GraphHops.of(cards, links).order)
    }

    @Test fun aWireDrawnReversedStillHopsFromItsDataSource() {
        val cards = listOf(card("drawn-first", 0, 0), card("feeds", 1, 0))
        val hops = GraphHops.of(cards, listOf(link("drawn-first", "feeds", reversed = true)))
        assertEquals(listOf("feeds", "drawn-first"), hops.order)
    }

    @Test fun aCycleIsOneUnitInReadingOrderAfterEverythingThatFeedsIt() {
        val cards = listOf(card("a", 0, 1), card("b", 1, 1), card("feeder", 0, 0), card("after", 2, 1))
        val links = listOf(link("a", "b"), link("b", "a"), link("feeder", "b"), link("b", "after"))
        assertEquals(listOf("feeder", "a", "b", "after"), GraphHops.of(cards, links).order)
    }

    @Test fun anUnknownOrMissingFocusStartsAtTheEnds() {
        val (cards, links) = fifty()
        val hops = GraphHops.of(cards, links)
        assertEquals(hops.order.first(), hops.downstream(null))
        assertEquals(hops.order.last(), hops.upstream(null))
        assertEquals(hops.order.first(), hops.downstream("pin-or-frame-key"))
        assertNull(GraphHops.Empty.downstream(null))
        assertNull(GraphHops.Empty.upstream("n0"))
    }

    @Test fun wiresToCardsOutsideTheGraphAreIgnored() {
        val cards = listOf(card("a", 0, 0), card("b", 1, 0))
        val hops = GraphHops.of(cards, listOf(link("a", "covered"), link("ghost", "b"), link("b", "a")))
        assertEquals(listOf("b", "a"), hops.order)
    }

    @Test fun aFiveThousandCardChainWalksWithoutExhaustingTheStack() {
        val cards = (0 until 5_000).map { card("c$it", it % 70, it / 70) }
        val links = (0 until 4_999).map { link("c${4_999 - it}", "c${4_998 - it}") }
        val order = GraphHops.of(cards, links).order
        assertEquals(5_000, order.size)
        assertEquals("c4999", order.first())
        assertEquals("c0", order.last())
    }
}
