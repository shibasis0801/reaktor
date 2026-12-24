package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.EffortRecord
import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanIdentity
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanIdentityTest {
    private val owner = BoardActor(BoardActorKind.Person, "owner")
    private fun run(id: String, thread: String = "conversation", provider: RuntimeKind = RuntimeKind.Codex) =
        AgentRunRecord(id, thread, provider, "request", "Work", startedAt = 1, updatedAt = 1,
            session = ProviderSession(provider, "native-$id"))

    @Test fun twoRunsAndTheirNativeSessionsHaveOneIdentity() {
        val first = run("first")
        val second = run("second")
        val actors = listOf(
            PlanIdentity.actor(BoardActor(BoardActorKind.Agent, "spawned", "hangar:first"), first),
            PlanIdentity.actor(BoardActor(BoardActorKind.Agent, "spawned", "hangar:second"), second),
            PlanIdentity.actor(BoardActor(BoardActorKind.Agent, "Codex", "codex:native-first"), first),
        )
        assertEquals(setOf("agent:codex:conversation"), actors.map { it.agent }.toSet())
        assertEquals("hangar:first", actors.first().session)
        assertTrue(actors.first().same(actors.last()))
        assertFalse(actors.first().same(PlanIdentity.actor(actors.last(), run("other", "other"))))
        assertFalse(actors.first().same(PlanIdentity.actor(actors.last(), run("claude", provider = RuntimeKind.ClaudeCode))))
    }

    @Test fun managedRunsReadAsTheirRuntimeEffortAndProfile() {
        val run = run("managed", provider = RuntimeKind.Gemini)
        val request = AgentSubmission("plan:0123456789abcdef:s2", RuntimeKind.Gemini, "Work",
            resolvedSeat = ResolvedTaskSeat(TaskSeat(profile = "gemini", effort = "high"), name = "Argon"))
        val actor = BoardActor(BoardActorKind.Agent, "spawned", "hangar:managed")
        assertEquals("(gemini, high, argon)", PlanIdentity.actor(actor, run, request).name)
        assertEquals("(gemini, high, argon)", PlanIdentity.actor(actor.copy(session = "agy:native-managed"), run, request).name)
        assertEquals("(gemini, argon)", PlanIdentity.actor(actor, run, request.copy(resolvedSeat = ResolvedTaskSeat(TaskSeat(profile = "gemini"), name = "Argon"))).name)
        assertEquals("(gemini, xhigh)", PlanIdentity.actor(actor, run.copy(effort = EffortRecord(resolved = NativeEffort("xhigh")))).name)
        assertEquals("(gemini)", PlanIdentity.actor(actor, run).name)
        assertEquals("spawned", PlanIdentity.actor(actor, request = request).name)
    }

    @Test fun unknownRunCannotSupplyItsOwnIdentity() {
        val forged = BoardActor(BoardActorKind.Agent, "spawned", "hangar:unknown", "agent:codex:conversation")
        assertNull(PlanIdentity.actor(forged).agent)
        assertEquals("agent:agy:native", PlanIdentity.actor(forged.copy(session = "agy:native")).agent)
        assertNull(PlanIdentity.actor(owner.copy(agent = "agent:codex:conversation")).agent)
    }

    @Test fun aCouncilParticipantKeepsItsOwnProvider() {
        val council = run("council").copy(participants = mapOf("critic" to AgentParticipantRun(
            RuntimeKind.ClaudeCode, session = ProviderSession(RuntimeKind.ClaudeCode, "critic-session"))))
        val actor = PlanIdentity.actor(BoardActor(BoardActorKind.Agent, "critic", "claude:critic-session"), council)
        assertEquals("agent:claude:conversation", actor.agent)
    }

    @Test fun aResumedAgentRetainsItsClaimAndSeatAfterStoreRestart() {
        val directory = Files.createTempDirectory("plan-identity")
        try {
            val runs = listOf(run("first"), run("second"), run("stranger", "elsewhere"))
            val identify: (BoardActor) -> BoardActor = { actor ->
                PlanIdentity.actor(actor, runs.firstOrNull { actor.session == "hangar:${it.id}" })
            }
            val first = BoardActor(BoardActorKind.Agent, "spawned", "hangar:first")
            val second = first.copy(session = "hangar:second")
            val store = WorkspacePlans(directory, identity = identify, shortForm = { PlanIdentity.bare(it) })
            store.write("hangar:launch", PlanPatch(title = "Launch", ops = listOf(PlanOp.Add("Tree", key = "tree"))), owner)
            store.attach("hangar:launch") { PlanSeat("s1", "implementer", listOf("tree"), owner, 1) }
            assertTrue(store.write("hangar:launch", PlanPatch(seat = "s1", ops = listOf(PlanOp.Status("tree", PlanStatus.Doing))), first).refused.isEmpty())
            val restarted = WorkspacePlans(directory, identity = identify, shortForm = { PlanIdentity.bare(it) })
            assertFailsWith<IllegalArgumentException> {
                restarted.write("hangar:launch", PlanPatch(seat = "s1", ops = listOf(PlanOp.Status("tree", PlanStatus.Done))), first.copy(session = "hangar:stranger"))
            }
            val finished = restarted.write("hangar:launch", PlanPatch(seat = "s1", ops = listOf(PlanOp.Status("tree", PlanStatus.Done))), second)
            assertTrue(finished.refused.isEmpty())
            assertEquals(PlanStatus.Doing, finished.plan.item("tree")?.status)
            assertEquals("agent:codex:conversation", finished.plan.seat("s1")?.agent)
            val accepted = restarted.write("hangar:launch", PlanPatch(ops = listOf(PlanOp.Status("tree", PlanStatus.Done))), owner)
            assertTrue(accepted.refused.isEmpty())
            assertEquals(PlanStatus.Done, accepted.plan.item("tree")?.status)
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
