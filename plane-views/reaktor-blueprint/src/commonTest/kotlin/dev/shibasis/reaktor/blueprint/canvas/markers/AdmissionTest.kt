package dev.shibasis.reaktor.blueprint.canvas.markers

import androidx.compose.ui.unit.IntSize
import dev.shibasis.composeflow.model.Viewport
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.canvas.MaxVisibleMarkers
import dev.shibasis.reaktor.blueprint.canvas.selectVisibleMarkers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdmissionTest {
    private val size = IntSize(800, 600)
    private val card = Card("target", 40.0, 30.0, 120.0, 100.0, emptyList(), 0)

    @Test
    fun mapAndDenseDetailUseTheSameEntryAndExitOnBothSidesOfABoundary() {
        val map = ZoomBand()
        val levels = listOf(.179, .18, .17, .16, .159, .45, .44, .39, .389, .449, .45, .1)
        assertEquals(listOf(0, 1, 1, 1, 0, 2, 2, 2, 1, 1, 2, 0), levels.map { map.level(it, true, false) })
        val dense = ZoomBand()
        assertEquals(listOf(0, 2, 2, 0), listOf(.17, .18, .16, .15).map { dense.level(it, false, true) })
        assertEquals(2, dense.level(.01, false, false))
    }

    @Test
    fun cssEligibilityHasDistinctEntryAndExitRegardlessOfPhysicalDensity() {
        for (density in listOf(1f, 1.5f, 2f)) {
            fun selected(zoom: Double, retained: Boolean) = selectVisibleMarkers(
                listOf(card), Viewport(0.0, 0.0, zoom * density), size, density,
                retained = if (retained) setOf(card.id) else emptySet(),
            )
            assertTrue(selected(.239, false).isEmpty())
            assertEquals(listOf(0), selected(.24, false))
            assertEquals(listOf(0), selected(.22, true))
            assertTrue(selected(.219, true).isEmpty())
        }
    }

    @Test
    fun sharedCapAndTieBreakAreIndependentOfOrderAndRememberStableIds() {
        val cards = List(600) { card.copy(id = "id-${it.toString().padStart(3, '0')}") }
        fun admitted(input: List<Card>) = selectVisibleMarkers(
            input, Viewport(0.0, 0.0, 1.0), size, 1f, maxMarkers = 900,
            priorityIndices = setOf(input.indexOf(cards.last())),
            pinnedIndices = setOf(input.indexOf(cards[598])),
            retained = setOf(cards[597].id),
        ).map { input[it].id }
        val admitted = admitted(cards)
        assertEquals(MaxVisibleMarkers, admitted.size)
        assertEquals(listOf("id-599", "id-598", "id-597", "id-000"), admitted.take(4))
        assertEquals(admitted, admitted(cards.reversed()))
    }

    @Test
    fun pinsBypassSizeOnlyAndNeitherRetentionNorPriorityAdmitsInvisibleCards() {
        val cards = listOf(card, card.copy(id = "away", x = -200.0), card.copy(id = "zero", width = 0.0))
        fun visible(zoom: Double, cap: Int) = selectVisibleMarkers(
            cards, Viewport(0.0, 0.0, zoom), size, 1f, minZoom = .1, maxMarkers = cap,
            priorityIndices = setOf(1), pinnedIndices = setOf(0, 1, 2), retained = setOf(card.id, "away"),
        )
        assertEquals(listOf(0), visible(.095, 1))
        assertTrue(visible(.089, 1).isEmpty())
        assertTrue(visible(.1, 0).isEmpty())
        assertTrue(visible(Double.NaN, 1).isEmpty())
    }
}
