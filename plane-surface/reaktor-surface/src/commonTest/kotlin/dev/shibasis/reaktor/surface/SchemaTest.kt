package dev.shibasis.reaktor.surface

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SchemaTest {
    @Test
    fun rgbaCompositesAndFormatsCssCleanly() {
        val accent = Rgba(0xFF4C72FFL)
        assertEquals("#4c72ff", accent.cssHex())
        assertEquals("#4c72ff", accent.css())

        val translucent = accent.withAlpha(0.5f)
        assertTrue(translucent.css().startsWith("rgba("))
        val blended = translucent.compositeOver(Rgba.Black)
        assertEquals(255, blended.alpha)
        assertTrue(blended.blue in 126..129)
    }

    @Test
    fun densitiesExpressTouchComfortableAndCompactGeometry() {
        assertEquals(48f, Density.Touch.control)
        assertEquals(48f, Density.Touch.hit)
        assertEquals(56f, Density.Touch.row)
        assertEquals(36f, Density.Comfortable.control)
        assertEquals(28f, Density.Compact.control)
        assertTrue(Density.Touch.control > Density.Comfortable.control)
        assertTrue(Density.Comfortable.control > Density.Compact.control)
    }

    @Test
    fun schemaResolvesAllStandardRolesAndProjectsCssVariables() {
        val dark = SurfaceSchema.Dark
        val light = SurfaceSchema.Light
        Ink.entries.forEach { role -> assertEquals(dark.inks.resolve(role), dark.ink(role)) }
        Fill.entries.forEach { role -> assertEquals(dark.fills.resolve(role), dark.fill(role)) }
        Line.entries.forEach { role -> assertEquals(dark.lines.resolve(role), dark.line(role)) }

        val unknownInk = object : InkRole {}
        assertEquals(dark.inks.text, dark.ink(unknownInk))

        val darkCss = dark.toCssVariables()
        val lightCss = light.toCssVariables("--custom")
        assertEquals("dark", darkCss["--surface-scheme"])
        assertEquals("light", lightCss["--custom-scheme"])
        assertNotEquals(darkCss["--surface-background"], lightCss["--custom-background"])
        assertTrue(lightCss.keys.all { it.startsWith("--custom-") })
    }

    @Test
    fun constraintsLayoutRespectsCustomBreakpoints() {
        assertEquals(PaneLayout.Compact, SurfaceConstraints(599f, 800f).layout())
        assertEquals(PaneLayout.Medium, SurfaceConstraints(600f, 800f).layout())
        assertEquals(PaneLayout.Expanded, SurfaceConstraints(840f, 800f).layout())
        assertEquals(PaneLayout.Medium, SurfaceConstraints(840f, 800f).layout(Breakpoints.Desktop))
    }

    @Test
    fun glyphsCatalogHasUniqueNamesAndValidPaths() {
        assertTrue(Glyphs.All.size >= 95)
        assertEquals(Glyphs.All.size, Glyphs.All.map { it.name }.toSet().size)
        Glyphs.All.forEach { glyph ->
            assertTrue(glyph.paths.isNotEmpty(), "${glyph.name} has no paths")
            assertTrue(glyph.paths.all { it.isNotBlank() }, "${glyph.name} has blank path")
        }
    }

    @Test
    fun settleDetentSnapsAndDismissesPredictably() {
        val half = Detent.Fraction(0.5f)
        val detents = listOf(half, Detent.Full)
        assertEquals(SettleEvent.Snap(Detent.Full), settleDetent(offset = 40f, extent = 800f, velocity = 0f, detents = detents))
        assertEquals(SettleEvent.Snap(half), settleDetent(offset = 380f, extent = 800f, velocity = 0f, detents = detents))
        assertEquals(SettleEvent.Dismiss, settleDetent(offset = 650f, extent = 800f, velocity = 0f, detents = detents))
        assertEquals(SettleEvent.Dismiss, settleDetent(offset = 420f, extent = 800f, velocity = 1500f, detents = detents))
        assertFailsWith<IllegalArgumentException> { Detent.Fraction(0f) }
    }
}
