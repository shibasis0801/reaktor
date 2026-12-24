package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLinkResolution
import dev.shibasis.reaktor.conductor.workspace.plan.PlanResource
import dev.shibasis.reaktor.conductor.workspace.plan.PlanResources
import dev.shibasis.reaktor.conductor.workspace.plan.linkedPlan
import dev.shibasis.reaktor.conductor.workspace.plan.resolvePlanLink
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class PlanLinksTest {
    private fun actor(session: String) = BoardActor(BoardActorKind.Agent, "Fixture agent", session)
    private val planner = actor("claude:fixture-planner")
    private fun plan(thread: String, by: BoardActor = planner, at: Long = 1) =
        WorkPlan(thread, "Fixture plan", createdBy = by, createdAt = at, updatedAt = at)
    private fun claim(session: String, at: Long) = PlanItem("claim-$session", "Fixture claim", status = PlanStatus.Doing,
        changedAt = at, lease = PlanLease(actor(session), at, at + PlanLease.DurationMillis))

    @Test fun sevenNativeSessionsLinkThroughCreationChangesClaimsAndSeats() {
        val sessions = listOf("claude:fixture-planner", "claude:fixture-architect-a", "claude:fixture-architect-b") +
            (1..4).map { "codex:fixture-engineer-$it" }
        val team = plan(sessions.first()).copy(
            items = listOf(claim(sessions[2], 3), claim(sessions[3], 4), claim(sessions[4], 5)),
            seats = listOf(PlanSeat("seat", "fixture", listOf("work"), planner, 6, session = sessions[5])),
            changes = listOf(PlanChange(2, 2, actor(sessions[1]), listOf("Status changed")),
                PlanChange(3, 7, actor(sessions[6]), listOf("Item updated"))))
        sessions.forEach { assertSame(team, linkedPlan(it, listOf(team))) }
    }

    @Test fun anOpenClaimWinsOverASeatAndALaterWrite() {
        val session = "codex:fixture-agent"
        val held = plan("claude:held").copy(items = listOf(claim(session, 2)))
        val later = plan("claude:later", actor(session), 100).copy(
            seats = listOf(PlanSeat("seat", "fixture", emptyList(), planner, 100, session = session)))
        assertSame(held, linkedPlan(session, listOf(later, held)))
    }

    @Test fun newestClaimWinsAndClosedItemsDoNotLink() {
        val session = "codex:fixture-agent"
        val first = plan("claude:first").copy(items = listOf(claim(session, 2)))
        val latest = plan("claude:latest").copy(items = listOf(claim(session, 3)))
        assertSame(latest, linkedPlan(session, listOf(first, latest)))
        assertNull(linkedPlan(session, listOf(latest.copy(items = latest.items.map { it.copy(status = PlanStatus.Done) }))))
    }

    @Test fun aRetiredSeatDoesNotLinkButAnActiveSeatWinsOverALaterWrite() {
        val session = "codex:fixture-agent"
        val seat = PlanSeat("seat", "fixture", emptyList(), planner, 2, session = session)
        val seated = plan("claude:seated").copy(seats = listOf(seat))
        assertNull(linkedPlan(session, listOf(seated.copy(seats = listOf(seat.copy(retired = PlanSeatRetirement(planner, 3, "Fixture retirement")))))))
        assertSame(seated, linkedPlan(session, listOf(plan("codex:written", actor(session), 100), seated)))
    }

    @Test fun planResourcesUseTheResourceServersExactSpelling() {
        assertEquals("plan://hangar%3Aabc", PlanResources.uri("hangar:abc"))
        assertEquals("plan://codex%3Asession-1.2_x/build-step", PlanResources.uri("codex:session-1.2_x", "build-step"))
        listOf("hangar:abc", "a b+c", "ü/ß:日本", "*.-_~!'()", "%41").forEach { value ->
            val formEncoded = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
            assertEquals(formEncoded, PlanResources.encode(value), value)
            assertEquals(value, PlanResources.decode(PlanResources.encode(value)))
        }
        assertFailsWith<IllegalArgumentException> { PlanResources.uri("other:abc") }
        assertFailsWith<IllegalArgumentException> { PlanResources.uri("hangar:abc", "Build") }
    }

    @Test fun onlyCanonicalPlanResourcesParse() {
        assertEquals(PlanResource("hangar:abc", "build"), PlanResources.parse("plan://hangar%3Aabc/build"))
        assertEquals(PlanResource("agy:conversation"), PlanResources.parse("plan://agy%3Aconversation"))
        listOf(
            "plan://hangar:abc",
            "plan://hangar%3aabc",
            "plan://hangar%3Aabc/build?offset=0&revision=1",
            "plan://hangar%3Aabc/build#anchor",
            "plan://hangar%3Aabc/a/b",
            "plan://hangar%3Aabc/",
            "plan://hangar%3Aabc/Build",
            "plan://evil%3Aabc",
            "plan://user@hangar%3Aabc",
            "plan://hangar%3Aab%zz",
            "plan://hangar%3Aabc%",
            "plan://hängar%3Aabc",
            "https://hangar%3Aabc",
            "plan://" + "hangar%3A" + "a".repeat(600),
        ).forEach { assertNull(PlanResources.parse(it), it) }
    }

    @Test fun creationAndLatestChangeCountAsWritesAndAnUninvolvedSessionHasNoPlan() {
        val session = "codex:fixture-own"
        val own = plan(session, actor(session), 10)
        assertSame(own, linkedPlan(session, listOf(plan("claude:other"), own)))
        val changed = plan("claude:changed").copy(changes = listOf(PlanChange(2, 20, actor(session), listOf("Item updated"))))
        assertSame(changed, linkedPlan(session, listOf(own, changed)))
        assertNull(linkedPlan("claude:fixture-loose", listOf(own, changed)))
    }

    @Test fun threadOwnedPlansLinkConsistentlyAcrossClaudeCodexAndAntigravityWithoutActorSession() {
        val cli = BoardActor(BoardActorKind.Agent, "cli", session = null)
        val threads = listOf("claude:fixture-cli", "codex:fixture-cli", "agy:fixture-cli")
        val all = threads.mapIndexed { index, thread -> plan(thread, by = cli, at = index + 1L) }
        threads.forEachIndexed { index, thread ->
            assertSame(all[index], linkedPlan(thread, all))
        }
        assertNull(linkedPlan("agy:fixture-loose", all))
        val claimedElsewhere = plan("claude:team").copy(items = listOf(claim("agy:fixture-cli", 99)))
        assertSame(claimedElsewhere, linkedPlan("agy:fixture-cli", all + claimedElsewhere))
        val laterWriteElsewhere = plan("claude:other").copy(changes = listOf(PlanChange(2, 20, actor("agy:fixture-cli"), listOf("Updated"))))
        assertSame(laterWriteElsewhere, linkedPlan("agy:fixture-cli", all + laterWriteElsewhere))
        val ownUpdatedLater = all.last().copy(updatedAt = 30)
        assertSame(ownUpdatedLater, linkedPlan("agy:fixture-cli", all.dropLast(1) + ownUpdatedLater + laterWriteElsewhere))
    }

    @Test fun resolvePlanLinkFlagsAmbiguousActiveSeatsAndTiedClaims() {
        val session = "codex:fixture-multi"
        val first = plan("claude:plan-a", at = 10).copy(
            seats = listOf(PlanSeat("seat-a", "fixture", emptyList(), planner, 10, session = session)),
        )
        val second = plan("claude:plan-b", at = 20).copy(
            seats = listOf(PlanSeat("seat-b", "fixture", emptyList(), planner, 20, session = session)),
        )
        val plans = mapOf(first.thread to first, second.thread to second)
        val ambiguous = assertIs<PlanLinkResolution.Ambiguous>(resolvePlanLink(listOf(session), emptyList(), plans))
        assertEquals(listOf("claude:plan-b", "claude:plan-a"), ambiguous.candidates.map { it.thread })
        val resolved = assertIs<PlanLinkResolution.Resolved>(resolvePlanLink(listOf(first.thread), emptyList(), plans))
        assertSame(first, resolved.plan)
        assertIs<PlanLinkResolution.Unlinked>(resolvePlanLink(listOf("claude:nobody"), emptyList(), plans))
    }
}
