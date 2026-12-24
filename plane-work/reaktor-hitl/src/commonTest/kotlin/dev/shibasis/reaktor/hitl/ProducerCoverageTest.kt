package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.DeferChallenge
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.api.RelayCode
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.WakePhase
import dev.shibasis.reaktor.hitl.producer.ChallengeProducers
import dev.shibasis.reaktor.hitl.producer.LiveCapability
import dev.shibasis.reaktor.hitl.producer.ProducerPolicy
import dev.shibasis.reaktor.hitl.producer.coverage
import dev.shibasis.reaktor.service.contract.Rejected
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProducerCoverageTest {
    private val producers = ChallengeProducers.Standard

    @Test
    fun theMatrixCoversEveryCapabilityOfAllTwentyProducers() {
        val matrix = producers.coverage()
        assertEquals(20, matrix.size)
        assertEquals(matrix.size, matrix.map { it.producer }.toSet().size)
        for (row in matrix) {
            assertEquals(LiveCapability.entries, row.cells.map { it.capability })
            val gaps = row.cells.filterNot { it.covered }
            assertTrue(gaps.all { it.capability == LiveCapability.Deferral && it.reason.isNotBlank() }, row.producer)
            assertEquals(producers.policyFor(row.producer).defers, gaps.isEmpty(), row.producer)
        }
    }

    @Test
    fun everyProducerRunsTheLiveLifecycleEndToEnd() = runTest {
        for (policy in producers.policies) drive(policy)
    }

    @Test
    fun aProducerOpensOnlyItsOwnKind() = runTest {
        val fixture = ChallengeFixture()
        val source = ChallengeSource("portal.otp", "login", "digest-a")
        val rejection = assertFailsWith<Rejected> {
            fixture.client.open(OpenChallenge(ChallengeKind.Approval, "Wrong kind", source = source))
        }
        assertEquals(Problem.InvalidInput("kind"), rejection.problemAs<Problem>())
    }

    /** Keyed open, lease, deferral, keyed settlement, resumable watch, supersession, due expiry and one wake each. */
    private suspend fun drive(policy: ProducerPolicy) {
        val fixture = ChallengeFixture()
        val name = policy.producer
        suspend fun open(digest: String, key: String = ""): Challenge {
            fixture.actor = fixture.requester
            val request = OpenChallenge(
                kind = policy.kind,
                title = "Work item",
                workflowRunId = "run-$name",
                source = ChallengeSource(name, "source-1", digest),
                commandKey = key,
            )
            return fixture.client.open(request)
        }

        val opened = open("digest-a", key = "open")
        assertEquals(opened, open("digest-a", key = "open"), name)
        assertEquals(policy.takeoverReason, opened.takeoverReason, name)
        val page = fixture.server.watchFrom().first()
        assertEquals(listOf(opened), page.feed.challenges, name)

        fixture.actor = fixture.reviewer
        var claimed = fixture.client.claim(ClaimChallenge(opened.id, opened.revision))
        assertEquals(fixture.now + policy.leaseMillis, claimed.leaseUntilMillis, name)
        if (policy.defers) {
            val deferred = fixture.client.defer(DeferChallenge(opened.id, fixture.now + 60_000, claimed.revision))
            assertEquals(ChallengePhase.Notified, deferred.phase, name)
            claimed = fixture.client.claim(ClaimChallenge(opened.id, deferred.revision))
        }

        val settle: suspend () -> Challenge = if (policy.kind == ChallengeKind.OtpRelay) {
            { fixture.client.relayCode(RelayCode(opened.id, "482913", commandKey = "settle")) }
        } else {
            { fixture.client.resolve(ResolveChallenge(opened.id, commandKey = "settle")) }
        }
        val resolved = settle()
        assertEquals(resolved, settle(), name)
        assertEquals(ChallengePhase.Resolved, resolved.phase, name)

        val replaced = open("digest-b")
        val replacement = open("digest-c")
        assertEquals(ChallengePhase.Superseded, fixture.store.find(replaced.id)?.phase, name)
        fixture.now = replacement.expiresAtMillis
        assertEquals(listOf(replacement.id), fixture.server.expireDue().map { it.id }, name)

        assertEquals(
            listOf(ChallengePhase.Resolved, ChallengePhase.Superseded, ChallengePhase.Expired),
            fixture.settlements.map { it.phase },
            name,
        )
        assertTrue(fixture.settlements.all { it.workflowRunId == "run-$name" }, name)
        assertTrue(fixture.store.due.all().isEmpty(), name)
        assertTrue(fixture.store.wakes.all().all { it.phase == WakePhase.Delivered }, name)
    }
}
