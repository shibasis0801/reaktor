package dev.shibasis.reaktor.blueprint.canvas.sculpt

import dev.shibasis.reaktor.blueprint.BlueprintPlate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlateStackTest {
    private val plates = listOf(.28f, .34f, .4f, .5f, .62f)
    private val pages = listOf(.62f, .8f, 1f, 1.5f)

    @Test
    fun aPlateHoldsATitleOfTwoLinesFromTheMiddleDistanceOn() = plates.forEach { zoom ->
        assertTrue(PlateStack.plate(zoom).lines(PlateStack.Line) >= 2, "$zoom")
    }

    @Test
    fun thePartsOfACardNeverMeet() = (plates.map(PlateStack::plate) + pages.map(PlateStack::page)).forEach { stack ->
        val name = "${stack.zoom}, page ${stack.page}"
        val line = if (stack.page) BlueprintPlate.RowPitch.toFloat() * stack.zoom else PlateStack.Line
        assertTrue(stack.top > 0f && stack.top < stack.wordsBottom, name)
        assertTrue(stack.barTop + stack.barHeight <= BlueprintPlate.Height * stack.zoom, name)
        if (stack.page) {
            assertTrue(stack.wordsBottom <= stack.footnotes - line / 2, name)
            assertTrue(stack.footnotes + line / 2 <= stack.barTop, name)
            assertTrue(stack.barTop + stack.barHeight < stack.rowMiddle(0) - stack.rowHeight / 2, name)
        } else {
            assertTrue(stack.wordsBottom <= stack.barTop, name)
            assertTrue(stack.barTop + stack.barHeight <= stack.footnotes - line / 2, name)
            assertTrue(stack.footnotes + line / 2 <= BlueprintPlate.Height * stack.zoom, name)
        }
    }

    @Test
    fun rowsLieWhereTheirPortsAre() = pages.forEach { zoom ->
        val stack = PlateStack.page(zoom)
        for (row in listOf(0, 4, 30)) {
            assertEquals(BlueprintPlate.rowMiddle(row) * zoom, stack.rowMiddle(row).toDouble(), 1e-2)
        }
    }

    @Test
    fun aClosedCardHasRoomForItsPreviewAndAnOpenedOneNeverShrinks() {
        assertEquals(BlueprintPlate.Height, BlueprintPlate.height(BlueprintPlate.PreviewLines))
        assertEquals(BlueprintPlate.Height, BlueprintPlate.height(1))
        val last = BlueprintPlate.rowMiddle(39) + BlueprintPlate.RowPitch / 2
        assertTrue(last < BlueprintPlate.height(40))
    }
}
