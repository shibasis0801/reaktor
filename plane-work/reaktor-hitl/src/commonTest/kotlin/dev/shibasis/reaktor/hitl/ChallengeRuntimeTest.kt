package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.hitl.api.CancelChallenge
import dev.shibasis.reaktor.hitl.api.ChallengeService
import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.ListChallenges
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeAudience
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.service.ChallengeServer
import dev.shibasis.reaktor.hitl.service.Operator
import dev.shibasis.reaktor.hitl.service.PushDispatch
import dev.shibasis.reaktor.hitl.service.WorkflowSignalSink
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.hitl.store.RevisionConflict
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ChallengeRuntimeTest {
    @Test
    fun settlementRequiresAHumanAudienceMemberIndependentOfTheRequester() = runTest {
        val fixture = ChallengeFixture()
        for (kind in listOf(ChallengeKind.Approval, ChallengeKind.Review)) {
            fixture.actor = fixture.requester
            val opened = fixture.open(kind, audience = fixture.reviewerAudience)
            val request = ResolveChallenge(opened.id, expectedRevision = opened.revision)
            fixture.assertForbidden(request, "self-approval")
            fixture.actor = fixture.reviewer.copy(role = "different-role")
            fixture.assertForbidden(request, "audience")
            fixture.actor = Operator("outsider", "Outsider", "reviewer")
            fixture.assertForbidden(request, "audience")
            fixture.actor = Operator(PrincipalRef("reviewer", PrincipalKind.AGENT), "Agent", "reviewer")
            fixture.assertForbidden(request, "human-principal")
            fixture.actor = fixture.reviewer.copy(canResolve = false)
            fixture.assertForbidden(request, "reviewer")
            fixture.actor = fixture.reviewer
            assertEquals(fixture.reviewer.principal, fixture.client.resolve(request).resolvedPrincipal)
        }
        assertEquals(2, fixture.settlements.size)
    }

    @Test
    fun staleRevisionsAreRejectedAndCompetingResolutionsWakeOnlyOnce() = runTest {
        val fixture = ChallengeFixture()
        val opened = fixture.open()
        fixture.actor = fixture.reviewer
        val claimed = fixture.client.claim(ClaimChallenge(opened.id, expectedRevision = opened.revision))
        val stale = assertFailsWith<Rejected> {
            fixture.client.resolve(ResolveChallenge(opened.id, expectedRevision = opened.revision))
        }
        assertEquals(Problem.RevisionConflict(opened.id, opened.revision, claimed.revision), stale.problemAs<Problem>())

        val request = ResolveChallenge(claimed.id, expectedRevision = claimed.revision)
        val attempts = List(2) { async { fixture.client.resolve(request) } }.awaitAll()
        val winner = attempts.first()
        assertEquals(listOf(winner, winner), attempts)
        assertEquals(claimed.revision + 1, winner.revision)
        assertEquals(listOf(SettlementReceipt.of(winner)), fixture.settlements)
        fixture.actor = Operator("second", "Second", "reviewer")
        val competing = assertFailsWith<Rejected> { fixture.client.resolve(request) }
        val expectedConflict = Problem.RevisionConflict(claimed.id, claimed.revision, winner.revision)
        assertEquals(expectedConflict, competing.problemAs<Problem>())
    }

    @Test
    fun twoStoreWritersCannotCommitFromTheSameSnapshot() = runTest {
        val fixture = ChallengeFixture()
        val current = fixture.open()
        val stores = listOf(fixture.store, ChallengeStore(fixture.database))
        val prospective = listOf(ChallengePhase.Resolved, ChallengePhase.Declined)
        val outcomes = stores.zip(prospective).map { (store, phase) ->
            async {
                val next = current.copy(phase = phase, revision = current.revision + 1)
                runCatchingCancellable { store.compareAndSet(current, current.revision, next) }
            }
        }.awaitAll()
        val saved = outcomes.single { it.isSuccess }.getOrThrow()
        assertIs<RevisionConflict>(outcomes.single { it.isFailure }.exceptionOrNull())
        assertEquals(saved, fixture.store.find(current.id))
    }

    @Test
    fun listingAndALateResolutionLeaveExpiryToTheTimerAndWatchObservesIt() = runTest {
        val fixture = ChallengeFixture()
        val opened = fixture.open()
        val closedFeed = ListChallenges(includeClosed = true)
        val watched = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.server.watch(closedFeed).first { feed -> feed.challenges.single().phase == ChallengePhase.Expired }
        }
        fixture.now = opened.expiresAtMillis
        assertEquals(opened, fixture.client.list(closedFeed).challenges.single())
        fixture.actor = fixture.reviewer
        val late = assertFailsWith<Rejected> {
            fixture.client.resolve(ResolveChallenge(opened.id, expectedRevision = opened.revision))
        }
        assertEquals(Problem.Expired(opened.id), late.problemAs<Problem>())
        assertEquals(opened, fixture.store.find(opened.id))
        assertTrue(fixture.settlements.isEmpty())

        val expired = fixture.server.expireDue(fixture.now).single()
        assertEquals(expired, watched.await().challenges.single())
        assertEquals(listOf(SettlementReceipt.of(expired)), fixture.settlements)
        assertEquals(opened.revision + 1, expired.revision)
        assertTrue(fixture.server.expireDue(fixture.now).isEmpty())
        assertTrue(fixture.client.list(ListChallenges()).challenges.isEmpty())
    }

    @Test
    fun rebindingSupersedesOnlyTheSameSourceAndPreservesOtherRequestersOnPublicOpen() = runTest {
        val fixture = ChallengeFixture()
        val previous = ChallengeSource("workflows", "run-1", "binding-a")
        val changed = previous.copy(bindingDigest = "binding-b")
        val initial = fixture.open(source = previous)
        val unrelated = fixture.open(source = previous.copy(sourceId = "run-2"))
        assertTrue(fixture.server.supersedeBinding(previous).isEmpty())
        assertNotEquals(initial.id, unrelated.id)
        assertTrue(initial.id.matches(Regex("hitl-[0-9a-f-]{36}")))

        fixture.actor = Operator("other", "Other", "reviewer")
        fixture.open(source = changed)
        assertEquals(initial, fixture.store.find(initial.id))
        fixture.actor = fixture.requester
        val replacement = fixture.open(source = changed)
        val old = fixture.settlements.single()
        assertEquals(initial.id, old.challengeId)
        assertEquals(ChallengePhase.Superseded, old.phase)
        assertEquals(initial.revision + 1, old.revision)
        assertEquals(unrelated, fixture.store.find(unrelated.id))
        assertEquals(replacement, fixture.store.find(replacement.id))
        assertTrue(fixture.server.supersedeBinding(changed).isEmpty())
    }

    @Test
    fun aSupersededChallengeCannotBeResurrectedByALatePushReceipt() = runTest {
        val pushed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val previous = ChallengeSource("workflows", "run-1", "binding-a")
        val fixture = ChallengeFixture { challenge ->
            if (challenge.source == previous) {
                pushed.complete(Unit)
                release.await()
            }
        }
        val opened = async { fixture.open(source = previous) }
        pushed.await()
        fixture.open(source = previous.copy(bindingDigest = "binding-b"))
        release.complete(Unit)
        val superseded = opened.await()
        assertEquals(ChallengePhase.Superseded, superseded.phase)
        assertEquals(listOf(SettlementReceipt.of(superseded)), fixture.settlements)
    }

    @Test
    fun cancellationAndDeclineEachWakeTheirWorkflow() = runTest {
        val fixture = ChallengeFixture()
        val declined = fixture.open()
        val cancelled = fixture.open()
        fixture.client.cancel(CancelChallenge(cancelled.id, expectedRevision = cancelled.revision))
        fixture.actor = fixture.reviewer
        fixture.client.decline(CancelChallenge(declined.id, expectedRevision = declined.revision))
        assertEquals(listOf(ChallengePhase.Cancelled, ChallengePhase.Declined), fixture.settlements.map { it.phase })
    }

    @Test
    fun aFailedWakeDoesNotSkipOtherChallengesInAnExpiryBatch() = runTest {
        val attempts = mutableListOf<String>()
        val fixture = ChallengeFixture(
            signal = WorkflowSignalSink {
                attempts += it.challengeId
                if (attempts.size == 1) throw CancellationException("Wake timed out")
            },
        )
        val first = fixture.open()
        val second = fixture.open()
        fixture.now = first.expiresAtMillis

        assertFailsWith<CancellationException> { fixture.server.expireDue() }
        assertEquals(setOf(first.id, second.id), attempts.toSet())
        assertEquals(listOf(ChallengePhase.Expired, ChallengePhase.Expired), fixture.settlements.map { it.phase })
        assertTrue(fixture.server.expireDue().isEmpty())
        assertEquals(listOf(attempts.first()), attempts.drop(2))
        assertTrue(fixture.server.expireDue().isEmpty())
        assertEquals(3, attempts.size)
    }

    @Test
    fun legacyRowsAndRequestsDecodeAndKeepTheirOriginalDefaultFields() {
        val json = Json { encodeDefaults = true }
        val record = """
            {"id":"old","kind":"Approval","title":"Legacy","requesterId":"requester","requesterName":"Requester",
             "assigneeRole":"reviewer","createdAtMillis":0,"expiresAtMillis":30000}
        """.trimIndent()
        val challenge = json.decodeFromString<Challenge>(record)
        assertEquals(0L, challenge.revision)
        assertEquals(PrincipalRef("requester", PrincipalKind.USER), challenge.requester)
        assertEquals(ChallengeAudience("reviewer"), challenge.audience)
        val encoded = json.encodeToJsonElement(Challenge.serializer(), challenge).jsonObject
        assertTrue(setOf("requester", "audience", "source", "revision", "resolvedPrincipal").none(encoded::containsKey))
        val request = json.decodeFromString<ResolveChallenge>("""{"id":"old"}""")
        assertEquals(Challenge.UNSPECIFIED_REVISION, request.expectedRevision)
        val legacy = json.encodeToJsonElement(ResolveChallenge.serializer(), request).jsonObject
        assertFalse("expectedRevision" in legacy)
    }
}

