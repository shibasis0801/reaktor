package dev.shibasis.reaktor.ui.machinesignal

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.surface.Breakpoints
import dev.shibasis.reaktor.surface.Density
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.compose.toRgba
import dev.shibasis.reaktor.ui.Theme
import dev.shibasis.reaktor.ui.contrastRatio
import dev.shibasis.reaktor.ui.theme.autoContentColor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TokenReconciliationTest {
    @Test
    fun everyMachineSignalModeReconcilesToSurfaceSchemaAndPassesContrastAudit() {
        val snapshots = listOf(
            MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Touch, mode = MachineSignalMode.Dark),
            MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable, mode = MachineSignalMode.Dark),
            MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable, mode = MachineSignalMode.Light),
            MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable, mode = MachineSignalMode.Matrix),
            MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark),
            MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Light),
            MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Matrix),
        )

        snapshots.forEach { snapshot ->
            val problems = auditMachineSignalTokenContrast(snapshot)
            assertTrue(problems.isEmpty(), "Contrast failures for ${snapshot.id}: $problems")

            val schema = snapshot.schema
            assertEquals(snapshot.mode != MachineSignalMode.Light, schema.dark)
            assertEquals(snapshot.colors.canvas.toRgba(), schema.fill(Fill.Canvas))
            assertEquals(snapshot.colors.surface.toRgba(), schema.fill(Fill.Surface))
            assertEquals(snapshot.colors.textStrong.toRgba(), schema.ink(Ink.Strong))
            assertEquals(snapshot.colors.text.toRgba(), schema.ink(Ink.Text))
            assertEquals(snapshot.colors.controlAccent.toRgba(), schema.fill(Fill.Accent))
            assertEquals(
                when (snapshot.density) {
                    MachineSignalDensity.Touch -> Density.Touch
                    MachineSignalDensity.Comfortable -> Density.Comfortable
                    MachineSignalDensity.Compact -> Density.Compact
                },
                schema.density,
            )
            assertEquals(
                if (snapshot.density == MachineSignalDensity.Touch) Breakpoints.Default else Breakpoints.Desktop,
                schema.breakpoints,
            )
        }
    }

    @Test
    fun surfaceSchemaProjectionDistinguishesDarkLightAndMatrixModes() {
        val dark = MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark).schema
        val light = MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Light).schema
        val matrix = MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Matrix).schema

        assertTrue(dark.dark)
        assertTrue(!light.dark)
        assertTrue(matrix.dark)
        assertNotEquals(dark.fills.canvas, light.fills.canvas)
        assertNotEquals(dark.fills.canvas, matrix.fills.canvas)
        assertEquals("dark", dark.toCssVariables()["--surface-scheme"])
        assertEquals("light", light.toCssVariables()["--surface-scheme"])
    }

    @Test
    fun autoContentColorUsesWcagContrastInsteadOfNaiveLuminanceCutoff() {
        // Medium yellow-green (#88C040) has luminance ~0.41 (< 0.50), yet dark ink has far higher contrast than white.
        val midBright = Color(0xFF88C040)
        val pickedTheme = autoContentColor(midBright)

        assertTrue(
            contrastRatio(pickedTheme, midBright) >= 4.5,
            "expected WCAG AA contrast from theme autoContentColor, got ${contrastRatio(pickedTheme, midBright)}",
        )
    }

    @Test
    fun obsoleteLegacyReaktorDesignSystemAndShimsAreRemoved() {
        val removed = listOf(
            "dev.shibasis.reaktor.ui.material.ReaktorTheme",
            "dev.shibasis.reaktor.ui.material.ReaktorColor",
            "dev.shibasis.reaktor.ui.theme.LightColorsKt",
            "dev.shibasis.reaktor.ui.core.tokens.DesignTokens",
            "dev.shibasis.reaktor.ui.core.tokens.TokenFactory",
            "dev.shibasis.reaktor.ui.core.adaptive.ResponsiveKt",
            "dev.shibasis.reaktor.ui.core.adaptive.AuthoredLayoutKt",
            "dev.shibasis.reaktor.ui.core.theme.ReaktorThemeProviderKt",
            "dev.shibasis.reaktor.ui.machinesignal.MachineSignalTokenBridgeKt",
        )
        removed.forEach { className ->
            assertFailsWith<ClassNotFoundException>("Legacy shim class still present: $className") {
                Class.forName(className)
            }
        }
    }

    @Test
    fun allSquattedMaterialIconsAndLegacyThemeWrappersArePurgedWhileLiveHooksRemain() {
        val purgedIcons = listOf(
            "androidx.compose.material.icons.automirrored.filled.ChatKt",
            "androidx.compose.material.icons.automirrored.filled.DirectionsRunKt",
            "androidx.compose.material.icons.automirrored.filled.HelpOutlineKt",
            "androidx.compose.material.icons.automirrored.filled.InsertDriveFileKt",
            "androidx.compose.material.icons.automirrored.filled.ReplyKt",
            "androidx.compose.material.icons.automirrored.outlined.HelpOutlineKt",
            "androidx.compose.material.icons.outlined.FlagKt",
            "androidx.compose.material.icons.outlined.FormatQuoteKt",
            "androidx.compose.material.icons.outlined.MusicNoteKt",
            "androidx.compose.material.icons.filled.AddCircleOutlineKt",
            "androidx.compose.material.icons.filled.AutoAwesomeKt",
            "androidx.compose.material.icons.filled.CalendarMonthKt",
            "androidx.compose.material.icons.filled.CameraswitchKt",
            "androidx.compose.material.icons.filled.GroupsKt",
            "androidx.compose.material.icons.filled.NightlifeKt",
            "androidx.compose.material.icons.filled.PaletteKt",
            "androidx.compose.material.icons.filled.VerifiedKt",
            "androidx.compose.material.icons.filled.WatchKt",
        )
        purgedIcons.forEach { className ->
            assertFailsWith<ClassNotFoundException>("Squatted icon class still present: $className") {
                Class.forName(className)
            }
        }
        assertTrue(Glyphs.All.size >= 90, "Expected Surface Glyphs catalog to cover retired icons")

        val themeMethods = Theme::class.java.declaredMethods.map { it.name }
        val purgedPrefixes = listOf(
            "ButtonWrapped",
            "ButtonSecondary",
            "ButtonIcon",
            "ButtonFloatingAction",
            "CardView",
            "InputText",
            "Space",
            "paddingExtraSmall",
            "paddingSmall",
            "paddingMedium",
            "paddingLarge",
            "paddingExtraLarge",
        )
        purgedPrefixes.forEach { prefix ->
            assertTrue(
                themeMethods.none { it == prefix || it.startsWith("$prefix-") },
                "Purged legacy Theme method still declared: $prefix",
            )
        }
        assertTrue("Wrap" in themeMethods)
        assertTrue("ButtonPrimary" in themeMethods)
        assertTrue("TextView" in themeMethods)
    }
}
