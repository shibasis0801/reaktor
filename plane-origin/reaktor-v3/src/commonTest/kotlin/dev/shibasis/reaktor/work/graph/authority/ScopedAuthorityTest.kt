package dev.shibasis.reaktor.work.graph.authority

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.DecisionRule
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.adopted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScopedAuthorityTest {
    private val project = Project()
    private val owner = project.actor("owner")
    private val worker = project.actor("worker")
    private val replacement = project.actor("replacement")
    private val target = project.flag("target")
    private val terms = Terms(worker.actor, owner.actor, target.second, lease = setOf(target.first))

    @Test
    fun administrativeAndObservationChangesRequireAuthority() {
        val reader = project.actor("reader", rights = emptySet())
        val writer = project.actor("writer", rights = setOf(Right.WRITE))
        val child = project.engine.add(Scope("child", project.scope), 1).admitted()
        owner.write(child, 2) { Scope("moved", project.scope) }.refusal()
        owner.write(worker.actor, 2) { (it as Actor).copy(role = ActorRole.SERVICE) }.refusal()
        reader.propose(terms.copy(creditor = reader.actor), 2).refusal()
        reader.add(Record("hash", reader.actor, 2, "claim", project.scope), 2).refusal()
        val original = project.snapshot[target.first] as Subject
        writer.write(target.first, 3) { original.copy(modality = Modality.OBSERVED) }.refusal()
        writer.observe(target.first, original, 3).refusal()
        val observed = project.engine.add(original.copy(modality = Modality.OBSERVED), 3).admitted()
        writer.write(observed, 3) { original }.refusal()
        val attestation = owner.attest(target.second, "evidence", Truth.HOLDS, 4).admitted()
        val weak = project.engine.grant(owner.actor, setOf(Right.WRITE), project.scope, 4).admitted()
        project.graph.party(owner.actor, weak).withdraw(attestation, 5).refusal()
    }

    @Test
    fun neitherMissingNorOutOfScopeTargetsCanBeLeasedOrDecided() {
        val outside = project.engine.add(Scope("other", ROOT), 1).admitted()
        for (id in listOf(outside, WorkId(999))) {
            owner.decide(id, Stance.ADOPT, 2).refusal()
            owner.propose(terms.copy(lease = setOf(id)), 2).refusal()
        }
        val restricted = project.actor("voter", rights = setOf(Right.DECIDE))
        val proposal = owner.propose(terms.copy(debtor = restricted.actor), 2).admitted()
        assertEquals(Clause.AUTHORITY, restricted.commit(proposal, 3).refusal().clause)
    }

    @Test
    fun anAlternateGrantDoesNotReviveARevokedLease() {
        owner.agree(terms, worker)
        val alternate = project.engine.grant(worker.actor, setOf(Right.WRITE), project.scope, 2).admitted()
        project.engine.revoke(worker.grant, 3).admitted()
        val result = project.graph.party(worker.actor, alternate).write(target.first, 4) { it }
        assertEquals(Clause.LEASE, result.refusal().clause)
    }

    @Test
    fun permissionMustStillBeStandingAndBackedByALiveGrant() {
        val held = owner.agree(terms, worker)
        val first = owner.decide(held, Stance.PERMIT, 2, party = replacement.actor).admitted()
        replacement.write(target.first, 2, setOf(first)) { it }.admitted()
        val second = owner.decide(held, Stance.PERMIT, 3, party = worker.actor, supersedes = first).admitted()
        replacement.write(target.first, 3, setOf(first)) { it }.refusal()
        replacement.write(target.first, 3, setOf(second)) { it }.refusal()
        val last = owner.decide(held, Stance.PERMIT, 4, party = replacement.actor).admitted()
        project.engine.revoke(owner.grant, 5).admitted()
        replacement.write(target.first, 6, setOf(last)) { it }.refusal()
    }

    @Test
    fun aSingleOrdinaryGrantCannotOverrideAGoverningQuorum() {
        val voters = listOf(owner.actor, worker.actor)
        val quorum = DecisionRule.Quorum(voters.toSet(), 2)
        fun ballot(id: WorkId) = project.graph.party(
            id, project.engine.grant(id, setOf(Right.DECIDE), project.scope, 1, rule = quorum).admitted(),
        )
        project.engine.grant(replacement.actor, setOf(Right.DECIDE), project.scope, 1, rule = quorum).refusal()
        ballot(owner.actor).decide(target.second, Stance.ADOPT, 2).admitted()
        worker.decide(target.second, Stance.ADOPT, 3).refusal()
        assertFalse(project.snapshot.adopted(target.second))
        ballot(worker.actor).decide(target.second, Stance.ADOPT, 4).admitted()
        assertTrue(project.snapshot.adopted(target.second))
    }

    @Test
    fun aTransferredLeaseFollowsTheNewDebtorEvenWhenTheCreditorConsentsLast() {
        val held = owner.agree(terms, worker)
        val transfer = terms.copy(debtor = replacement.actor)
        worker.amend(held, transfer, 2).admitted()
        replacement.amend(held, transfer, 3).admitted()
        owner.amend(held, transfer, 4).admitted()
        assertEquals(replacement.grant, project.commitment(held).authority)
        project.engine.revoke(worker.grant, 5).admitted()
        replacement.write(target.first, 6) { it }.admitted()
    }

    @Test
    fun aCreditorTransferRequiresAllThreeParties() {
        val held = owner.agree(terms, worker)
        val transfer = terms.copy(creditor = replacement.actor)
        owner.amend(held, transfer, 2).admitted()
        worker.amend(held, transfer, 3).admitted()
        assertEquals(owner.actor, project.commitment(held).creditor)
        replacement.amend(held, transfer, 4).admitted()
        assertEquals(replacement.actor, project.commitment(held).creditor)
    }
}
