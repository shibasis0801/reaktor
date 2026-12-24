package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.EchoRuntime
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.lane.LaneControl.CommandApproval
import dev.shibasis.reaktor.conductor.lane.LaneControl.Elicitation
import dev.shibasis.reaktor.conductor.lane.LaneControl.FileApproval
import dev.shibasis.reaktor.conductor.lane.LaneControl.Interrupt
import dev.shibasis.reaktor.conductor.lane.LaneControl.Permissions
import dev.shibasis.reaktor.conductor.lane.LaneControl.Questions
import dev.shibasis.reaktor.conductor.lane.LaneControl.Start
import dev.shibasis.reaktor.conductor.lane.LaneControl.Steer
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.placement.place
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class ProviderMatrixTest {
    private val matrix = ProviderMatrix.of()
    private val available = matrix.cells.filter { it.available }
    private val managed = PlacementSurface.Managed
    private val desktop = PlacementSurface.Desktop

    @Test
    fun everyProviderSurfaceAndContinuationHasExactlyOneCell() {
        assertEquals(HarnessProvider.entries.size * PlacementSurface.entries.size * 2, matrix.cells.size)
        assertEquals(matrix.cells.size, matrix.cells.map { Triple(it.provider, it.surface, it.resuming) }.toSet().size)
    }

    @Test
    fun eachVendorOffersOnlyTheControlsItsSessionTakes() {
        val everything = LaneControl.entries
        assertEquals(everything, matrix.cell(HarnessProvider.Codex, managed).supported)
        assertEquals(everything, matrix.cell(HarnessProvider.Codex, managed, resuming = true).supported)
        assertEquals(everything, matrix.cell(HarnessProvider.Codex, desktop).supported)
        assertEquals(listOf(Start, Steer), matrix.cell(HarnessProvider.Codex, desktop, resuming = true).supported)
        assertEquals(listOf(Start, Steer, Interrupt, Questions, Permissions),
            matrix.cell(HarnessProvider.Claude, managed).supported)
        assertEquals(listOf(Start), matrix.cell(HarnessProvider.Claude, desktop).supported)
        assertEquals(listOf(Start, Interrupt), matrix.cell(HarnessProvider.Antigravity, managed).supported)
        assertEquals(listOf(Start, Steer, Interrupt), matrix.cell(HarnessProvider.Antigravity, desktop).supported)
        assertEquals(listOf(Start), matrix.cell(HarnessProvider.Custom, managed).supported)

        val approvals = setOf(CommandApproval, FileApproval, Elicitation)
        HarnessProvider.entries.filter { it != HarnessProvider.Codex }.forEach { provider ->
            PlacementSurface.entries.forEach { surface ->
                assertTrue(matrix.cell(provider, surface).unsupported.containsAll(approvals), "$provider $surface")
            }
        }
        assertFalse(matrix.cell(HarnessProvider.Claude, desktop).supports(Steer))
        assertFalse(matrix.cell(HarnessProvider.Antigravity, managed).supports(Steer))
        assertFalse(matrix.cell(HarnessProvider.Codex, desktop, resuming = true).supports(Interrupt))
    }

    @Test
    fun aRestartRejoinsOnlySessionsTheVendorsOwnAppRuns() {
        assertTrue(matrix.cell(HarnessProvider.Claude, desktop).rejoins)
        assertTrue(matrix.cell(HarnessProvider.Antigravity, desktop).rejoins)
        assertTrue(matrix.cell(HarnessProvider.Codex, desktop, resuming = true).rejoins)
        val shown = matrix.cell(HarnessProvider.Codex, desktop).handling(LaneFailure.HostRestart)
        assertEquals(LanePhase.OutcomeUnknown, shown?.lands)
        assertEquals(LaneRecovery.SHOWN_ONLY, shown?.why)
        HarnessProvider.entries.forEach { provider ->
            val restart = matrix.cell(provider, managed).handling(LaneFailure.HostRestart)
            assertEquals(LanePhase.OutcomeUnknown, restart?.lands, "$provider")
            val why = if (provider == HarnessProvider.Custom) LaneRecovery.CUSTOM_HARNESS else LaneRecovery.HOST_BOUND
            assertEquals(why, restart?.why, "$provider")
        }
        available.forEach { cell ->
            val rule = LaneRecovery.afterRestart(cell.provider, cell.surface, cell.resuming)
            assertEquals(rule == LaneRecovery.REJOINABLE, cell.rejoins, cell.line)
            val lapse = cell.handling(LaneFailure.ReconnectLapsed)
            assertEquals(cell.rejoins, lapse != null, cell.line)
            lapse?.let {
                assertEquals(LanePhase.Reconnecting, it.from)
                assertEquals(LanePhase.OutcomeUnknown, it.lands)
            }
        }
    }

    @Test
    fun noFailureEverSendsATurnThatLeftTheHostAgain() {
        matrix.cells.flatMap { it.failures }.forEach { assertFalse(it.resent, "$it") }
        available.forEach { cell ->
            assertEquals(LaneFailure.entries.size - if (cell.rejoins) 0 else 1, cell.failures.size, cell.line)
        }
    }

    @Test
    fun lifecycleFailuresLandWhereTheLaneTimersSay() {
        available.forEach { cell ->
            assertEquals(LanePhase.OutcomeUnknown, cell.handling(LaneFailure.SilentEnd)?.lands, cell.line)
            val pickup = cell.handling(LaneFailure.PickupLapsed)
            assertEquals(LanePhase.Dispatched, pickup?.from, cell.line)
            assertEquals(LanePhase.OutcomeUnknown, pickup?.lands, cell.line)
            assertEquals(LanePhase.OutcomeUnknown, cell.handling(LaneFailure.StallLapsed)?.lands, cell.line)
            val drain = cell.handling(LaneFailure.DrainTimeout)
            assertEquals(LanePhase.Failed, drain?.lands, cell.line)
            assertEquals("drainTimeout after ${5.minutes.inWholeMilliseconds} ms in Draining", drain?.why)
        }
    }

    @Test
    fun anInterruptCancelsOnlyWhereTheVendorTakesIt() {
        available.forEach { cell ->
            val stop = requireNotNull(cell.handling(LaneFailure.Interrupt)) { cell.line }
            if (cell.supports(Interrupt)) {
                assertEquals(LanePhase.Cancelled, stop.lands, cell.line)
            } else {
                assertEquals(LanePhase.Running, stop.lands, cell.line)
                assertTrue(stop.why.startsWith("The vendor cannot interrupt this session"), stop.why)
            }
        }
    }

    @Test
    fun aVendorSessionShowsByItsNativeAddressAndACustomOneHasNone() {
        val prefixes = mapOf(HarnessProvider.Claude to "claude", HarnessProvider.Codex to "codex",
            HarnessProvider.Antigravity to "agy")
        prefixes.forEach { (provider, prefix) ->
            PlacementSurface.entries.forEach { surface ->
                assertEquals(SessionVisibility(NativeAddressState.Published, prefix),
                    matrix.cell(provider, surface).visibility, "$provider $surface")
            }
        }
        assertEquals(SessionVisibility(NativeAddressState.Unavailable),
            matrix.cell(HarnessProvider.Custom, managed).visibility)
    }

    @Test
    fun aCustomHarnessHasNoDesktopAndTheDefaultPlacementRefusesOne() {
        val cell = matrix.cell(HarnessProvider.Custom, desktop)
        assertFalse(cell.available)
        assertTrue(cell.supported.isEmpty() && cell.failures.isEmpty())
        assertEquals(ProviderMatrix.CUSTOM_DESKTOP, cell.refusal)
        val custom = EchoRuntime(RuntimeKind.Local)
        assertIs<Placement.Refused>(custom.place(ExecutionTarget.Desktop, PlacementDemand()))
        val auto = assertIs<Placement.Placed>(custom.place(ExecutionTarget.Auto, PlacementDemand()))
        assertEquals(managed, auto.placement.surface)
    }

    @Test
    fun theStatusLinesNameEveryCellAndOnlyTheContinuationsThatDiffer() {
        val lines = matrix.describe()
        val shown = lines.joinToString("\n")
        assertEquals(HarnessProvider.entries.size * PlacementSurface.entries.size + 1, lines.size, shown)
        assertTrue(lines.any { it.startsWith("Codex desktop, resuming: start, steer;") }, shown)
        assertTrue(lines.any { it.startsWith("Custom desktop: unavailable;") }, shown)
        assertTrue(lines.any { it.startsWith("Claude desktop: start;") && "claude:<id>" in it }, shown)
    }
}
