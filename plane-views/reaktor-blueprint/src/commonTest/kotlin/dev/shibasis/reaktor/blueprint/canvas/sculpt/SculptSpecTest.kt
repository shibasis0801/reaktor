package dev.shibasis.reaktor.blueprint.canvas.sculpt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SculptSpecTest {
    private val zooms = generateSequence(.05f) { it + .002f }.takeWhile { it <= 1.5f }.toList()

    @Test
    fun aTitleIsClearOfEveryRingAndIconThatIsDrawn() {
        for (empty in listOf(true, false)) for (zoom in zooms) {
            val lead = SculptSpec.lead(zoom, empty)
            val icon = SculptSpec.IconSize * zoom
            if (SculptSpec.showsRing(zoom, empty)) {
                val ringEnds = (SculptSpec.RingX + SculptSpec.RingSize / 2) * zoom
                assertTrue(lead >= ringEnds, "ring at $zoom, empty $empty: $lead")
            }
            if (icon >= SculptSpec.IconFloor) {
                assertTrue(lead >= SculptSpec.RingX * zoom + icon / 2, "icon at $zoom, empty $empty: $lead")
            }
        }
    }

    @Test
    fun aSmallCardGivesTheRoomOfItsRingToTheTitle() {
        for (empty in listOf(true, false)) {
            assertTrue(SculptSpec.lead(.18f, empty) < 5f)
            assertEquals(SculptSpec.TextLeft, SculptSpec.lead(1f, empty))
        }
    }
}
