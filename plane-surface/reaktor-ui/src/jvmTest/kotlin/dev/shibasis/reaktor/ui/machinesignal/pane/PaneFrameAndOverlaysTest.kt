@file:OptIn(kotlin.time.ExperimentalTime::class)

package dev.shibasis.reaktor.ui.machinesignal.pane

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.PanePreferences
import dev.shibasis.reaktor.surface.ViewState
import dev.shibasis.reaktor.surface.compose.SurfaceHost
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.mobile.MinTouchTargetDp
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.surface.MachineSignalAppearances
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class PaneFrameAndOverlaysTest {
    @Test
    fun paneRegionsSpecMatchesSurfacePlanAtWideAndCompactWidths() {
        val metrics = PaneMetrics()
        val wide = PaneRegions.planFor(width = 1280f, height = 800f, metrics = metrics)
        assertFalse(PaneRegions.InspectorId in wide.overlays)
        assertTrue(PaneRegions.InspectorId in wide.sizes)
        assertTrue(wide.mainWidth >= metrics.mainMinWidth)

        val compact = PaneRegions.planFor(width = 800f, height = 600f, metrics = metrics)
        assertTrue(PaneRegions.InspectorId in compact.overlays)
        assertEquals(800f, compact.mainWidth)

        val hidden = PaneRegions.planFor(
            width = 1280f,
            height = 800f,
            metrics = metrics,
            preferences = PanePreferences(hidden = setOf(PaneRegions.InspectorId)),
        )
        assertFalse(PaneRegions.InspectorId in hidden.sizes)
    }

    @Test
    fun paneReadStateTracksStalenessAndViewStateWithKotlinTime() {
        val readState = PaneReadState(policy = PaneReadPolicy.OnOpen, staleAfter = 30.seconds)
        val t0 = Instant.fromEpochSeconds(1_000)
        assertTrue(readState.shouldRead(t0))
        assertTrue(readState.begin("scope-a"))
        assertEquals(ViewState.Loading, readState.viewState(t0, hasData = false))

        readState.finish("scope-a", at = t0)
        assertFalse(readState.shouldRead(t0 + 10.seconds))
        assertNull(readState.viewState(t0 + 10.seconds, hasData = true))
        assertTrue(readState.shouldRead(t0 + 35.seconds))
        assertEquals(ViewState.Stale, readState.viewState(t0 + 35.seconds, hasData = true))
    }

    @Test
    fun paneFrameDocksInspectorOnWideViewportAndOverlaysOnNarrowViewport() = runComposeUiTest {
        val snapshot = MachineSignalSnapshot.Board
        val appearances = MachineSignalAppearances(snapshot)
        val metrics = PaneMetrics(
            inspectorWidth = 240f,
            inspectorMinWidth = 200f,
            inspectorMaxWidth = 280f,
            mainMinWidth = 300f,
            endOverlayBelow = 600f,
        )
        var wide by mutableStateOf(true)
        setContent {
            SurfaceHost(snapshot, appearances) {
                Box(Modifier.requiredSize(width = if (wide) 760.dp else 480.dp, height = 560.dp)) {
                    PaneFrame(
                        spec = PaneFrameSpec(
                            id = "demo",
                            title = "Overview",
                            truth = TruthClass.Live,
                            metrics = metrics,
                        ),
                        inspector = InspectorState(open = true, title = "Details") to InspectorContent {
                            Text("Inspector details")
                        },
                    ) {
                        Text("Main canvas")
                    }
                }
            }
        }
        onNodeWithTag("pane-inspector:docked").assertExists()
        onNodeWithText("Main canvas").assertExists()
        wide = false
        waitForIdle()
        onNodeWithTag("pane-inspector:overlay").assertExists()
    }

    @Test
    fun commandPaletteRowNavigatesWithoutExecutingWhileTrailingRunExecutes() = runComposeUiTest {
        val snapshot = MachineSignalSnapshot.Touch
        val appearances = MachineSignalAppearances(snapshot)
        val events = mutableListOf<String>()
        var open by mutableStateOf(true)
        val items = listOf(
            CommandPaletteItem(
                id = "check-suite",
                section = "Checks",
                title = "Run verification",
                runnable = true,
                onOpen = { events += "open" },
                onRun = { events += "run" },
            ),
        )
        setContent {
            SurfaceHost(snapshot, appearances) {
                CommandPalette(visible = open, items = items, onDismiss = { open = false })
            }
        }
        onNodeWithTag("palette-row:check-suite").performClick()
        assertEquals(listOf("open"), events)

        open = true
        waitForIdle()
        onNodeWithTag("palette-run:check-suite").performClick()
        assertEquals(listOf("open", "run"), events)
    }

    @Test
    fun decisionSheetRequiresTwoStepConfirmationForOneWayDoorDecisions() = runComposeUiTest {
        val snapshot = MachineSignalSnapshot.Touch
        val appearances = MachineSignalAppearances(snapshot)
        val chosen = mutableListOf<Pair<String, String>>()
        var open by mutableStateOf(false)
        val item = DecisionItem(
            id = "dec-1",
            title = "Publish release",
            summary = "Promote artifact to production channel.",
            oneWayDoor = true,
            options = listOf(DecisionOption("ship", "Ship now", irreversible = true)),
        )
        setContent {
            SurfaceHost(snapshot, appearances) {
                DecisionBanner(items = listOf(item), onOpen = { open = true })
                DecisionSheet(
                    visible = open,
                    items = listOf(item),
                    initialId = item.id,
                    actions = DecisionActions(
                        onChoose = { id, opt -> chosen += id to opt },
                        onDismiss = { open = false },
                    ),
                )
            }
        }
        onNodeWithTag("decision-banner").assertExists().performClick()
        waitForIdle()
        onNodeWithTag("decision-option:ship").performClick()
        assertEquals(emptyList(), chosen)
        onNodeWithTag("decision-confirm-panel").assertExists()
        onNodeWithTag("decision-confirm-button").performClick()
        assertEquals(listOf("dec-1" to "ship"), chosen)
    }

    @Test
    fun decisionSheetResetsCustomInputWhenSwitchingDecisions() = runComposeUiTest {
        val snapshot = MachineSignalSnapshot.Touch
        val appearances = MachineSignalAppearances(snapshot)
        val first = DecisionItem(
            id = "dec-a",
            title = "First decision",
            summary = "Choose for A",
            options = listOf(DecisionOption("a1", "Option A")),
        )
        val second = DecisionItem(
            id = "dec-b",
            title = "Second decision",
            summary = "Choose for B",
            options = listOf(DecisionOption("b1", "Option B")),
        )
        setContent {
            SurfaceHost(snapshot, appearances) {
                DecisionSheet(
                    visible = true,
                    items = listOf(first, second),
                    initialId = first.id,
                    actions = DecisionActions(onChoose = { _, _ -> }, onCustomSubmit = { _, _ -> }),
                )
            }
        }
        onNodeWithTag("decision-custom-input").performTextInput("Only for A")
        onNodeWithText("Only for A").assertExists()
        listOf("decision-prev", "decision-next", "decision-close").forEach { tag ->
            val bounds = onNodeWithTag(tag).getBoundsInRoot()
            assertTrue((bounds.right - bounds.left) >= MinTouchTargetDp.dp)
            assertTrue((bounds.bottom - bounds.top) >= MinTouchTargetDp.dp)
        }
        onNodeWithContentDescription("Next decision").performClick()
        waitForIdle()
        onNodeWithText("Second decision").assertExists()
        onNodeWithText("Only for A").assertDoesNotExist()
    }
}
