package dev.shibasis.reaktor.conductor.placement

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSession
import dev.shibasis.reaktor.conductor.InteractiveAgentRuntime
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.Qualification
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.appserver.AntigravityAppRuntime
import dev.shibasis.reaktor.conductor.cli.AntigravityApp
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AntigravityPlacementTest {
    private lateinit var home: File

    private val headless = object : InteractiveAgentRuntime {
        override val kind = RuntimeKind.Gemini
        override val interactive = Qualification.unavailable
        override fun run(request: AgentRequest): Flow<AgentEvent> = emptyFlow()
        override suspend fun open(request: AgentRequest): AgentSession = error("Placement opens no session")
    }

    @BeforeTest fun machine() {
        home = Files.createTempDirectory("antigravity-placement").toFile()
    }

    @AfterTest fun clean() {
        home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
    }

    private fun runtime(installed: Boolean): AntigravityAppRuntime {
        val bundle = home.resolve(if (installed) "Antigravity.app" else "Missing.app")
        if (installed) {
            bundle.resolve("Contents/Resources/bin/language_server").apply {
                parentFile.mkdirs()
                writeText("#!/bin/sh\n")
                check(setExecutable(true))
            }
        }
        val app = AntigravityApp(home, bundle)
        return AntigravityAppRuntime(app, CoroutineScope(Dispatchers.Unconfined), headless = headless)
    }

    private fun placed(decision: Placement) = assertIs<Placement.Placed>(decision).placement

    @Test fun theAppIsTheUnattendedDefaultAndManagedAlwaysRunsTheCli() {
        val app = runtime(installed = true)
        val auto = placed(app.place(ExecutionTarget.Auto, PlacementDemand()))
        assertEquals(ExecutionPlacement(ExecutionTarget.Auto, PlacementSurface.Desktop, "Antigravity app"), auto)
        val managed = placed(app.place(ExecutionTarget.Managed, PlacementDemand()))
        assertEquals(ExecutionPlacement(ExecutionTarget.Managed, PlacementSurface.Managed, "Antigravity CLI"), managed)
        val huge = placed(app.place(ExecutionTarget.Auto, PlacementDemand(promptBytes = 900_000)))
        assertEquals(PlacementSurface.Managed, huge.surface)
    }

    @Test fun withoutTheAppAutoFallsBackAndDesktopIsRefusedWithAlternatives() {
        val missing = runtime(installed = false)
        assertEquals(PlacementSurface.Managed, placed(missing.place(ExecutionTarget.Auto, PlacementDemand())).surface)
        val desktop = assertIs<Placement.Refused>(missing.place(ExecutionTarget.Desktop, PlacementDemand()))
        assertEquals(ManagedAlternatives, desktop.alternatives)
        val reason = "Antigravity desktop is unavailable because the Antigravity app is not installed"
        assertEquals("$reason. Choose Managed or Auto instead.", desktop.message)
    }

    @Test fun aConversationContinuesOnlyInTheApp() {
        val resume = PlacementDemand(resume = ProviderSession(RuntimeKind.Gemini, "conversation"))
        val managed = assertIs<Placement.Refused>(runtime(installed = true).place(ExecutionTarget.Managed, resume))
        assertEquals(DesktopAlternatives, managed.alternatives)
        val continued = placed(runtime(installed = true).place(ExecutionTarget.Auto, resume))
        assertEquals(PlacementSurface.Desktop, continued.surface)
        val missing = assertIs<Placement.Refused>(runtime(installed = false).place(ExecutionTarget.Auto, resume))
        val expected = "This conversation cannot continue in Antigravity because the Antigravity app is not installed."
        assertEquals(expected, missing.message)
    }
}
