package dev.shibasis.reaktor.conductor.placement

import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.EchoRuntime
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.ToolPolicy
import dev.shibasis.reaktor.conductor.appserver.AgentRuntimes
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspaceInfo
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecutionPlacementTest {
    @Test fun aRuntimeWithoutAPlacementPolicyRunsManagedAndRefusesDesktopWithAlternatives() {
        val runtime = EchoRuntime(RuntimeKind.Gateway)
        val auto = assertIs<Placement.Placed>(runtime.place(ExecutionTarget.Auto, PlacementDemand())).placement
        assertEquals(ExecutionPlacement(ExecutionTarget.Auto, PlacementSurface.Managed, "Gateway harness"), auto)
        val managed = runtime.place(ExecutionTarget.Managed, PlacementDemand()).placed()
        assertEquals(PlacementSurface.Managed, managed.surface)
        val desktop = assertIs<Placement.Refused>(runtime.place(ExecutionTarget.Desktop, PlacementDemand()))
        assertEquals(ManagedAlternatives, desktop.alternatives)
        assertEquals("Gateway has no desktop app in this workspace. Choose Managed or Auto instead.", desktop.message)
        assertEquals(desktop.message, assertFailsWith<IllegalStateException> { desktop.placed() }.message)
    }

    @Test fun aRefusalNamesItsAlternativesOnceAndKeepsABareReasonVerbatim() {
        val bare = "Open the Codex desktop app before continuing this thread."
        assertEquals(bare, assertIs<Placement.Refused>(ExecutionTarget.Desktop.refused(bare)).message)
        val schema = assertIs<Placement.Refused>(
            ExecutionTarget.Desktop.refused("The app cannot enforce this schema.", ManagedAlternatives),
        )
        assertEquals("The app cannot enforce this schema. Choose Managed or Auto instead.", schema.message)
        val resume = assertIs<Placement.Refused>(
            ExecutionTarget.Managed.refused("Continuing happens in the app", DesktopAlternatives),
        )
        assertEquals("Continuing happens in the app. Choose Desktop or Auto instead.", resume.message)
    }

    @Test fun theTargetTravelsAsOneAttributeAndAnUnknownValueReadsAsAuto() {
        val spec = AgentSpec(AgentId("codex"), "Codex", RuntimeKind.Codex, "")
        assertEquals(ExecutionTarget.Auto, spec.executionTarget)
        ExecutionTarget.entries.forEach { target ->
            val tagged = spec.copy(attributes = mapOf(ExecutionTarget.Attribute to target.name))
            assertEquals(target, tagged.executionTarget)
        }
        assertEquals(ExecutionTarget.Auto, ExecutionTarget.of(mapOf(ExecutionTarget.Attribute to "Phone")))
    }

    @Test fun demandIsReadFromTheRequestThatWillBeDispatched() {
        val writes = ToolPolicy(allowWrites = true)
        val spec = AgentSpec(AgentId("claude"), "Claude", RuntimeKind.ClaudeCode, "", tools = writes)
        val session = ProviderSession(RuntimeKind.ClaudeCode, "cli-1")
        val schema = JsonObject(emptyMap())
        val demand = PlacementDemand.of(AgentRequest(spec, "界", "/work", resume = session, outputSchema = schema))
        assertEquals(PlacementDemand(session, structuredOutput = true, tools = spec.tools, promptBytes = 3), demand)
        assertFalse(PlacementDemand.of(AgentRequest(spec, "plain", "/work")).structuredOutput)
    }

    @Test fun providerTargetsListEveryTargetOnceAsAPlacementOrARefusal() {
        val runtimes = mapOf(
            RuntimeKind.Gateway to EchoRuntime(RuntimeKind.Gateway),
            RuntimeKind.ChatGptGemini to EchoRuntime(RuntimeKind.ChatGptGemini),
        )
        val gateway = AgentRuntimes.targets(runtimes).single()
        assertEquals(RuntimeKind.Gateway, gateway.runtime)
        assertEquals(setOf(ExecutionTarget.Auto, ExecutionTarget.Managed), gateway.placements.keys)
        assertEquals(setOf(ExecutionTarget.Desktop), gateway.refusals.keys)
        assertEquals(ExecutionTarget.entries.toSet(), gateway.placements.keys + gateway.refusals.keys)
        val info = AgentWorkspaceInfo("/work", listOf(RuntimeKind.Gateway), 1, targets = listOf(gateway))
        assertEquals(gateway, info.targets(RuntimeKind.Gateway))
        assertNull(info.targets(RuntimeKind.Codex))
    }

    @Test fun aPreflightIsAdmittedOnlyWithoutARefusalAndAWarningNeverRefuses() {
        val pass = PreflightCheck.of("folder", null, "Workspace root")
        val warn = PreflightCheck("quota", PreflightVerdict.Warn, "Provider reported usageLimitExceeded")
        val refuse = PreflightCheck.of("transport", "Batch transport is not configured")
        assertEquals(PreflightCheck("folder", PreflightVerdict.Pass, "Workspace root"), pass)
        assertEquals(PreflightVerdict.Refuse, refuse.verdict)
        assertTrue(ExecutionPreflight(RuntimeKind.Codex, ExecutionTarget.Auto, null, listOf(pass, warn)).admitted)
        val refused = ExecutionPreflight(RuntimeKind.Codex, ExecutionTarget.Auto, null, listOf(pass, refuse, warn))
        assertFalse(refused.admitted)
        assertEquals(refuse, refused.refusal)
    }
}
