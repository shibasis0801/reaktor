package dev.shibasis.reaktor.blueprint.product

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WireSwitchTest {
    private val switch = WireSwitch()

    @Test
    fun aWireIsCutInTheMiddleOfItsLongestRun() {
        val corners = floatArrayOf(0f, 0f, 20f, 0f, 20f, 100f, 60f, 100f)
        assertTrue(switch.cut(corners, 0, corners.size))
        assertEquals(0f to 1f, switch.alongX to switch.alongY)
        assertEquals(30f, switch.gap)
        assertEquals(listOf(0f, 0f, 20f, 0f, 20f, 35f), switch.near.corners())
        assertEquals(listOf(20f, 65f, 20f, 100f, 60f, 100f), switch.far.corners())
    }

    @Test
    fun aShortRunKeepsHalfOfItsLength() {
        val corners = floatArrayOf(0f, 0f, 40f, 0f)
        assertTrue(switch.cut(corners, 0, corners.size))
        assertEquals(20f, switch.gap)
        assertEquals(listOf(0f, 0f, 10f, 0f), switch.near.corners())
        assertEquals(listOf(30f, 0f, 40f, 0f), switch.far.corners())
    }

    @Test
    fun aWireWithoutRoomForASwitchStaysWhole() {
        assertFalse(switch.cut(floatArrayOf(0f, 0f, 10f, 0f, 10f, 12f), 0, 6))
        assertFalse(switch.cut(floatArrayOf(5f, 5f), 0, 2))
    }

    private fun WireEnd.corners(): List<Float> = points.take(size)
}
