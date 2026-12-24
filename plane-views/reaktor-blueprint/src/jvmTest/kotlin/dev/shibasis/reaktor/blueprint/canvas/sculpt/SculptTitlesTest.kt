@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.use
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class SculptTitlesTest {
    private val clock = TestTimeSource()
    private val measurer = sceneMeasurer()
    private var measured = 0

    /** Every text takes a millisecond to measure, so one frame has the time for eight. */
    private val titles = SculptTitles(
        BlueprintType(FontFamily.Default, FontFamily.Monospace, TextStyle.Default),
        Color.White,
        { text, style, width, lines ->
            measured++
            clock += 1.milliseconds
            measurer.measure(text, style, maxLines = lines, constraints = Constraints(maxWidth = width.toInt()))
        },
        clock,
    )

    @Test
    fun everyTitleArrivesWithinAFewFramesHoweverSlowTheRestOfThemIs() {
        val drawn = List(5) { frame(.18f) }
        assertEquals(listOf(8, 16, 24, 32, 40), drawn)
        assertFalse(titles.late)
        assertEquals(40, measured, "A title that is there is not measured again")
    }

    @Test
    fun titlesNeverVanishWhileTheMapIsZoomed() {
        repeat(5) { frame(.18f) }
        measured = 0
        assertEquals(40, frame(.30f, moves = true))
        assertEquals(2, measured, "A better fit gets less time while the map moves")
        assertTrue(titles.late)
        repeat(5) { assertEquals(40, frame(.30f)) }
        assertFalse(titles.late)
    }

    @Test
    fun aLandmarkTakesTheFreeSideOfItsCard() {
        val card = Rect(200f, 100f, 220f, 107f)
        val above = landmark(card)!!
        assertTrue(above.bottom <= card.top && above.center.x == card.center.x)
        val below = landmark(card, taken = above)!!
        assertTrue(below.top >= card.bottom)
    }

    @Test
    fun onlyACardThatMustBeNamedCoversWhatIsThere() {
        val everything = Rect(0f, 0f, 400f, 200f)
        assertNull(landmark(Rect(200f, 100f, 220f, 107f), taken = everything))
        assertTrue(landmark(Rect(200f, 100f, 220f, 107f), taken = everything, must = true)!!.bottom <= 100f)
        assertTrue(landmark(Rect(200f, 2f, 220f, 9f), taken = everything, must = true)!!.top >= 9f)
    }

    @Test
    fun titleOnlyCardUsesLargerCenteredTextAndThirdLineBeforeTruncating() {
        val box = SculptBox()
        box.scale(1f, 1f)
        box.place(10f, 10f, 10f + 284f, 10f + 84f)
        val lead = SculptSpec.lead(1f, emptyRing = false)
        val shortRect = draw {
            with(titles) { draw("Graph Runtime", box, lead, 1f, titleOnly = true) }
        }!!
        assertEquals(SculptSpec.TitleOnlySizes.first(), titles.lastFontSize)
        val boxCenterY = (box.top + box.bottom) / 2f
        assertTrue(kotlin.math.abs(shortRect.center.y - boxCenterY) <= 4f, "Short title should center vertically: $shortRect vs $boxCenterY")

        val longRect = draw {
            with(titles) {
                draw("Distributed Consensus Protocols and Replicated State Machines (Extended)", box, lead, 1f, titleOnly = true)
            }
        }!!
        assertTrue(longRect.height >= SculptSpec.TitleOnlyLines.last() * 2f, "Long title should wrap across extra space: $longRect")
        assertTrue(longRect.bottom <= box.bottom, "Wrapped title stays inside box: $longRect vs ${box.bottom}")
    }

    private fun frame(zoom: Float, moves: Boolean = false): Int {
        titles.begin(moves)
        clock += 1.seconds
        val box = SculptBox()
        box.scale(zoom, 1f)
        box.place(10f, 10f, 10f + 272 * zoom, 10f + 92 * zoom)
        val lead = SculptSpec.lead(zoom, true)
        return draw { (1..40).count { with(titles) { draw("Card $it", box, lead, 1f) } != null } }
    }

    private fun landmark(card: Rect, taken: Rect = Rect.Zero, must: Boolean = false): Rect? = draw {
        with(titles) { landmark("Card", card, Color.Black, must) { !it.overlaps(taken) } }
    }

    /** Text can be laid out only once a scene has registered its engine. */
    private fun sceneMeasurer(): TextMeasurer {
        var found: TextMeasurer? = null
        ImageComposeScene(1, 1) { found = rememberTextMeasurer() }.use { it.render().close() }
        return requireNotNull(found)
    }

    private fun <T> draw(content: DrawScope.() -> T): T {
        var result: Result<T>? = null
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(ImageBitmap(400, 200)), Size(400f, 200f)) {
            result = runCatching(content)
        }
        return requireNotNull(result).getOrThrow()
    }
}
