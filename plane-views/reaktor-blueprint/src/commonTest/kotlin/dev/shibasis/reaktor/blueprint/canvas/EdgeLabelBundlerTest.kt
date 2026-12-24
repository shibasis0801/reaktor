package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EdgeLabelBundlerTest {

    @Test
    fun formatBusLabelCollapsesRepeatedVerbsIntoMultiplierPills() {
        assertEquals("Bind ×4", EdgeLabelBundler.formatBusLabel(listOf("Bind", "Bind", "Bind", "Bind"), memberCount = 4))
        assertEquals("Calls ×3", EdgeLabelBundler.formatBusLabel(listOf("Calls"), memberCount = 3))
        assertEquals("Bind ×2", EdgeLabelBundler.formatBusLabel(listOf("Bind, Bind"), memberCount = 1))
        assertEquals("HTTP +1 ×2", EdgeLabelBundler.formatBusLabel(listOf("HTTP", "SQL"), memberCount = 2))
        assertNull(EdgeLabelBundler.formatBusLabel(listOf("×1"), memberCount = 1))
    }

    @Test
    fun bundleCollapsesParallelVerticalCorridorLabelsWithoutMergingDistinctVerbs() {
        val candidates = listOf(
            EdgeLabelCandidate(linkIndex = 0, label = "Bind", memberCount = 1, priority = 2, anchorX = 100f, anchorY = 200f, colorArgb = 0x5588AA, verticalCorridor = true),
            EdgeLabelCandidate(linkIndex = 1, label = "Bind", memberCount = 1, priority = 2, anchorX = 128f, anchorY = 240f, colorArgb = 0x5588AA, verticalCorridor = true),
            EdgeLabelCandidate(linkIndex = 2, label = "Bind", memberCount = 2, priority = 2, anchorX = 152f, anchorY = 280f, colorArgb = 0x5588AA, verticalCorridor = true),
            EdgeLabelCandidate(linkIndex = 3, label = "Calls", memberCount = 1, priority = 2, anchorX = 130f, anchorY = 240f, colorArgb = 0x44AA88, verticalCorridor = true),
            EdgeLabelCandidate(linkIndex = 4, label = "Bind", memberCount = 1, priority = 2, anchorX = 620f, anchorY = 240f, colorArgb = 0x5588AA, verticalCorridor = true),
        )

        val bundled = EdgeLabelBundler.bundle(candidates)

        assertEquals(3, bundled.size)
        val mergedBind = bundled.first { it.text.startsWith("Bind ×") }
        assertEquals("Bind ×4", mergedBind.text)
        assertEquals(4, mergedBind.totalCount)
        assertEquals(1, mergedBind.primaryLinkIndex)
        assertTrue(bundled.any { it.text == "Calls" && it.primaryLinkIndex == 3 })
        assertTrue(bundled.any { it.text == "Bind" && it.primaryLinkIndex == 4 })
    }

    @Test
    fun contrastProfileBoostsDaylightLightContrastAndAvoidsLowContrastInk() {
        val darkProfile = BlueprintContrastProfile.from(MachineSignalColors.Board)
        val lightProfile = BlueprintContrastProfile.from(MachineSignalColors.Light)

        assertFalse(darkProfile.isLight)
        assertTrue(lightProfile.isLight)
        assertTrue(lightProfile.grid.major.alpha > darkProfile.grid.major.alpha)
        assertTrue(lightProfile.frameOutlineAlpha > darkProfile.frameOutlineAlpha)
        assertTrue(lightProfile.restingLinkAlpha > darkProfile.restingLinkAlpha)

        val darkInkOnLightFill = lightProfile.contrastInk(Color.White, MachineSignalColors.Light)
        val lightInkOnDarkFill = lightProfile.contrastInk(Color.Black, MachineSignalColors.Light)
        assertTrue(darkInkOnLightFill.luminance() < 0.25f)
        assertTrue(lightInkOnDarkFill.luminance() > 0.75f)

        val tone = MachineSignalColors.Light.entities.route
        for (palette in listOf(MachineSignalColors.Light, MachineSignalColors.Editor, MachineSignalColors.Board)) {
            val profile = BlueprintContrastProfile.from(palette)
            val areaOnce = lerp(palette.canvas, palette.surface, profile.frameFillAlpha)
            val areaNested = lerp(areaOnce, palette.surface, profile.frameFillAlpha)
            val cardFace = lerp(palette.card, tone, profile.overviewCardTint)
            val standoff = maxOf(
                abs(cardFace.red - areaNested.red),
                abs(cardFace.green - areaNested.green),
                abs(cardFace.blue - areaNested.blue),
            )
            assertTrue(standoff > 0.18f, "Card face must stand off area fill by >0.18f, got $standoff")
        }
    }
}
