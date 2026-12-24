package dev.shibasis.reaktor.conductor.placement

import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ToolPolicy
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerExecutable
import dev.shibasis.reaktor.conductor.appserver.CodexAppServerRuntime
import dev.shibasis.reaktor.conductor.appserver.CodexDesktopDefaults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CodexPlacementTest {
    private val writes = PlacementDemand(tools = ToolPolicy(allowWrites = true))

    private fun runtime(installed: Boolean, running: Boolean = true, sandbox: String = "danger-full-access") =
        CodexAppServerRuntime(CoroutineScope(Dispatchers.Unconfined)) {
            CodexAppServerExecutable("codex", desktopApplication = File("/Applications/ChatGPT.app"))
        }.apply {
            desktopAvailable = { installed }
            desktopRunning = { running }
            desktopDefaults = { CodexDesktopDefaults(sandbox, "never") }
        }

    private fun placed(decision: Placement) = assertIs<Placement.Placed>(decision).placement

    @Test fun automaticUsesTheDesktopAppOnlyWhenItHonoursThePermissionsAndFallsBackToTheServer() {
        val desktop = placed(runtime(installed = true).place(ExecutionTarget.Auto, writes))
        assertEquals(ExecutionPlacement(ExecutionTarget.Auto, PlacementSurface.Desktop, "Codex desktop app"), desktop)
        val mismatched = placed(runtime(installed = true, sandbox = "read-only").place(ExecutionTarget.Auto, writes))
        assertEquals(ExecutionPlacement(ExecutionTarget.Auto, PlacementSurface.Managed, "Codex app-server"), mismatched)
        val missing = placed(runtime(installed = false).place(ExecutionTarget.Auto, writes))
        assertEquals(PlacementSurface.Managed, missing.surface)
        val schema = placed(runtime(installed = true).place(ExecutionTarget.Auto, writes.copy(structuredOutput = true)))
        assertEquals(PlacementSurface.Managed, schema.surface)
    }

    @Test fun managedNeverOpensTheAppAndDesktopRefusesWhatTheAppCannotHonour() {
        val managed = placed(runtime(installed = true).place(ExecutionTarget.Managed, writes))
        assertEquals(ExecutionPlacement(ExecutionTarget.Managed, PlacementSurface.Managed, "Codex app-server"), managed)
        val missing = assertIs<Placement.Refused>(runtime(installed = false).place(ExecutionTarget.Desktop, writes))
        assertEquals("The Codex desktop app is not installed", missing.reason)
        assertEquals(ManagedAlternatives, missing.alternatives)
        val readOnly = runtime(installed = true, sandbox = "read-only")
        val permissions = assertIs<Placement.Refused>(readOnly.place(ExecutionTarget.Desktop, writes))
        val expected = "The Codex desktop app must use danger-full-access permissions and never ask for approvals"
        assertEquals(expected, permissions.reason)
        val desktop = placed(runtime(installed = true).place(ExecutionTarget.Desktop, writes))
        assertEquals(PlacementSurface.Desktop, desktop.surface)
    }

    @Test fun managedContinuationResumesOnAppServerWhileDesktopNativeContinuationGuardsTheApp() {
        val resume = writes.copy(resume = ProviderSession(RuntimeKind.Codex, "thread-1"))
        val managed = placed(runtime(installed = false, running = false).place(ExecutionTarget.Managed, resume))
        assertEquals(ExecutionPlacement(ExecutionTarget.Managed, PlacementSurface.Managed, "Codex app-server"), managed)
        val managedSchema = placed(runtime(installed = false).place(ExecutionTarget.Managed, resume.copy(structuredOutput = true)))
        assertEquals(PlacementSurface.Managed, managedSchema.surface)
        val autoManaged = placed(
            runtime(installed = false).place(ExecutionTarget.Auto, resume, PlacementContext(managedContinuation = true)),
        )
        assertEquals(PlacementSurface.Managed, autoManaged.surface)
        val closedApp = runtime(installed = true, running = false)
        val closed = assertIs<Placement.Refused>(closedApp.place(ExecutionTarget.Auto, resume))
        assertEquals("Open the Codex desktop app before continuing this thread.", closed.message)
        val continued = placed(runtime(installed = true).place(ExecutionTarget.Auto, resume))
        assertEquals(PlacementSurface.Desktop, continued.surface)
    }
}
