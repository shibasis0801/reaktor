package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintPinLook
import dev.shibasis.reaktor.blueprint.BlueprintRowLook
import dev.shibasis.reaktor.blueprint.Card
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CardCoverTest {
    /** An opened card that lies over all of the second card, a part of the third and none of the first. */
    private val cover = CardCover(
        arrayOf(
            card("far", 0.0, 0.0),
            card("under", 300.0, 200.0),
            card("half", 460.0, 200.0),
            card("open", 280.0, 100.0, 220.0, 400.0),
        ),
        listOf(look(), look(), look(), look(rows = 3)),
    )

    @Test
    fun onlyACardThatIsCompletelyCoveredIsHidden() {
        assertEquals(listOf(false, true, false, false), (0..3).map(cover::hides))
        assertEquals(listOf(false, true, true, false), (0..3).map(cover::touches))
    }

    @Test
    fun aCoveredCardKnowsWhatLiesOverIt() {
        assertEquals(listOf(emptyList(), listOf(3), listOf(3), emptyList()), (0..3).map(cover::over))
    }

    @Test
    fun closedCardsCoverNothing() {
        val closed = CardCover(arrayOf(card("one", 0.0, 0.0), card("two", 10.0, 10.0)), listOf(look(), look()))
        assertFalse(closed.touches(0))
        assertTrue(closed.over(0).isEmpty())
    }

    private fun card(id: String, x: Double, y: Double, width: Double = 100.0, height: Double = 60.0) =
        Card(id, x, y, width, height, emptyList(), 0)

    private fun look(rows: Int = 0) = BlueprintCardLook(Color.Cyan, null, "Card", "", rows = List(rows) {
        BlueprintRowLook("row$it", BlueprintPinLook(Color.Cyan, "Row", Color.White, false))
    })
}
