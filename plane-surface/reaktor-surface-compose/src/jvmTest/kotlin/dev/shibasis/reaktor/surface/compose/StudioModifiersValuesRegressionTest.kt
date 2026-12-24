package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StudioModifiersValuesRegressionTest {
    private val context = StepContext(null, null)
    private fun code(name: String, vararg args: Pair<String, String>) = ModifierSteps.kotlin(ModifierStep("$name#0", name, mapOf(*args), true))

    @Test fun cornerBoundsAndCountsNeverThrow() {
        for (text in listOf("Rounded(500%)", "Cut(-1%)", "Rounded(NaN%)", "Rounded(1dp,2dp)", "Cut(1dp,2dp,3dp,4dp,5dp)")) {
            assertNull(StudioValues.shape(text), text)
            assertEquals("RectangleShape", StudioValues.shapeKotlin(text), text)
        }
    }

    @Test fun mixedAndFractionalCornersKeepTheirUnits() {
        val text = "Rounded(12.5%,4dp,25%,8dp)"
        val shape = assertNotNull(StudioValues.shape(text)) as CornerBasedShape
        assertEquals(25f, shape.topStart.toPx(Size(200f, 300f), Density(1f)))
        assertEquals(4f, shape.topEnd.toPx(Size(200f, 300f), Density(1f)))
        val generated = StudioValues.shapeKotlin(text)
        assertTrue("topEnd = CornerSize(4.dp)" in generated)
        assertTrue("bottomEnd = CornerSize(25)" in generated)
        assertTrue("12.5f / 100f" in generated)
        assertFalse("topStartPercent" in generated)
    }

    @Test fun colorsAndLowercaseTokenPathsProduceValidKotlin() {
        assertEquals("Color(0xFF112233)", StudioValues.kotlin(FieldType.Color, "  #112233  "))
        assertEquals("Color.Unspecified", StudioValues.kotlin(FieldType.Color, ""))
        assertEquals("colors.custom.brand", StudioValues.kotlin(FieldType.Color, "colors.custom.brand"))
        assertEquals("Arrangement.spacedBy(spacing.custom.gap)", StudioValues.arrangementKotlin("Start", "spacing.custom.gap", true))
    }

    @Test fun textAndOpaqueTagsEscapeKotlinControlCharacters() {
        val raw = "a\"\\\$\n\r\t"
        val literal = "\"a\\\"\\\\\\\$\\n\\r\\t\""
        assertEquals(literal, StudioValues.kotlin(FieldType.Text, raw))
        assertEquals("testTag($literal)", ModifierSteps.kotlin(ModifierStep("testTag#0", "testTag", mapOf("tag" to raw), false)))
    }

    @Test fun sizeUnitsAndFiniteNumbersAreNormalized() {
        assertEquals("16.dp", StudioValues.kotlin(FieldType.Size, "16"))
        assertEquals("0.05.em", StudioValues.kotlin(FieldType.Size, "0.05.em"))
        assertEquals("0.05.em", StudioValues.kotlin(FieldType.Size, "0.05em"))
        for (value in listOf("NaN", "Infinity", "-Infinity")) {
            assertEquals("0f", StudioValues.kotlin(FieldType.Number, value))
            assertEquals("0f", StudioValues.kotlin(FieldType.Fraction, value))
            assertNull(TokenText.read(value, 1f))
        }
    }

    @Test fun largeSpacingRetainsCenterAndEnd() {
        assertEquals("Center", StudioValues.spread(Arrangement.spacedBy(180.dp, Alignment.CenterHorizontally)).name)
        assertEquals("End", StudioValues.spread(Arrangement.spacedBy(180.dp, Alignment.End)).name)
        assertEquals("Center", StudioValues.spread(Arrangement.spacedBy(180.dp, Alignment.CenterVertically)).name)
        assertEquals("End", StudioValues.spread(Arrangement.spacedBy(180.dp, Alignment.Bottom)).name)
    }

    @Test fun sameAnchorOrderIsIndependentOfMapInsertionOrder() {
        val values = ModifierSteps.addition(emptyMap(), "padding", ModifierSteps.Start, mapOf("start" to "1dp")) +
            ModifierSteps.addition(emptyMap(), "offset", ModifierSteps.Start, mapOf("x" to "2dp"))
        assertEquals(ModifierSteps.patched(emptyList(), values), ModifierSteps.patched(emptyList(), values.entries.reversed().associate { it.toPair() }))
    }

    @Test fun cyclicAndDeletedAnchorsKeepEveryDependentOnce() {
        val values = mapOf("modifier+padding#0" to "+offset#0", "modifier+offset#0" to "+padding#0", "modifier+offset#0.x" to "3dp")
        val steps = ModifierSteps.patched(emptyList(), values)
        assertEquals(2, steps.size)
        assertEquals(2, steps.map { it.step.id }.distinct().size)
        assertEquals(2, ModifierSteps.elements(ModifierSteps.apply(Modifier, values, context)).size)
        val deleted = values - "modifier+padding#0"
        assertEquals(listOf("+offset#0"), ModifierSteps.patched(emptyList(), deleted).map { it.step.id })
        assertEquals(1, ModifierSteps.elements(ModifierSteps.apply(Modifier, deleted, context)).size)
    }

    @Test fun emptyAndNegativeDimensionsEmitSafeDefaults() {
        assertEquals("padding(0.dp)", code("padding", "start" to "", "top" to "", "end" to "", "bottom" to ""))
        assertEquals("padding(0.dp)", code("padding", "start" to "-1dp", "top" to "-1dp", "end" to "-1dp", "bottom" to "-1dp"))
        assertEquals("offset(x = 0.dp, y = 0.dp)", code("offset", "x" to "", "y" to ""))
        assertEquals("absoluteOffset(x = 0.dp, y = 0.dp)", code("absoluteOffset", "x" to "", "y" to ""))
        assertEquals("border(0.dp, Color.Unspecified)", code("border", "width" to ""))
        assertEquals("shadow(0.dp, clip = false)", code("shadow", "elevation" to ""))
    }

    @Test fun fractionWeightAndRatioMatchPreviewBounds() {
        assertEquals("fillMaxWidth(0f)", code("fillMaxWidth", "fraction" to "-2"))
        assertEquals("fillMaxSize(1f)", code("fillMaxSize", "fraction" to "2"))
        assertEquals("weight(0.01f)", code("weight", "weight" to "0"))
        assertEquals("aspectRatio(0.01f)", code("aspectRatio", "ratio" to "-2"))
    }

    @Test fun shadowClipAndLayerBooleansStayExplicit() {
        assertEquals("shadow(4.dp, clip = false)", code("shadow", "elevation" to "4dp", "clip" to "false"))
        assertEquals("shadow(4.dp, clip = true)", code("shadow", "elevation" to "4dp", "clip" to "true"))
        assertEquals("graphicsLayer(clip = false)", code("graphicsLayer", "clip" to "invalid"))
        assertEquals("then(Modifier)", code("align", "alignment" to ""))
    }

    @Test fun editedPaddingIsClampedBeforeComposeBuildsIt() {
        val previous = isDebugInspectorInfoEnabled
        isDebugInspectorInfoEnabled = true
        try {
            val original = Modifier.padding(4.dp)
            val step = ModifierSteps.read(original, context).single()
            val patched = ModifierSteps.apply(original, mapOf(ModifierSteps.argKey(step, "start") to "-100dp"), context)
            assertEquals("0dp", ModifierSteps.read(patched, context).single().args["start"])
        } finally { isDebugInspectorInfoEnabled = previous }
    }
}
