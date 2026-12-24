package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.db.WatchCursor
import dev.shibasis.reaktor.hitl.api.CancelChallenge
import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.DeferChallenge
import dev.shibasis.reaktor.hitl.api.ListChallenges
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.service.ChallengeServer
import dev.shibasis.reaktor.hitl.service.Operator
import dev.shibasis.reaktor.hitl.service.PushDispatch
import dev.shibasis.reaktor.hitl.store.DueEntry
import dev.shibasis.reaktor.service.contract.Rejected
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChallengeLiveTest {
    private val pushes = mutableListOf<Challenge>()
    private val second = Operator("second", "Second", "reviewer")

    private fun fixture() = ChallengeFixture(push = PushDispatch { pushes += it })

    private suspend fun ChallengeFixture.openFrom(
        producer: String,
        kind: ChallengeKind,
        ttlMillis: Long = HOUR,
        key: String = "",
    ): Challenge {
        actor = requester
        val source = ChallengeSource(producer, "source-1", "digest-a")
        return client.open(OpenChallenge(kind, "Work item", ttlMillis = ttlMillis, source = source, commandKey = key))
    }

    private suspend fun assertProblem(problem: Problem, status: Int, block: suspend () -> Unit) {
        val rejection = assertFailsWith<Rejected> { block() }
        assertEquals(status, rejection.status)
        assertEquals(problem, rejection.problemAs<Problem>())
    }

    @Test
    fun theDueIndexHoldsOpenChallengesAndATickReadsOnlyTheDueRange() = runTest {
        val fixture = fixture()
        val first = fixture.open()
        val kept = fixture.open()
        assertEquals(
            setOf(DueEntry(first.id, first.expiresAtMillis), DueEntry(kept.id, kept.expiresAtMillis)),
            fixture.store.due.all().toSet(),
        )
        fixture.actor = fixture.reviewer
        fixture.client.resolve(ResolveChallenge(first.id, expectedRevision = first.revision))
        assertEquals(listOf(DueEntry(kept.id, kept.expiresAtMillis)), fixture.store.due.all())
        assertTrue(fixture.store.due.due(kept.expiresAtMillis - 1).isEmpty())

        assertTrue(fixture.server.expireDue(kept.expiresAtMillis - 1).isEmpty())
        assertEquals(ChallengePhase.Expired, fixture.server.expireDue(kept.expiresAtMillis).single().phase)
        assertTrue(fixture.store.due.all().isEmpty())
        assertEquals(listOf(ChallengePhase.Resolved, ChallengePhase.Expired), fixture.settlements.map { it.phase })
    }

    @Test
    fun aClaimLeaseReservesTheChallengeRenewsAndLapsesBackToTheQueue() = runTest {
        val fixture = fixture()
        val opened = fixture.openFrom("agent.tool-call", ChallengeKind.Approval)
        fixture.actor = fixture.reviewer
        val claimed = fixture.client.claim(ClaimChallenge(opened.id, opened.revision))
        assertEquals(fixture.reviewer.principal, claimed.claimedPrincipal)
        assertEquals(LEASE, claimed.leaseUntilMillis)
        assertEquals(listOf(DueEntry(opened.id, LEASE)), fixture.store.due.all())

        fixture.actor = second
        assertProblem(Problem.Forbidden("claimed"), 403) { fixture.client.claim(ClaimChallenge(opened.id)) }
        assertProblem(Problem.Forbidden("claimed"), 403) { fixture.client.resolve(ResolveChallenge(opened.id)) }

        fixture.actor = fixture.reviewer
        fixture.now = LEASE / 2
        val renewed = fixture.client.claim(ClaimChallenge(opened.id, claimed.revision))
        assertEquals(ChallengePhase.Claimed, renewed.phase)
        assertEquals(LEASE / 2 + LEASE, renewed.leaseUntilMillis)

        fixture.now = LEASE / 2 + LEASE
        val pushed = pushes.size
        assertTrue(fixture.server.expireDue().isEmpty())
        val released = assertNotNull(fixture.store.find(opened.id))
        assertEquals(ChallengePhase.Notified, released.phase)
        assertNull(released.claimedPrincipal)
        assertEquals(listOf(released), pushes.drop(pushed))

        fixture.actor = second
        val taken = fixture.client.claim(ClaimChallenge(opened.id, released.revision))
        assertEquals(second.principal, taken.claimedPrincipal)
        fixture.actor = fixture.requester
        val withdrawn = fixture.client.cancel(CancelChallenge(opened.id, expectedRevision = taken.revision))
        assertEquals(ChallengePhase.Cancelled, withdrawn.phase)
        assertEquals(listOf(ChallengePhase.Cancelled), fixture.settlements.map { it.phase })
        assertTrue(fixture.store.due.all().isEmpty())
    }

    @Test
    fun aDeferralReleasesTheClaimHidesTheChallengeAndSurfacesItWhenItEnds() = runTest {
        val fixture = fixture()
        val opened = fixture.openFrom("work.review", ChallengeKind.Review, ttlMillis = 2 * HOUR)
        fixture.actor = fixture.reviewer
        val claimed = fixture.client.claim(ClaimChallenge(opened.id, opened.revision))
        assertProblem(Problem.InvalidInput("untilMillis"), 400) {
            fixture.client.defer(DeferChallenge(opened.id, untilMillis = HOUR + 1))
        }
        val deferred = fixture.client.defer(DeferChallenge(opened.id, HOUR / 2, claimed.revision))
        assertEquals(ChallengePhase.Notified, deferred.phase)
        assertNull(deferred.claimedPrincipal)
        assertEquals(1, deferred.deferrals)
        assertTrue(fixture.client.list(ListChallenges(includeDeferred = false)).challenges.isEmpty())
        assertEquals(listOf(deferred), fixture.client.list(ListChallenges()).challenges)

        fixture.now = HOUR / 2
        val pushed = pushes.size
        assertTrue(fixture.server.expireDue().isEmpty())
        val surfaced = fixture.client.list(ListChallenges(includeDeferred = false)).challenges.single()
        assertNull(surfaced.deferredUntilMillis)
        assertEquals(listOf(surfaced), pushes.drop(pushed))

        val waiting = fixture.openFrom("mcp.elicitation", ChallengeKind.Decision)
        fixture.actor = fixture.reviewer
        assertProblem(Problem.IllegalMove(ChallengePhase.Notified, "defer"), 409) {
            fixture.client.defer(DeferChallenge(waiting.id, untilMillis = fixture.now + 1))
        }
    }

    @Test
    fun keyedCommandsReplayIntoTheirFirstResultAndRefuseAnotherMove() = runTest {
        val fixture = fixture()
        val opened = fixture.openFrom("kernel.door", ChallengeKind.Approval, key = "open-1")
        assertEquals(opened, fixture.openFrom("kernel.door", ChallengeKind.Approval, key = "open-1"))
        assertEquals(1, pushes.size)
        assertProblem(Problem.InvalidInput("commandKey"), 409) {
            fixture.openFrom("kernel.plan-write", ChallengeKind.Review, key = "open-1")
        }
        fixture.actor = second
        val other = fixture.client.open(OpenChallenge(ChallengeKind.Decision, "Other", commandKey = "open-1"))
        assertNotEquals(opened.id, other.id)
        assertProblem(Problem.InvalidInput("commandKey"), 400) {
            fixture.client.open(OpenChallenge(ChallengeKind.Decision, "Other", commandKey = "has space"))
        }

        fixture.actor = fixture.reviewer
        val resolved = fixture.client.resolve(ResolveChallenge(opened.id, commandKey = "settle-1"))
        assertEquals(resolved, fixture.client.resolve(ResolveChallenge(opened.id, commandKey = "settle-1")))
        assertEquals("settle-1", resolved.commands.single().key)
        assertProblem(Problem.InvalidInput("commandKey"), 409) {
            fixture.client.decline(CancelChallenge(opened.id, commandKey = "settle-1"))
        }
        assertEquals(1, fixture.settlements.count { it.challengeId == opened.id })
    }

    @Test
    fun aWatcherResumesFromItsCursorWithoutARedundantSnapshot() = runTest {
        val fixture = fixture()
        fixture.open()
        val first = fixture.server.watchFrom().first()
        assertEquals(1, first.feed.challenges.size)

        val resumed = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.server.watchFrom(resumeAfter = first.cursor).first()
        }
        fixture.open()
        val next = resumed.await()
        assertEquals(2, next.feed.challenges.size)
        assertNotEquals(first.cursor, next.cursor)

        val foreign = fixture.server.watchFrom(resumeAfter = WatchCursor("another-host", 0)).first()
        assertEquals(2, foreign.feed.challenges.size)
    }

    @Test
    fun aRestartedHostIndexesWhatItNeverIndexedAndExpiresIt() = runTest {
        val fixture = fixture()
        val legacy = Challenge(
            id = "legacy",
            kind = ChallengeKind.Approval,
            title = "Work item",
            requesterId = "requester",
            requesterName = "Requester",
            createdAtMillis = 0,
            expiresAtMillis = 30_000,
        )
        fixture.store.save(legacy)
        val restarted = ChallengeServer(fixture.store, gate = { fixture.actor }, clock = { fixture.now })
        assertEquals(1, restarted.reconcile(0).indexed)
        assertEquals(0, restarted.reconcile(0).indexed)
        assertEquals(listOf(DueEntry(legacy.id, legacy.expiresAtMillis)), fixture.store.due.all())
        assertEquals(ChallengePhase.Expired, restarted.expireDue(legacy.expiresAtMillis).single().phase)
        assertTrue(fixture.store.due.all().isEmpty())
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val LEASE = 120_000L
    }
}
