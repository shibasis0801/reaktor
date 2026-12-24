package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintAgent
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProseFooterTest {
    private val height = 124f

    /** How much taller a footer gets with a second line. */
    private val wrapped = 15f

    @Test
    fun wordsKeepClearOfTheProgressTrack() {
        val look = look(progress = .4f)
        assertTrue(ProseFooter.hasTrack(look))
        assertTrue(ProseFooter.trackTop(height) - ProseFooter.textBottom(look, height) >= 8f)
        assertTrue(ProseFooter.trackTop(height) + ProseFooter.TrackHeight < height)
    }

    @Test
    fun aSecondLineGrowsUpwardsAndTakesItsRoomFromTheTitle() {
        for (look in listOf(look(), look(progress = .4f), look(progress = 1f))) {
            val one = ProseFooter.textTop(look, height, 0f)
            val two = ProseFooter.textTop(look, height, wrapped)
            assertEquals(wrapped, one - two)
            for (extra in listOf(0f, wrapped)) {
                val titleEnds = height - ProseFooter.room(look, extra)
                assertTrue(titleEnds <= ProseFooter.textTop(look, height, extra), "The title ends above the words")
            }
        }
    }

    @Test
    fun aCardWithoutATrackKeepsItsWordsLow() {
        val agent = BlueprintAgent(null, "Agent", BlueprintAgent.Activity.Live)
        val badged = look(progress = .4f).copy(agent = agent)
        assertFalse(ProseFooter.hasTrack(badged), "The badge shows the progress")
        assertEquals(ProseFooter.textBottom(look(), height), ProseFooter.textBottom(badged, height))
        assertTrue(ProseFooter.textBottom(look(progress = .4f), height) < ProseFooter.textBottom(badged, height))
    }

    @Test
    fun aTrackWithoutWordsStillKeepsTheTitleAway() {
        val look = look(progress = .4f).copy(subtitle = "")
        assertTrue(height - ProseFooter.room(look, 0f) <= ProseFooter.trackTop(height) - 8f)
    }

    private fun look(progress: Float? = null) =
        BlueprintCardLook(Color.Cyan, null, "Write the report", "Two people", progress = progress)
}
