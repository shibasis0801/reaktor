package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.isDebugInspectorInfoEnabled
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StudioModifiersCodecsTest {
    private val context = StepContext(null, null)

    @Test
    fun clipReadsFourCornersAndEditsToCircle() = inspecting {
        val original = Modifier.clip(RoundedCornerShape(2.dp, 4.dp, 6.dp, 8.dp))
        val step = ModifierSteps.read(original, context).single()
        assertTrue(step.editable)
        assertEquals("Rounded(2dp,4dp,6dp,8dp)", step.args["shape"])
        assertEquals(
            "clip(RoundedCornerShape(topStart = CornerSize(2.dp), topEnd = CornerSize(4.dp), bottomEnd = CornerSize(6.dp), bottomStart = CornerSize(8.dp)))",
            ModifierSteps.kotlin(step),
        )
        val edited = ModifierSteps.apply(original, mapOf(ModifierSteps.argKey(step, "shape") to "Circle"), context)
        assertEquals(Modifier.clip(CircleShape), edited)
        assertEquals("clip(CircleShape)", ModifierSteps.kotlin(ModifierSteps.read(edited, context).single()))
    }

    @Test
    fun percentCornersClampInPreviewAndKotlin() = inspecting {
        val original = Modifier.clip(CircleShape)
        val step = ModifierSteps.read(original, context).single()
        val text = "Rounded(-12%, 130%, 25%, 8dp)"
        val edited = ModifierSteps.apply(original, mapOf(ModifierSteps.argKey(step, "shape") to text), context)
        assertEquals("Rounded(0dp,100%,25%,8dp)", ModifierSteps.read(edited, context).single().args["shape"])
        assertEquals(
            "clip(RoundedCornerShape(topStart = CornerSize(0), topEnd = CornerSize(100), bottomEnd = CornerSize(25), bottomStart = CornerSize(8.dp)))",
            ModifierSteps.kotlin(step.copy(args = step.args + ("shape" to text))),
        )
        assertEquals("clip(RoundedCornerShape(100))", ModifierSteps.kotlin(step.copy(args = step.args + ("shape" to "Rounded(900%)"))))
    }

    @Test
    fun alignmentUsesTheActualScope() = inspecting {
        val row = scope<RowScope>()
        val column = scope<ColumnScope>()
        val box = scope<BoxScope>()
        val cases = listOf(
            Triple(row, with(row) { Modifier.align(Alignment.Top) }, "CenterVertically"),
            Triple(column, with(column) { Modifier.align(Alignment.Start) }, "CenterHorizontally"),
            Triple(box, with(box) { Modifier.align(Alignment.TopStart) }, "Center"),
        )
        cases.forEach { (scope, original, center) ->
            val context = StepContext(scope, null)
            val step = ModifierSteps.read(original, context).single()
            assertTrue(step.editable)
            assertFalse(ModifierSteps.read(original, this.context).single().editable)
            assertTrue(center in ModifierSteps.schema("align", scope).single().choices)
            val edited = ModifierSteps.apply(original, mapOf(ModifierSteps.argKey(step, "alignment") to center), context)
            assertEquals("align(Alignment.$center)", ModifierSteps.kotlin(ModifierSteps.read(edited, context).single()))
        }
    }

    @Test
    fun aspectRatioClampsAndKeepsHeightPriority() = inspecting {
        val original = Modifier.aspectRatio(2f, matchHeightConstraintsFirst = true)
        val step = ModifierSteps.read(original, context).single()
        assertEquals(mapOf("ratio" to "2", "matchHeightConstraintsFirst" to "true"), step.args)
        val edits = mapOf(ModifierSteps.argKey(step, "ratio") to "-3")
        assertEquals(Modifier.aspectRatio(.01f, matchHeightConstraintsFirst = true), ModifierSteps.apply(original, edits, context))
        assertEquals("Modifier.aspectRatio(0.01f, matchHeightConstraintsFirst = true)", ModifierSteps.kotlin(ModifierSteps.patched(listOf(step), edits)))
    }

    @Test
    fun clickableKeepsCallbackAndInteractionSource() = inspecting {
        val interaction = MutableInteractionSource()
        val action: () -> Unit = {}
        val original = Modifier.clickable(false, "Pick", Role.Checkbox, interaction, action)
        val step = ModifierSteps.read(original, context).single()
        assertTrue(step.editable)
        assertEquals(mapOf("enabled" to "false", "onClickLabel" to "Pick", "role" to "Checkbox"), step.args)
        val edits = mapOf(ModifierSteps.argKey(step, "enabled") to "true", ModifierSteps.argKey(step, "role") to "Switch")
        assertEquals(Modifier.clickable(true, "Pick", Role.Switch, interaction, action), ModifierSteps.apply(original, edits, context))
        assertEquals("Modifier.clickable(onClickLabel = \"Pick\", role = Role.Switch, onClick = {})", ModifierSteps.kotlin(ModifierSteps.patched(listOf(step), edits)))
    }

    @Test
    fun clickableKeepsExplicitNoIndication() = inspecting {
        val interaction = MutableInteractionSource()
        val action: () -> Unit = {}
        val original = Modifier.clickable(interaction, null, true, null, Role.Tab, action)
        val step = ModifierSteps.read(original, context).single()
        val edits = mapOf(ModifierSteps.argKey(step, "enabled") to "false")
        assertEquals(Modifier.clickable(interaction, null, false, null, Role.Tab, action), ModifierSteps.apply(original, edits, context))
    }

    private inline fun <reified S> scope(): S =
        S::class.java.cast(Class.forName(S::class.java.name + "Instance").getField("INSTANCE").get(null))

    private fun inspecting(run: () -> Unit) {
        val previous = isDebugInspectorInfoEnabled
        isDebugInspectorInfoEnabled = true
        try { run() } finally { isDebugInspectorInfoEnabled = previous }
    }
}
