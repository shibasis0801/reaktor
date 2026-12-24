package dev.shibasis.reaktor.conductor.appserver.matrix

import dev.shibasis.reaktor.conductor.appserver.AntigravityAppRuntime
import dev.shibasis.reaktor.conductor.appserver.ClaudeApp
import dev.shibasis.reaktor.conductor.appserver.ClaudeAppRuntime
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerExecutable
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerRuntime
import dev.shibasis.reaktor.conductor.appserver.CodexDesktopDefaults
import dev.shibasis.reaktor.conductor.cli.AntigravityApp
import dev.shibasis.reaktor.conductor.lane.HarnessProvider
import dev.shibasis.reaktor.conductor.lane.ProviderMatrix
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.PlacedAgentRuntime
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The matrix's one declared column, checked against each vendor adapter's own placement rather than a stand-in. */
class ProviderMatrixPlacementTest {
    private val matrix = ProviderMatrix.of()
    private val schema = PlacementDemand(structuredOutput = true)
    private val installed = Files.createTempDirectory("provider-matrix").toFile().apply { deleteOnExit() }
    private val missing = File(installed, "Missing.app")

    private fun codex() = CodexAppServerRuntime(CoroutineScope(Dispatchers.Unconfined)) {
        CodexAppServerExecutable("codex", desktopApplication = installed)
    }.apply {
        desktopAvailable = { true }
        desktopDefaults = { CodexDesktopDefaults("read-only", "never") }
    }

    private fun claude() = ClaudeAppRuntime(ClaudeApp(home = installed, bundle = installed))

    private fun antigravity() = AntigravityAppRuntime(AntigravityApp(home = installed, bundle = missing))

    @Test
    fun eachAdapterTakesAResponseSchemaExactlyWhereTheMatrixSays() {
        val adapters = mapOf<HarnessProvider, PlacedAgentRuntime>(
            HarnessProvider.Codex to codex(),
            HarnessProvider.Claude to claude(),
            HarnessProvider.Antigravity to antigravity(),
        )
        adapters.forEach { (provider, adapter) ->
            PlacementSurface.entries.forEach { surface ->
                val target = when (surface) {
                    PlacementSurface.Desktop -> ExecutionTarget.Desktop
                    PlacementSurface.Managed -> ExecutionTarget.Managed
                }
                val takes = adapter.place(target, schema) is Placement.Placed
                assertEquals(matrix.cell(provider, surface).schema, takes, "$provider $surface")
            }
        }
    }

    @Test
    fun aDesktopTheMatrixOffersIsOneTheAdapterPlacesAndAMissingAppIsRefusedNotFaked() {
        val claude = assertIs<Placement.Placed>(claude().place(ExecutionTarget.Desktop, PlacementDemand()))
        assertEquals(PlacementSurface.Desktop, claude.placement.surface)
        assertTrue(claude.placement.attended)
        val codex = assertIs<Placement.Placed>(codex().place(ExecutionTarget.Desktop, PlacementDemand()))
        assertEquals(PlacementSurface.Desktop, codex.placement.surface)

        val absent = antigravity()
        val refused = assertIs<Placement.Refused>(absent.place(ExecutionTarget.Desktop, PlacementDemand()))
        assertTrue("not installed" in refused.reason, refused.reason)
        val auto = assertIs<Placement.Placed>(absent.place(ExecutionTarget.Auto, PlacementDemand()))
        assertEquals(PlacementSurface.Managed, auto.placement.surface)
        val uninstalled = ClaudeAppRuntime(ClaudeApp(home = installed, bundle = missing))
        val gone = assertIs<Placement.Refused>(uninstalled.place(ExecutionTarget.Desktop, PlacementDemand()))
        assertTrue("not installed" in gone.reason, gone.reason)
    }
}
