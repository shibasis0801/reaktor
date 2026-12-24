package dev.shibasis.reaktor.blueprint.layout

import dev.shibasis.reaktor.blueprint.FixedPlacement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RegionLatticeTest {
    private fun region(key: String, count: Int, held: Map<String, Int> = emptyMap()) =
        LatticeRegion(key, (0 until count).map { "$key-$it" }, held)

    private val regions = listOf(region("a", 91), region("b", 75), region("c", 62), region("d", 22), region("e", 2))

    private fun overlaps(a: FixedPlacement, b: FixedPlacement) = a.x < b.x + b.width!! && b.x < a.x + a.width!! &&
        a.y < b.y + b.height!! && b.y < a.y + a.height!!

    @Test
    fun cardsStayInTheirRegionsAndNothingOverlaps() {
        val laid = RegionLattice().place(regions, 1.6)
        assertEquals(regions.sumOf { it.members.size }, laid.cards.size)
        for (region in regions) {
            val box = laid.regions.getValue(region.key)
            for (card in region.members.map(laid.cards::getValue)) {
                assertTrue(card.x >= box.x + 48 && card.x + card.width!! <= box.x + box.width!! - 48)
                assertTrue(card.y >= box.y + 96 && card.y + card.height!! <= box.y + box.height!! - 48)
            }
        }
        val cards = laid.cards.values.toList()
        assertTrue(cards.indices.none { i -> (i + 1 until cards.size).any { overlaps(cards[i], cards[it]) } })
        val boxes = laid.regions.values.toList()
        assertTrue(boxes.indices.none { i -> (i + 1 until boxes.size).any { overlaps(boxes[i], boxes[it]) } })
    }

    @Test
    fun theOrderOfTheRegionsDoesNotMatter() {
        val first = RegionLattice().place(regions, 1.6)
        val second = RegionLattice().place(regions.reversed(), 1.6)
        assertEquals(first.cards, second.cards)
        assertEquals(first.regions, second.regions)
    }

    @Test
    fun aNewMemberTakesAFreeSlotAndMovesNothing() {
        val before = RegionLattice().place(regions, 1.6)
        val grown = regions.map { region ->
            region.copy(members = listOf("${region.key}-new") + region.members, held = before.slots)
        }
        val after = RegionLattice().place(grown, 1.6)
        assertEquals(before.regions, after.regions)
        assertEquals(before.cards, after.cards - grown.map { "${it.key}-new" }.toSet())
    }

    @Test
    fun aRegionKeepsItsSizeUntilItsLastSlotIsTaken() {
        val before = RegionLattice().place(listOf(region("a", 30), region("b", 9)), 1.6)
        assertEquals(10, before.slots["b"])
        val full = RegionLattice().place(listOf(region("a", 30, before.slots), region("b", 10, before.slots)), 1.6)
        assertEquals(before.regions, full.regions)
        val again = RegionLattice().place(listOf(region("a", 30, full.slots), region("b", 10, full.slots)), 1.6)
        assertEquals(full.cards, again.cards)
    }

    @Test
    fun theMapFitsItsAspectClosely() {
        val laid = RegionLattice().place(regions, 1.6)
        val width = laid.regions.values.maxOf { it.x + it.width!! }
        val height = laid.regions.values.maxOf { it.y + it.height!! }
        assertTrue(width / height in 1.1..2.3, "${width / height}")
    }
}
