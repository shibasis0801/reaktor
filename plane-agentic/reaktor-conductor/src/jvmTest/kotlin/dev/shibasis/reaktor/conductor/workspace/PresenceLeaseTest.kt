@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchRequest
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PresenceLeaseTest {
    private val duration = PlanLease.DurationMillis
    private val owner = BoardActor(BoardActorKind.Person, "Owner")
    private val worker = agent("codex:worker")

    @Test fun aQuietConnectedSessionRenewsAtMostOncePerHalfLeaseForTwoHours() = fixture { workspace, clock ->
        val thread = claim(workspace, worker)
        val initial = workspace.workGraph.snapshot().revision
        var last = clock.get()
        var frames = 0L
        repeat(240) {
            val now = clock.addAndGet(30_000)
            workspace.renewPlanPresence(worker, connected = true, keepalive = true)
            if (now - last > duration / 2) {
                last = now
                frames++
            }
            assertEquals(initial + frames, workspace.workGraph.snapshot().revision, "Tick ${it + 1}")
        }
        val held = workspace.plans.read(thread).plan.item("work")!!
        assertEquals(21L, frames)
        assertEquals(PlanStatus.Doing, held.status)
        assertEquals(last + duration, held.lease?.expiresAt)
    }

    @Test fun aDisconnectLapsesAtTheRecordedDeadlineAndKeepsTheObligation() = fixture { workspace, clock ->
        val thread = claim(workspace, worker)
        val before = workspace.workGraph.readPlans().items.getValue(thread to "work").commitment
        clock.addAndGet(duration / 2 + 1)
        workspace.renewPlanPresence(worker, connected = true, keepalive = true)
        val deadline = clock.get() + duration
        assertEquals(deadline, workspace.plans.watch(PlanWatchRequest()).nextDue)
        clock.set(deadline - 1)
        val held = workspace.workGraph.snapshot()
        workspace.renewPlanPresence(worker, connected = false, keepalive = true)
        assertSame(held, workspace.workGraph.snapshot())
        assertEquals(PlanStatus.Doing, workspace.plans.read(thread).plan.item("work")?.status)
        clock.set(deadline)
        val expired = workspace.plans.read(thread).plan.item("work")!!
        assertEquals(PlanStatus.Todo, expired.status)
        assertNull(expired.lease)
        assertEquals(deadline, expired.workLogs.single().endedAt)
        val after = workspace.workGraph.readPlans()
        assertEquals(before, after.items.getValue(thread to "work").commitment)
        val obligation = after.snapshot[before] as Commits
        assertEquals(State.PROPOSED, obligation.state)
        assertNull(obligation.debtor)
    }

    @Test fun aSessionWithNoClaimOrAFreshClaimDoesNotWaitForTheWriter() = fixture { workspace, clock ->
        claim(workspace, worker)
        clock.addAndGet(duration / 2)
        val graph = workspace.workGraph
        val before = graph.snapshot()
        val locked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val writer = async(Dispatchers.IO) {
            graph.edit {
                locked.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            withTimeout(5_000) { locked.await() }
            val returned = withTimeoutOrNull(1_000) {
                workspace.renewPlanPresence(worker, connected = true, keepalive = true)
                workspace.renewPlanPresence(agent("codex:other"), connected = true, keepalive = true)
                true
            }
            assertEquals(true, returned)
            assertSame(before, graph.snapshot())
        } finally {
            release.countDown()
            writer.await()
        }
    }

    @Test fun onlyTheAuthenticatedHolderCanRenewAndExplicitActivityCanRenewEarly() = fixture { workspace, clock ->
        val thread = claim(workspace, worker)
        val graph = workspace.workGraph
        clock.incrementAndGet()
        val at = graph.snapshot()
        workspace.renewPlanPresence(worker.copy(principal = null), connected = true, keepalive = false)
        workspace.renewPlanPresence(worker.copy(principal = "codex:other"), connected = true, keepalive = false)
        workspace.renewPlanPresence(agent("codex:other"), connected = true, keepalive = false)
        assertSame(at, graph.snapshot())
        workspace.renewPlanPresence(worker, connected = true, keepalive = false)
        assertEquals(at.revision + 1, graph.snapshot().revision)
        assertEquals(clock.get() + duration, workspace.plans.read(thread).plan.item("work")?.lease?.expiresAt)
    }

    @Test fun aDoorlessManagedRunRenewsOnItsOwnRecordEventsWhileRunning() {
        val ticks = Channel<Unit>()
        val started = CompletableDeferred<Unit>()
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Codex
            override fun run(request: AgentRequest) = flow {
                val session = ProviderSession(kind, "managed-test")
                emit(AgentEvent.Started(request.agent.id, session))
                started.complete(Unit)
                for (tick in ticks) emit(AgentEvent.Delta(request.agent.id, "working"))
                emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "done", true, session = session)))
            }
        }
        fixture(mapOf(runtime.kind to runtime)) { workspace, clock ->
            val run = workspace.submit(AgentSubmission("managed-lease", runtime.kind, "Work with no door"))
            withTimeout(5_000) { started.await() }
            val thread = claim(workspace, agent(BoardRefs.Hangar + run.id))
            val initial = workspace.workGraph.snapshot().revision
            repeat(24) { index ->
                val now = clock.addAndGet(duration / 2 + 1)
                withTimeout(5_000) { ticks.send(Unit) }
                val renewed = withTimeoutOrNull(5_000) {
                    workspace.workGraph.changes.first { it.revision > initial + index }
                }
                assertNotNull(renewed)
                assertEquals(AgentRunStatus.Running, workspace.get(run.id).status)
                assertEquals(now + duration, workspace.plans.watch(PlanWatchRequest()).nextDue)
            }
            ticks.close()
            assertEquals(AgentRunStatus.Completed, withTimeout(5_000) { workspace.settled(run.id) }.status)
            val deadline = workspace.plans.watch(PlanWatchRequest()).nextDue!!
            clock.set(deadline)
            assertEquals(PlanStatus.Todo, workspace.plans.read(thread).plan.item("work")?.status)
        }
    }

    private fun claim(workspace: AgentWorkspace, by: BoardActor): String {
        val thread = requireNotNull(by.session)
        workspace.plans.write(thread, PlanPatch(ops = listOf(PlanOp.Add("Work", key = "work")), title = "Work"), owner)
        val result = workspace.plans.write(thread, PlanPatch(ops = listOf(PlanOp.Status("work", PlanStatus.Doing))), by)
        assertTrue(result.refused.isEmpty())
        assertNotNull(result.plan.item("work")?.lease)
        return thread
    }

    private fun agent(session: String) = BoardActor(BoardActorKind.Agent, "Worker", session, principal = session)

    private fun fixture(runtimes: Map<RuntimeKind, AgentRuntime> = emptyMap(),
        test: suspend kotlinx.coroutines.CoroutineScope.(AgentWorkspace, AtomicLong) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("presence-lease")
        val clock = AtomicLong(1_000)
        try {
            AgentWorkspace(root.toFile(), root.resolve("state"), runtimes, discover = { ProviderCapability(it) },
                planClock = clock::get, planInbox = root.resolve("inbox")).use {
                test(it, clock)
            }
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
