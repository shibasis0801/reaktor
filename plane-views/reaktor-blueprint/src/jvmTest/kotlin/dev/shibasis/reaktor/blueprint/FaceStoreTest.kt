package dev.shibasis.reaktor.blueprint

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class FaceStoreTest {
    @Test
    fun resolveCachesWholeFacesAcrossRepeatedPassesUntilLookRevChanges() {
        val store = FaceStore()
        val cards = List(1_000) { index ->
            Card("card-$index", index * 320.0, 0.0, 260.0, 140.0, emptyList(), 0)
        }
        val frames = listOf(Frame("scope-0", "Scope", -20.0, -40.0, 320_000.0, 240.0, setOf("card-0"), emptyList(), false))
        var cardInvocations = 0
        val cardProvider = CardFaceProvider { card ->
            cardInvocations += 1
            BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, card.id, "Whole face")
        }
        val frameProvider = FrameFaceProvider { BlueprintFrameLook(SurfaceGraphSymbol, "1000 cards") }

        val first = store.resolve(1L, "scene", cards, frames, cardProvider, frameProvider)
        repeat(50) {
            val cached = store.resolve(1L, "scene", cards, frames, cardProvider, frameProvider)
            assertSame(first, cached)
        }
        assertEquals(1L, store.computations)
        assertEquals(1_000, cardInvocations)

        val updated = store.resolve(2L, "scene", cards, frames, cardProvider, frameProvider)
        assertEquals(2L, store.computations)
        assertEquals(2_000, cardInvocations)
        assertEquals(2L, updated.lookRev)
        assertEquals(1_000, updated.cardLooks.size)
    }

    @Test
    fun equalCardsAndPinFocusReuseBaseFacesAcrossReorders() {
        val store = FaceStore()
        val cards = List(50) { Card("n$it", it * 240.0, 0.0, 200.0, 100.0, emptyList(), 0) }
        val updates = mutableMapOf<String, String>()
        val calls = mutableListOf<String>()
        val provider = object : KeyedCardFaceProvider {
            override fun appearance(card: Card) = updates[card.id]
            override fun cardLook(card: Card): BlueprintCardLook {
                calls += card.id
                return BlueprintCardLook(Color.Blue, SurfaceGraphSymbol, card.id, updates[card.id].orEmpty())
            }
        }
        fun resolve(rev: Long, input: List<Card>, port: PinRef? = null) = store.resolve(
            rev, "scene", input, emptyList(), provider, FrameFaceProvider { error("No frame") }, port = port,
        )
        val first = resolve(1L, cards)
        calls.clear()
        assertSame(first, resolve(1L, cards.map { it.copy() }))
        resolve(1L, cards, PinRef("n2", "port"))
        resolve(1L, cards.reversed())
        updates["n4"] = "Updated"
        val last = resolve(2L, cards)
        assertEquals(listOf("n4"), calls)
        assertSame(first.cardLooks[5], last.cardLooks[5])
        assertEquals("Updated", last.cardLooks[4]?.subtitle)
    }
}
