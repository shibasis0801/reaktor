package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MinimapRuleTest {
    @Test
    fun aNarrowViewHasNoRoomForAMinimap() {
        assertFalse(MinimapRule.helps(390.dp, zoom = 1.0, overview = .1))
        assertFalse(MinimapRule.helps(899.dp, zoom = 1.0, overview = .1))
        assertTrue(MinimapRule.helps(900.dp, zoom = 1.0, overview = .1))
    }

    @Test
    fun aViewOfTheWholeMapNeedsNoSecondOne() {
        assertFalse(MinimapRule.helps(1440.dp, zoom = .1, overview = .1))
        assertFalse(MinimapRule.helps(1440.dp, zoom = .114, overview = .1))
        assertTrue(MinimapRule.helps(1440.dp, zoom = .12, overview = .1))
    }
}
