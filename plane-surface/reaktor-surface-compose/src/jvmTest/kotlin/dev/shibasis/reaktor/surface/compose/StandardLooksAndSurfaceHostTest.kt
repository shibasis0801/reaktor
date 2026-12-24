package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.CommandSet
import dev.shibasis.reaktor.surface.Density
import dev.shibasis.reaktor.surface.Detent
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.SurfaceSchema
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.TypeRamp
import dev.shibasis.reaktor.surface.ViewState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StandardLooksAndSurfaceHostTest {
    private val touchTheme = object : ThemeSnapshot {
        override val id = "test/touch"
        override val schema = SurfaceSchema.Dark.copy(density = Density.Touch, type = TypeRamp.Touch)
    }

    @Test
    fun standardLooksRenderUnderAnyThemeAndDeliverCuesThroughSurfaceHost() = runComposeUiTest {
        val cues = mutableListOf<FeedbackCue>()
        var clicks = 0
        var cardClicks = 0
        setContent {
            SurfaceHost(snapshot = touchTheme, onCue = { cues += it }, fillCanvas = true) {
                Column {
                    Button(onActivate = { clicks++ }, appearance = Look.PrimaryButton) { Text("Save", ink = Ink.OnAccent) }
                    Button(onActivate = {}, appearance = Look.QuietButton) { Text("Cancel") }
                    Button(onActivate = {}, appearance = Look.DangerButton) { Text("Delete", ink = Ink.Danger) }
                    Button(onActivate = {}, appearance = Look.IconButton) { Icon(Glyphs.Menu, label = "Open menu", modifier = Modifier.size(20.dp)) }
                    TextField(state = rememberTextFieldState(), appearance = Look.ComposerField, label = "Composer")
                    Card(onActivate = { cardClicks++ }, appearance = Look.RaisedCard) { Text("Card body") }
                    Badge(appearance = Look.OkBadge) { Text("Live", ink = Ink.Ok) }
                    StateView(ViewState.Stale, appearance = Look.StripStateView) { Text("Reconnecting") }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Save").performClick()
        onNodeWithText("Card body").performClick()
        onNodeWithContentDescription("Open menu").assertExists()
        onNodeWithText("Live").assertExists()
        onNodeWithText("Reconnecting").assertExists()
        assertEquals(1, clicks)
        assertEquals(1, cardClicks)
        assertTrue(FeedbackCue.Impact in cues)
    }

    @Test
    fun decorativeGlyphIconClearsSemanticsAndLabeledIconAnnounces() = runComposeUiTest {
        setContent {
            SurfaceHost(snapshot = touchTheme) {
                Column {
                    Icon(Glyphs.Search, label = "Find", modifier = Modifier.size(20.dp).testTag("labeled"))
                    Icon(Glyphs.Check, label = null, modifier = Modifier.size(20.dp).testTag("decorative"))
                }
            }
        }
        waitForIdle()
        onNodeWithContentDescription("Find").assertExists()
        val decorativeNode = onNodeWithTag("decorative").fetchSemanticsNode()
        assertNull(decorativeNode.config.getOrNull(SemanticsProperties.ContentDescription))
    }

    @Test
    fun islandEpochAndRememberLeaseClosePreviousResourceDeterministically() = runComposeUiTest {
        var epoch by mutableLongStateOf(1L)
        var opened by mutableIntStateOf(0)
        var closed by mutableIntStateOf(0)
        var show by mutableStateOf(true)
        setContent {
            SurfaceHost(snapshot = touchTheme) {
                if (show) {
                    Island(CommandSet(emptyList()), onInvoke = {}, epoch = epoch) {
                        rememberLease {
                            opened++
                            AutoCloseable { closed++ }
                        }
                        Text("epoch-$epoch")
                    }
                }
            }
        }
        waitForIdle()
        assertEquals(1, opened)
        assertEquals(0, closed)

        epoch = 2L
        waitForIdle()
        assertEquals(2, opened)
        assertEquals(1, closed)

        show = false
        waitForIdle()
        assertEquals(2, opened)
        assertEquals(2, closed)
    }

    @Test
    fun sheetV2RendersStickyFooterAndMultiDetentsCleanly() = runComposeUiTest {
        var expanded by mutableStateOf(true)
        var confirmed by mutableIntStateOf(0)
        setContent {
            SurfaceHost(snapshot = touchTheme) {
                Sheet(expanded = expanded, onExpandedChange = { expanded = it }) {
                    Content(
                        detents = listOf(Detent.Fraction(0.55f), Detent.Full),
                        footer = {
                            Button(onActivate = { confirmed++ }, appearance = Look.PrimaryButton) {
                                Text("Confirm", ink = Ink.OnAccent)
                            }
                        },
                    ) {
                        Text("Sheet content")
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Sheet content").assertExists()
        onNodeWithText("Confirm").performClick()
        assertEquals(1, confirmed)
    }
}
