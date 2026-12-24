package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlueprintContrastTest {
    private val themes = mapOf(
        "Light" to MachineSignalColors.Light,
        "Editor" to MachineSignalColors.Editor,
        "Board" to MachineSignalColors.Board,
    )

    /** Every hue at three strengths, the greys, and black, which an unset tint used to become. */
    private val wires = List(24) { Color.hsv(it * 15f, 1f, 1f) }.flatMap { hue ->
        listOf(hue, lerp(hue, Color.White, .6f), lerp(hue, Color.Black, .6f))
    } + List(11) { lerp(Color.Black, Color.White, it / 10f) }

    @Test
    fun contrastIsMeasuredAsWebGuidelinesDo() {
        assertEquals(21f, contrastRatio(Color.Black, Color.White), .01f)
        assertEquals(1f, contrastRatio(Color.Cyan, Color.Cyan), 0f)
        assertEquals(contrastRatio(Color.Blue, Color.White), contrastRatio(Color.White, Color.Blue), 0f)
    }

    @Test
    fun aLabelReadsOnItsPillWhateverTheWireAndTheGroundAre() = themes.forEach { (name, theme) ->
        val profile = BlueprintContrastProfile.from(theme)
        for (wire in wires) for (behind in listOf(theme.canvas, theme.surface, theme.card, wire)) {
            val ratio = contrastRatio(profile.pillInk(wire), profile.pillSurfaceColor.compositeOver(behind))
            assertTrue(ratio >= BlueprintContrast.Label - Rounding, "$name: $wire over $behind reads at $ratio")
        }
    }

    @Test
    fun aChipIsFilledClearOfTheInkOnIt() = themes.forEach { (name, theme) ->
        val profile = BlueprintContrastProfile.from(theme)
        for (wire in wires) {
            val ratio = contrastRatio(profile.contrastInk(wire, theme), profile.chipFill(wire, theme))
            assertTrue(ratio >= BlueprintContrast.Label - Rounding, "$name: a chip in $wire reads at $ratio")
        }
    }

    @Test
    fun aReadableColourStaysAsItIs() {
        val wire = MachineSignalColors.Editor.ok
        assertEquals(wire, wire.readableOn(Color.Black, least = 3f))
        assertTrue(contrastRatio(wire.readableOn(wire), wire) >= BlueprintContrast.Label - Rounding)
    }

    @Test
    fun aQuietTitleStaysReadableInEveryTheme() = themes.forEach { (name, theme) ->
        val grounds = listOf(theme.canvas, theme.surface, theme.card)
        val opacity = quietOpacity(theme.textStrong, grounds)
        assertTrue(opacity < 1f, "$name: a quiet title is quieter than the others")
        for (ground in grounds) {
            val ratio = contrastRatio(theme.textStrong.copy(alpha = opacity).compositeOver(ground), ground)
            assertTrue(ratio >= BlueprintContrast.QuietTitle, "$name reads at $ratio")
        }
    }

    private companion object {
        /** Colours are stored in eighths of a byte step, which moves a ratio by this much at most. */
        const val Rounding = .06f
    }
}
