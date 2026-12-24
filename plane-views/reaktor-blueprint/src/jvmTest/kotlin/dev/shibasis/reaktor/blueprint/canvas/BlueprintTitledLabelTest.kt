package dev.shibasis.reaktor.blueprint.canvas

import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.layout.StickyRegionLayouter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlueprintTitledLabelTest {
    @Test
    fun formatTitledLabelInsertsBreakHintsAtSemanticDelimitersAndCamelCase() {
        assertEquals("short", formatTitledLabel("short"))
        assertEquals("social.\u200Bworker", formatTitledLabel("social.worker"))
        assertEquals("verification-\u200Bservice", formatTitledLabel("verification-service"))
        assertEquals("Auth\u200BService", formatTitledLabel("AuthService"))
        assertEquals("HTTP\u200BClient", formatTitledLabel("HTTPClient"))
        assertEquals("api/\u200Bv1/\u200Busers", formatTitledLabel("api/v1/users"))
    }

    @Test
    fun stickyRegionLayouterKeepsResizedCardsOutOfSiblingFrames() {
        val prevCardA = Card("a", 20.0, 50.0, 120.0, 60.0, emptyList(), 0)
        val prevCardB = Card("b", 220.0, 50.0, 120.0, 60.0, emptyList(), 0)
        val prevFrameA = Frame("fA", "Alpha", 2.0, 6.0, 156.0, 122.0, setOf("a"), emptyList(), false)
        val prevFrameB = Frame("fB", "Beta", 202.0, 6.0, 156.0, 122.0, setOf("b"), emptyList(), false)
        val previous = BlueprintLayout(
            key = "prev",
            cards = mapOf("a" to prevCardA, "b" to prevCardB),
            frames = listOf(prevFrameA, prevFrameB),
            links = emptyList(),
            width = 400.0,
            height = 200.0,
        )

        val grownCardA = prevCardA.copy(width = 240.0)
        val next = previous.copy(
            key = "next",
            cards = mapOf("a" to grownCardA, "b" to prevCardB),
        )
        val settled = StickyRegionLayouter.settle(previous, next)
        val settledA = settled.frames.single { it.key == "fA" }
        val settledB = settled.frames.single { it.key == "fB" }
        val cardA = settled.cards.getValue("a")
        val cardB = settled.cards.getValue("b")

        assertTrue(cardA.x >= settledA.x && cardA.x + cardA.width <= settledA.x + settledA.width)
        assertTrue(cardB.x >= settledB.x && cardB.x + cardB.width <= settledB.x + settledB.width)
        val framesOverlap = settledA.x < settledB.x + settledB.width &&
            settledB.x < settledA.x + settledA.width &&
            settledA.y < settledB.y + settledB.height &&
            settledB.y < settledA.y + settledA.height
        assertFalse(framesOverlap, "Sibling frames must never overlap after settling: $settledA vs $settledB")
    }
}
