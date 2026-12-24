package dev.shibasis.reaktor.blueprint.layout

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.LayoutGaps
import dev.shibasis.reaktor.blueprint.LayoutOptions
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LayoutGapsTest {
    private val nodes = List(9) { BlueprintNode("task$it", 0, rows = 4) }
    private val edges = listOf(0 to 4, 1 to 4, 2 to 4, 3 to 4, 4 to 5).map { (from, to) ->
        BlueprintEdge("$from-$to", "task$from", "task$to", family = "after")
    }

    @Test
    fun siblingsKeepTheGutterTheyAreAskedFor() = listOf(28.0, 48.0).forEach { gutter ->
        val options = LayoutOptions(packed = true, fill = true, gaps = LayoutGaps(card = gutter))
        val cards = layout(options).cards.values.toList()
        for ((at, card) in cards.withIndex()) for (other in cards.drop(at + 1)) {
            val gap = apart(card, other)
            assertTrue(gap >= gutter, "${card.id} and ${other.id} are $gap apart, not $gutter")
        }
    }

    @Test
    fun aLayoutWithoutWishesStaysAsItWas() {
        val plain = layout(LayoutOptions())
        val same = layout(LayoutOptions(gaps = LayoutGaps(BlueprintEngine.CardGap, BlueprintEngine.LayerGap)))
        assertEquals(plain.cards, same.cards)
        assertEquals(plain.links, same.links)
    }

    @Test
    fun aGapIsANumberFromZeroOn() {
        assertFailsWith<IllegalArgumentException> { LayoutGaps(card = -1.0) }
        assertFailsWith<IllegalArgumentException> { LayoutGaps(layer = Double.NaN) }
    }

    private fun layout(options: LayoutOptions): BlueprintLayout<String> {
        val track = BlueprintGroup("track", "Track", nodes, wrap = true)
        return BlueprintEngine.layout("gaps", listOf(track), edges, 1.6, LayeredFrameLayouter, options)
    }

    /** The clear space between two cards, beside or above one another. */
    private fun apart(one: Card, other: Card): Double = max(
        max(other.x - one.x - one.width, one.x - other.x - other.width),
        max(other.y - one.y - one.height, one.y - other.y - other.height),
    )
}
