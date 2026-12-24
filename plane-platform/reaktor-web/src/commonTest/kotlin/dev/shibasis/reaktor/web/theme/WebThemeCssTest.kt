package dev.shibasis.reaktor.web.theme

import dev.shibasis.reaktor.surface.Density
import dev.shibasis.reaktor.surface.SurfaceSchema
import dev.shibasis.reaktor.surface.ThemeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebThemeCssTest {
    private val darkTheme = object : ThemeSnapshot {
        override val id = "reaktor/dark"
        override val schema = SurfaceSchema.Dark
    }

    private val lightTheme = object : ThemeSnapshot {
        override val id = "reaktor/light"
        override val schema = SurfaceSchema.Light.copy(density = Density.Touch)
    }

    @Test
    fun buildsCompleteCssVariablesIncludingSafeAreaInsets() {
        val insets = WebSafeAreaInsets(top = 44f, bottom = 34.5f, left = -4f, right = Float.NaN)
        val variables = buildWebThemeCssVariables(darkTheme, safeArea = insets)

        assertEquals("dark", variables["--surface-scheme"])
        assertEquals(SurfaceSchema.Dark.fills.canvas.cssHex(), variables["--surface-background"])
        assertEquals(SurfaceSchema.Dark.inks.text.cssHex(), variables["--surface-text"])
        assertEquals("44px", variables["--surface-safe-top"])
        assertEquals("34.5px", variables["--surface-safe-bottom"])
        assertEquals("0px", variables["--surface-safe-left"])
        assertEquals("0px", variables["--surface-safe-right"])
    }

    @Test
    fun formatsRootCssRuleAndValidatesCustomPropertyPrefix() {
        val variables = buildWebThemeCssVariables(lightTheme, WebSafeAreaInsets(top = 12f), prefix = "--app")
        val rule = buildWebThemeCssRule(variables, dark = false)

        assertTrue(rule.startsWith(":root{color-scheme:light;"))
        assertTrue(rule.contains("--app-scheme:light;"))
        assertTrue(rule.contains("--app-density:touch;"))
        assertTrue(rule.contains("--app-safe-top:12px;"))
        assertTrue(rule.endsWith("}"))
        assertFailsWith<IllegalArgumentException> {
            buildWebThemeCssVariables(darkTheme, prefix = "surface")
        }
        assertFailsWith<IllegalArgumentException> {
            buildWebThemeCssVariables(darkTheme, prefix = "--bad;color:red")
        }
    }

    @Test
    fun generatesDeterministicIdempotentInjectionScriptAcrossThemeUpdates() {
        val insets = WebSafeAreaInsets(top = 24f, bottom = 16f, left = 0f, right = 8.25f)
        val firstDark = buildWebThemeInjectionScript(darkTheme, insets)
        val secondDark = buildWebThemeInjectionScript(darkTheme, insets)
        val light = buildWebThemeInjectionScript(lightTheme, insets)

        assertEquals(firstDark, secondDark)
        assertFalse('\u0000' in firstDark)
        assertTrue(firstDark.contains("r.style.removeProperty(k)"))
        assertTrue(firstDark.contains("r.style.setProperty(k,v)"))
        assertTrue(firstDark.contains("\"--surface-scheme\":\"dark\""))
        assertTrue(firstDark.contains("\"--surface-safe-top\":\"24px\""))
        assertTrue(firstDark.contains("\"--surface-safe-right\":\"8.25px\""))
        assertTrue(firstDark.contains("r.style.colorScheme=\"dark\""))
        assertTrue(firstDark.contains("r.dataset.surfaceTheme=\"reaktor/dark\""))
        assertTrue(firstDark.contains("r.dataset.surfaceScheme=\"dark\""))

        assertTrue(light.contains("\"--surface-scheme\":\"light\""))
        assertTrue(light.contains("\"--surface-density\":\"touch\""))
        assertTrue(light.contains("r.style.colorScheme=\"light\""))
        assertTrue(light.contains("r.dataset.surfaceTheme=\"reaktor/light\""))
        assertTrue(light.contains("r.dataset.surfaceScheme=\"light\""))
    }

    @Test
    fun escapesSpecialCharactersAndStripsNullBytesInGeneratedScript() {
        val trickyTheme = object : ThemeSnapshot {
            override val id = "theme/\"quoted\"\\</script>\n\u0000"
            override val schema = SurfaceSchema.Dark.copy(fontFamily = "\"JetBrains Mono\", 'SF Mono', monospace")
        }
        val script = buildWebThemeInjectionScript(trickyTheme)

        assertFalse('\u0000' in script)
        assertFalse("</script>" in script)
        assertTrue(script.contains("\\u003c/script\\u003e"))
        assertTrue(script.contains("\\\"JetBrains Mono\\\""))
        assertTrue(script.contains("r.dataset.surfaceTheme=\"theme/\\\"quoted\\\"\\\\\\u003c/script\\u003e\\n\""))
    }
}
