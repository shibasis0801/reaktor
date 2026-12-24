package dev.shibasis.reaktor.conductor.workspace.target

import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentActivityItem
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.AgentUsageLimit
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.placement.ExecutionPlacement
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.ManagedAlternatives
import dev.shibasis.reaktor.conductor.placement.PlacedAgentRuntime
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.placement.PreflightCheck
import dev.shibasis.reaktor.conductor.placement.PreflightVerdict
import dev.shibasis.reaktor.conductor.placement.executionTarget
import dev.shibasis.reaktor.conductor.placement.on
import dev.shibasis.reaktor.conductor.placement.refused
import dev.shibasis.reaktor.conductor.workspace.AgentCollaboration
import dev.shibasis.reaktor.conductor.workspace.AgentParticipantRun
import dev.shibasis.reaktor.conductor.workspace.AgentPartner
import dev.shibasis.reaktor.conductor.workspace.AgentRunRecord
import dev.shibasis.reaktor.conductor.workspace.AgentRunStatus
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.AgentTaskTarget
import dev.shibasis.reaktor.conductor.workspace.AgentTransport
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.capacity.QuotaStops
import dev.shibasis.reaktor.conductor.workspace.taskStatus
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceTargetsTest {
    private val attendedApp = ExecutionPlacement(ExecutionTarget.Desktop, PlacementSurface.Desktop, "Fixture app", true)

    private class AppRuntime(
        override val kind: RuntimeKind,
        private val installed: Boolean = true,
    ) : PlacedAgentRuntime {
        val requests = Channel<AgentRequest>(Channel.UNLIMITED)
        val sent = CompletableDeferred<Unit>()

        override fun place(target: ExecutionTarget, demand: PlacementDemand): Placement = when {
            target != ExecutionTarget.Desktop -> target.on(PlacementSurface.Managed, "Fixture harness")
            !installed -> target.refused("The fixture app is not installed", ManagedAlternatives)
            demand.structuredOutput -> target.refused("The fixture app cannot enforce a schema", ManagedAlternatives)
            else -> target.on(PlacementSurface.Desktop, "Fixture app", attended = true)
        }

        override fun run(request: AgentRequest): Flow<AgentEvent> = flow {
            val agent = request.agent.id
            requests.send(request)
            if (request.agent.executionTarget == ExecutionTarget.Desktop) {
                val waiting = AgentActivityItem("fixture-send", ActivityKind.Control, "Send it", ActivityStatus.Waiting)
                emit(AgentEvent.Activity(agent, waiting))
                sent.await()
            }
            val session = ProviderSession(kind, "fixture-${agent.value}")
            emit(AgentEvent.Started(agent, session))
            emit(AgentEvent.Finished(agent, AgentOutcome(agent, "done", true, session = session)))
        }
    }

    private class LimitedRuntime(private val reset: Long) : AgentRuntime {
        override val kind = RuntimeKind.ClaudeCode

        override fun run(request: AgentRequest): Flow<AgentEvent> = flow {
            val agent = request.agent.id
            val limit = AgentUsageLimit(RuntimeKind.ClaudeCode, "usage_limit_reached", reset)
            emit(AgentEvent.Started(agent, null))
            emit(AgentEvent.Finished(agent, AgentOutcome(agent, "", false, failure = "Limited", usageLimit = limit)))
        }
    }

    private fun fixture(
        runtimes: Map<RuntimeKind, AgentRuntime>,
        kernelRead: (suspend (String, JsonObject) -> JsonElement)? = null,
        body: suspend (AgentWorkspace, File) -> Unit,
    ) = runBlocking {
        val temporary = File(System.getProperty("java.io.tmpdir"))
        val root = Files.createTempDirectory("targets-root").toRealPath().toFile()
        val data = Files.createTempDirectory("targets-data")
        try {
            AgentWorkspace(root, data, runtimes, discover = { ProviderCapability(it) }, kernelRead = kernelRead)
                .use { body(it, root) }
        } finally {
            root.deleteTreeSafely(within = temporary)
            data.toFile().deleteTreeSafely(within = temporary)
        }
    }

    private suspend fun AgentWorkspace.settled(id: String): AgentRunRecord = withTimeout(10_000) {
        var record = get(id)
        while (record.status == AgentRunStatus.Running) record = awaitChange(id, record.revision, 5_000)
        record
    }

    private fun refusal(workspace: AgentWorkspace, request: AgentSubmission): String? =
        assertFailsWith<IllegalArgumentException> { workspace.submit(request) }.message

    @Test fun desktopPlacesOneAgentOutsideWorkflowsCouncilsAndBatch() {
        val desktop = AgentSubmission("desktop", RuntimeKind.Codex, "Review", target = ExecutionTarget.Desktop)
        val compare = desktop.copy(collaboration = AgentCollaboration.Compare)
        val batch = desktop.copy(transport = AgentTransport.Batch)
        assertNull(WorkspaceTargets.desktopRefusal(desktop))
        assertNull(WorkspaceTargets.desktopRefusal(batch.copy(target = ExecutionTarget.Auto)))
        assertEquals("Desktop places one agent in its app; use Single", WorkspaceTargets.desktopRefusal(compare))
        val council = WorkspaceTargets.desktopRefusal(desktop.copy(councilHybrid = true))
        assertEquals("Workflows and councils run as managed stages", council)
        assertEquals("Batch transport is managed; use Interactive or Automatic", WorkspaceTargets.desktopRefusal(batch))
        val refused = assertIs<Placement.Refused>(WorkspaceTargets.place(batch, AppRuntime(RuntimeKind.Codex)))
        assertEquals(ManagedAlternatives, refused.alternatives)
        val unconfigured = assertIs<Placement.Refused>(WorkspaceTargets.place(desktop, null))
        assertEquals("Provider is not configured", unconfigured.message)
    }

    @Test fun placementDemandMirrorsWhatDispatchWillAsk() {
        val plain = AgentSubmission("plain", RuntimeKind.ClaudeCode, "界面")
        assertEquals(PlacementDemand(promptBytes = 6), WorkspaceTargets.demand(plain))
        val task = AgentTaskTarget("graph", "task", 1)
        assertTrue(WorkspaceTargets.demand(plain.copy(task = task, allowWrites = true)).structuredOutput)
        assertTrue(WorkspaceTargets.demand(plain.copy(task = task.copy(candidate = "candidate"))).structuredOutput)
        assertFalse(WorkspaceTargets.demand(plain.copy(task = task)).structuredOutput)
        assertFalse(WorkspaceTargets.demand(plain.copy(allowWrites = true)).structuredOutput)
        val session = ProviderSession(RuntimeKind.ClaudeCode, "cli-1")
        val resumed = WorkspaceTargets.demand(plain.copy(continues = session, allowWrites = true))
        assertEquals(session, resumed.resume)
        assertTrue(resumed.tools.allowWrites)
    }

    @Test fun onlyAnExplicitTargetIsStampedSoExistingThreadsKeepTheirSessions() {
        val spec = AgentSpec(AgentId("codex"), "Codex", RuntimeKind.Codex, "", attributes = mapOf("maxCycles" to "3"))
        assertSame(spec, WorkspaceTargets.stamp(spec, ExecutionTarget.Auto))
        val managed = WorkspaceTargets.stamp(spec, ExecutionTarget.Managed)
        assertEquals(mapOf("maxCycles" to "3", ExecutionTarget.Attribute to "Managed"), managed.attributes)
        assertEquals(ExecutionTarget.Managed, managed.executionTarget)
    }

    @Test fun waitingForThePersonMeansAnAttendedPlacementThatHasNoSessionYet() {
        val attended = attendedApp
        val run = AgentRunRecord(
            "run",
            "thread",
            RuntimeKind.ClaudeCode,
            "fingerprint",
            "Review",
            startedAt = 1,
            updatedAt = 1,
            target = ExecutionTarget.Desktop,
            placement = attended,
        )
        assertTrue(run.waitingForUser)
        assertEquals("Waiting for you · send it in the Fixture app", run.taskStatus())
        assertFalse(run.copy(placement = attended.copy(attended = false)).waitingForUser)
        assertFalse(run.copy(session = ProviderSession(RuntimeKind.ClaudeCode, "cli-1")).waitingForUser)
        val turn = AgentParticipantRun(RuntimeKind.ClaudeCode, activeTurn = "turn")
        assertFalse(run.copy(participants = mapOf("claude" to turn)).waitingForUser)
        assertFalse(run.copy(status = AgentRunStatus.Completed).waitingForUser)
        assertEquals("Working", run.copy(placement = null).taskStatus())
    }

    @Test fun anAttendedDesktopRunWaitsForThePersonAndAnAutomaticRunNeverDoes() {
        val runtime = AppRuntime(RuntimeKind.Codex)
        fixture(mapOf(RuntimeKind.Codex to runtime)) { workspace, _ ->
            val auto = workspace.submit(AgentSubmission("auto", RuntimeKind.Codex, "Review the pane"))
            assertEquals(ExecutionTarget.Auto, auto.target)
            val managed = ExecutionPlacement(ExecutionTarget.Auto, PlacementSurface.Managed, "Fixture harness")
            assertEquals(managed, auto.placement)
            assertFalse(auto.waitingForUser)
            val automatic = withTimeout(10_000) { runtime.requests.receive() }
            assertNull(automatic.agent.attributes[ExecutionTarget.Attribute])
            assertEquals(AgentRunStatus.Completed, workspace.settled(auto.id).status)

            val ask = AgentSubmission("desktop", RuntimeKind.Codex, "Review the pane", target = ExecutionTarget.Desktop)
            val desktop = workspace.submit(ask)
            assertEquals(attendedApp, desktop.placement)
            assertTrue(desktop.waitingForUser)
            assertEquals("Waiting for you · send it in the Fixture app", desktop.taskStatus())
            val placed = withTimeout(10_000) { runtime.requests.receive() }
            assertEquals(ExecutionTarget.Desktop, placed.agent.executionTarget)
            assertTrue(workspace.get(desktop.id).waitingForUser)
            runtime.sent.complete(Unit)
            val finished = workspace.settled(desktop.id)
            assertEquals(AgentRunStatus.Completed, finished.status)
            assertFalse(finished.waitingForUser)
        }
    }

    @Test fun preflightReportsTheDecisionThatAdmissionEnforces() {
        val runtime = AppRuntime(RuntimeKind.Codex, installed = false)
        fixture(mapOf(RuntimeKind.Codex to runtime)) { workspace, root ->
            val desktop = AgentSubmission("desktop", RuntimeKind.Codex, "Review", target = ExecutionTarget.Desktop)
            val preflight = workspace.preflight(desktop)
            assertFalse(preflight.admitted)
            assertNull(preflight.placement)
            val target = assertNotNull(preflight.refusal)
            assertEquals("target", target.capability)
            assertEquals(ManagedAlternatives, target.alternatives)
            assertEquals(target.detail, refusal(workspace, desktop))
            assertTrue(workspace.list().isEmpty(), "A refused target admits nothing")

            val managed = workspace.preflight(desktop.copy(target = ExecutionTarget.Managed))
            assertTrue(managed.admitted)
            val order = listOf(
                "provider", "folder", "collaboration", "transport", "target", "effort", "entitlement", "quota",
            )
            assertEquals(order, managed.checks.map { it.capability })
            val harness = ExecutionPlacement(ExecutionTarget.Managed, PlacementSurface.Managed, "Fixture harness")
            assertEquals(harness, managed.placement)

            val auto = desktop.copy(target = ExecutionTarget.Auto)
            val outside = auto.copy(folder = root.parentFile.path)
            val folder = assertNotNull(workspace.preflight(outside).refusal)
            assertEquals("folder", folder.capability)
            assertEquals(folder.detail, refusal(workspace, outside))

            val interactive = auto.copy(transport = AgentTransport.Interactive)
            val transport = assertNotNull(workspace.preflight(interactive).refusal)
            val unconfigured = "Interactive transport is not configured for this provider; use Automatic or Batch"
            assertEquals(unconfigured, transport.detail)
            assertEquals(transport.detail, refusal(workspace, interactive))

            val partner = AgentPartner(RuntimeKind.Codex)
            val compare = auto.copy(collaboration = AgentCollaboration.Compare, partner = partner)
            val collaboration = assertNotNull(workspace.preflight(compare).refusal)
            assertEquals("collaboration", collaboration.capability)
            assertEquals(collaboration.detail, refusal(workspace, compare))

            val missing = workspace.preflight(desktop.copy(provider = RuntimeKind.Gemini))
            assertEquals(listOf(PreflightCheck.of("provider", "Provider is not configured")), missing.checks)

            val codex = assertNotNull(workspace.info().targets(RuntimeKind.Codex))
            assertEquals(setOf(ExecutionTarget.Auto, ExecutionTarget.Managed), codex.placements.keys)
            assertEquals(target.detail, codex.refusals[ExecutionTarget.Desktop])
        }
    }

    @Test fun aProviderUsageLimitReachesTheCapacityBookAndWarnsTheNextPreflight() {
        val reset = System.currentTimeMillis() + 3_600_000
        val calls = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
        val read: suspend (String, JsonObject) -> JsonElement = { name, arguments ->
            calls.send(name to arguments)
            JsonNull
        }
        fixture(mapOf(RuntimeKind.ClaudeCode to LimitedRuntime(reset)), read) { workspace, _ ->
            val ask = AgentSubmission("ask", RuntimeKind.ClaudeCode, "Review")
            val before = workspace.preflight(ask).checks.single { it.capability == "quota" }
            assertEquals(PreflightVerdict.Pass, before.verdict)
            val run = workspace.submit(AgentSubmission("limited", RuntimeKind.ClaudeCode, "Review"))
            assertEquals(AgentRunStatus.Limited, workspace.settled(run.id).status)
            val call = withTimeout(10_000) {
                var next = calls.receive()
                while (next.first != QuotaStops.Tool) next = calls.receive()
                next.second
            }
            assertEquals(QuotaStops.Operation, call.getValue("operation").jsonPrimitive.content)
            val arguments = call.getValue("arguments").jsonObject
            assertEquals("claude", arguments.getValue("vendor").jsonPrimitive.content)
            val stop = mapOf("code" to JsonPrimitive("usage_limit_reached"), "resetsAtMillis" to JsonPrimitive(reset))
            assertEquals(JsonObject(stop), arguments["stop"])
            val after = workspace.preflight(ask)
            val quota = after.checks.single { it.capability == "quota" }
            assertEquals(PreflightVerdict.Warn, quota.verdict)
            assertEquals("Provider reported usage_limit_reached; resets at $reset", quota.detail)
            assertTrue(after.admitted, "A usage limit warns; admission still queues the turn")
        }
    }

    @Test fun aStopWhoseResetHasPassedIsNoLongerLive() {
        val limit = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded", 1_000)
        assertSame(limit, QuotaStops.live(limit, 999))
        assertNull(QuotaStops.live(limit, 1_000))
        val open = AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded")
        assertSame(open, QuotaStops.live(open, Long.MAX_VALUE))
        val kinds = listOf(RuntimeKind.Codex, RuntimeKind.ClaudeCode, RuntimeKind.Gemini, RuntimeKind.Gateway)
        val vendors = kinds.map { QuotaStops.vendor(AgentUsageLimit(it, "stop").provider) }
        assertEquals(listOf("codex", "claude", "gemini", "gateway"), vendors)
        val arguments = QuotaStops.call(open, 42).getValue("arguments").jsonObject
        assertNull(arguments.getValue("stop").jsonObject["resetsAtMillis"])
        assertEquals(42L, arguments.getValue("observedAtMillis").jsonPrimitive.content.toLong())
    }
}
