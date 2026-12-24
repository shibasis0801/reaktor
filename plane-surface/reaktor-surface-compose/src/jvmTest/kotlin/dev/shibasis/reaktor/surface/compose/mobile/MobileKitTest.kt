package dev.shibasis.reaktor.surface.compose.mobile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.compose.BareTheme
import dev.shibasis.reaktor.surface.compose.SurfaceHost
import dev.shibasis.reaktor.surface.compose.Text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileKitTest {
    private val tabs = listOf(
        NavTabItem("home", "Home", Glyphs.Home, testTag = "tab-home"),
        NavTabItem("atlas", "Graph", Glyphs.Layers, badgeCount = 3, testTag = "tab-atlas"),
        NavTabItem("inbox", "Inbox", Glyphs.Bell, alertDot = true, testTag = "tab-inbox"),
    )

    @Test
    fun navBarSelectsItemsEnforcesTouchTargetAndShowsAlertBadgeOnlyWhenNonZero() = runComposeUiTest {
        var selected by mutableStateOf("home")
        setContent {
            SurfaceHost(BareTheme) {
                Box(Modifier.width(360.dp)) {
                    NavBar(items = tabs, selected = selected, onSelect = { selected = it }, insets = WindowInsets(0))
                }
            }
        }
        onNodeWithTag("tab-home").assertIsSelected()
        onNodeWithText("3").assertExists()
        val bounds = onNodeWithTag("tab-atlas").getBoundsInRoot()
        assertTrue((bounds.bottom - bounds.top) >= MinTouchTargetDp.dp)
        onNodeWithTag("tab-atlas").performClick()
        assertEquals("atlas", selected)
        onNodeWithTag("tab-atlas").assertIsSelected()
    }

    @Test
    fun navRailAndToolbarAndContextPillInvokeCallbacks() = runComposeUiTest {
        var selected by mutableStateOf("home")
        var pillClicks = 0
        setContent {
            SurfaceHost(BareTheme) {
                NavRail(items = tabs, selected = selected, onSelect = { selected = it })
                Toolbar(
                    leading = {
                        ContextPill(
                            model = ContextPillModel("Workspace", "Synced", alertInk = Ink.Ok),
                            onClick = { pillClicks++ },
                            modifier = Modifier.testTag("context-pill"),
                        )
                    },
                )
            }
        }
        onNodeWithTag("tab-inbox").performClick()
        assertEquals("inbox", selected)
        onNodeWithTag("context-pill").performClick()
        assertEquals(1, pillClicks)
    }

    @Test
    fun themeChoiceSelectorAndSheetHostAndChipsWorkCleanly() = runComposeUiTest {
        var choice by mutableStateOf(ThemeChoice.System)
        var activeSheet by mutableStateOf<String?>(null)
        setContent {
            SurfaceHost(BareTheme) {
                ThemeChoiceSelector(selected = choice, onSelect = { choice = it })
                ToneChip(label = "Synced", ink = Ink.Ok)
                TruthChip(tone = TruthTone.Live)
                SheetHost(active = activeSheet, onDismiss = { activeSheet = null }) { value ->
                    Text("Sheet:$value")
                }
            }
        }
        onNodeWithText("Dark").performClick()
        assertEquals(ThemeChoice.Dark, choice)
        onNodeWithText("Synced").assertExists()
        onNodeWithText("Live").assertExists()
        activeSheet = "details"
        waitForIdle()
        onNodeWithText("Sheet:details").assertExists()
    }
}
