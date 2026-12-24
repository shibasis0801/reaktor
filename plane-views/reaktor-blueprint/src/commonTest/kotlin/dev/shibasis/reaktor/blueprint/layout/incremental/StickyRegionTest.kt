package dev.shibasis.reaktor.blueprint.layout.incremental

import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.graph.Detail
import dev.shibasis.reaktor.blueprint.graph.GraphLayout
import dev.shibasis.reaktor.blueprint.graph.LayoutRequest
import dev.shibasis.reaktor.blueprint.layout.GridFrameLayouter
import dev.shibasis.reaktor.blueprint.layout.StickyRegionLayouter
import kotlinx.coroutines.CancellationException
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StickyRegionTest {
    private fun plan(count: Int): GraphLayout {
        val tasks = (count downTo 1).map { BlueprintNode("task-$it", 0) }
        return BlueprintEngine.layout(
            LayoutRequest(Detail.Ports, after = "after "),
            listOf(BlueprintGroup("plan", "Plan", tasks)),
            listOf(BlueprintEdge("dependency", "task-1", "task-$count")),
            1.6, GridFrameLayouter,
        )
    }

    @Test
    fun tenEditsPreserveEveryUntouchedSiblingWithoutOverlaps() {
        val initial = plan(12)
        var prior = initial
        repeat(10) { index ->
            val count = 13 + index
            val next = StickyRegionLayouter.settle(prior, plan(count))
            val squared = prior.cards.values.sumOf { old ->
                val now = next.cards.getValue(old.id)
                val dx = old.x - now.x
                val dy = old.y - now.y
                dx * dx + dy * dy
            }
            val rms = sqrt(squared / prior.cards.size)
            assertTrue(rms / prior.width < 0.05)
            assertEquals(0.0, rms)
            assertEquals(count, next.cards.size)
            val added = next.cards.getValue("task-$count")
            for (card in prior.cards.values) {
                assertFalse(added.x < card.x + card.width && card.x < added.x + added.width &&
                    added.y < card.y + card.height && card.y < added.y + added.height)
            }
            assertEquals(added.id, next.links.single().to)
            assertTrue(next.links.single().points.isNotEmpty())
            prior = next
        }
        assertEquals(initial.cards, StickyRegionLayouter.settle(prior, initial).cards)
    }

    @Test
    fun aGrowingCardMovesOnlyItselfAndCancellationLeavesTheCommittedLayoutUntouched() {
        val prior = plan(8)
        val canonical = plan(9)
        val old = prior.cards.values.minBy { it.x + it.y }
        val changed = canonical.copy(cards = canonical.cards.mapValues { (id, card) ->
            if (id == old.id) card.copy(width = prior.width, height = prior.height) else card
        })
        val before = prior.cards.toMap()
        var checks = 0
        assertFailsWith<CancellationException> {
            StickyRegionLayouter.settle(prior, changed) {
                if (++checks == 4) throw CancellationException("Superseded")
            }
        }
        assertEquals(before, prior.cards)
        val result = StickyRegionLayouter.settle(prior, changed)
        val grown = result.cards.getValue(old.id)
        for (sibling in before.values.filter { it.id != old.id }) {
            assertEquals(sibling, result.cards.getValue(sibling.id))
            assertFalse(grown.x < sibling.x + sibling.width && sibling.x < grown.x + grown.width &&
                grown.y < sibling.y + sibling.height && sibling.y < grown.y + grown.height)
        }
        assertEquals(before, prior.cards)
    }

    @Test
    fun changingTheProjectionOrLayoutModeStartsFresh() {
        val layout = plan(4)
        assertFalse(StickyRegionLayouter.compatible(layout, layout.copy(key = layout.key.copy(nested = true))))
        assertFalse(StickyRegionLayouter.compatible(layout, layout.copy(key = LayoutRequest(Detail.Islands))))
        assertTrue(StickyRegionLayouter.compatible(layout, layout.copy(key = layout.key.copy(aspect = 1.5))))
    }

    @Test
    fun nestedSiblingFramesNeverOverlapAfterCardGrowthOrAddition() {
        fun nested(extraInLeft: Int, growFirst: Boolean): GraphLayout {
            val leftNodes = (1..(2 + extraInLeft)).map { i ->
                BlueprintNode(
                    "left-$i",
                    0,
                    rows = if (growFirst && i == 1) 18 else 2,
                )
            }
            val rightNodes = listOf(BlueprintNode("right-1", 0, rows = 2), BlueprintNode("right-2", 0, rows = 2))
            val leftGroup = BlueprintGroup("child-left", "Left", leftNodes)
            val rightGroup = BlueprintGroup("child-right", "Right", rightNodes)
            val parent = BlueprintGroup(
                "parent",
                "Parent",
                listOf(
                    BlueprintNode(leftGroup.key, 0, group = leftGroup),
                    BlueprintNode(rightGroup.key, 0, group = rightGroup),
                ),
            )
            val other = BlueprintGroup("other", "Other", listOf(BlueprintNode("other-1", 0, rows = 2)))
            return BlueprintEngine.layout(
                LayoutRequest(Detail.Ports, nested = true),
                listOf(parent, other),
                listOf(BlueprintEdge("e1", "left-1", "right-1")),
                1.6,
                GridFrameLayouter,
            )
        }
        val before = nested(extraInLeft = 0, growFirst = false)
        val after = nested(extraInLeft = 4, growFirst = true)
        val settled = StickyRegionLayouter.settle(before, after)
        fun overlaps(a: dev.shibasis.reaktor.blueprint.Bounds, b: dev.shibasis.reaktor.blueprint.Bounds) =
            a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
        val byParent = settled.frames.groupBy { it.parent }
        for ((_, siblings) in byParent) {
            siblings.forEachIndexed { idx, a ->
                siblings.take(idx).forEach { b ->
                    assertFalse(overlaps(a, b), "Sibling frames ${a.key} and ${b.key} overlapped: $a vs $b")
                }
            }
        }
        val members = settled.frameMembers
        for (frame in settled.frames) {
            val inside = members[frame.key].orEmpty()
            for (card in settled.cards.values) {
                if (card.id !in inside) {
                    assertFalse(overlaps(frame, card), "Frame ${frame.key} overlapped foreign card ${card.id}")
                }
            }
        }
    }
}