internal class ChallengeFixture(
    signal: WorkflowSignalSink = WorkflowSignalSink {},
    push: PushDispatch = PushDispatch {},
) {
    val requester = Operator("requester", "Requester", "reviewer")
    val reviewer = Operator("reviewer", "Reviewer", "reviewer")
    val reviewerAudience = ChallengeAudience("reviewer", setOf(requester.principal, reviewer.principal))
    var actor = requester
    var now = 0L
    val database = MemoryObjectDatabase()
    val store = ChallengeStore(database)
    val settlements = mutableListOf<SettlementReceipt>()
    val server = ChallengeServer(
        store = store,
        gate = { actor },
        pushDispatch = push,
        signalSink = {
            settlements += it
            signal.onSettled(it)
        },
        clock = { now },
    )
    val client = ChallengeService() over LocalLink(server)

    suspend fun open(
        kind: ChallengeKind = ChallengeKind.Approval,
        audience: ChallengeAudience = ChallengeAudience(),
        source: ChallengeSource? = null,
    ): Challenge = client.open(OpenChallenge(kind, "Work item", audience = audience, source = source))

    suspend fun assertForbidden(request: ResolveChallenge, reason: String) {
        val rejection = assertFailsWith<Rejected> { client.resolve(request) }
        assertEquals(403, rejection.status)
        assertEquals(Problem.Forbidden(reason), rejection.problemAs<Problem>())
    }
}
