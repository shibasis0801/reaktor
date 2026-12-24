package dev.shibasis.reaktor.work.graph.authority

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Ordinary
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Timeout
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.grantLive
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.standing
import dev.shibasis.reaktor.work.graph.with
import dev.shibasis.reaktor.work.graph.within
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AuthorityHardeningTest {
    @Test
    fun rawPatchesCannotOverrideGuardsAndScopedGrantsNeedWrite() {
        val project = Project()
        val writer = project.actor("writer")
        val reader = project.actor("reader", rights = setOf(Right.ATTEST))
        val (subject, goal) = project.flag("invariant", true)
        val c = writer.agree(Terms(writer.actor, writer.actor, goal, temporal = Temporal.MAINTAIN), writer)
        val before = project.snapshot
        val change = (before[subject] as Subject).with(false)
        val bypass = writer.submit(2) {
            Patch("observe", mapOf(subject to change), exempt = setOf(c), observation = true)
        }
        assertEquals(Clause.VALIDITY, bypass.refusal().clause)
        assertEquals(Clause.GUARD, writer.write(subject, 2) { change }.refusal().clause)
        val elements = listOf(
            Scope("child", project.scope), Resource("limited", 1, project.scope),
            Actor("actor", ActorRole.AGENT, project.scope),
            Contributes(c, c, project.scope), before[goal] as Proposition,
        )
        for (element in elements) {
            assertEquals(Clause.AUTHORITY, reader.add(element, 2).refusal().clause)
        }
    }

    @Test
    fun scopeParentsCannotCloseACycle() {
        val project = Project()
        val child = project.engine.add(Scope("child", project.scope), 1).admitted()
        val result = project.engine.write(project.scope, 2) { (it as Scope).copy(parent = child) }
        assertEquals(Clause.AUTHORITY, result.refusal().clause)
        assertFalse(project.snapshot.within(project.scope, child))
    }

    @Test
    fun nestedBudgetsConsumeParentAllowanceAndFollowRevocation() {
        val project = Project()
        val resource = project.engine.add(Resource("compute", 10, project.scope), 0).admitted()
        val parent = project.actor("parent", budget = mapOf(resource to 10))
        val child = project.actor("child")
        val descendant = project.actor("descendant")
        val grant = parent.grant(
            child.actor, Ordinary, project.scope, 1, expiry = 20, budget = mapOf(resource to 7),
        ).admitted()
        val asChild = project.graph.party(child.actor, grant)
        val grandchild = asChild.grant(
            descendant.actor, Ordinary, project.scope, 2, expiry = 19, budget = mapOf(resource to 5),
        ).admitted()
        assertEquals(grant, (project.snapshot[grandchild] as Grants).parent)
        val exceeds = parent.grant(child.actor, Ordinary, project.scope, 2, budget = mapOf(resource to 4))
        assertEquals(Clause.AUTHORITY, exceeds.refusal().clause)
        val outlives = asChild.grant(descendant.actor, Ordinary, project.scope, 2, expiry = 21)
        assertEquals(Clause.VALIDITY, outlives.refusal().clause)
        assertFalse(project.snapshot.grantLive(grandchild, 19))
        project.engine.revoke(parent.grant, 3).admitted()
        assertFalse(project.snapshot.grantLive(grandchild, 4))
        val draft = Subject(Kind.STATE, "draft", Files, "Subject", null, project.scope)
        assertEquals(Clause.AUTHORITY, project.graph.party(descendant.actor, grandchild).add(draft, 4).refusal().clause)
    }

    @Test
    fun revocationReturnsUnusedDescendantBudgetsButKeepsTheirEscrow() {
        val project = Project()
        val resource = project.engine.add(Resource("compute", 10, project.scope), 0).admitted()
        val owner = project.actor("owner", budget = mapOf(resource to 10))
        val branch = project.actor("branch")
        val leaf = project.actor("leaf")
        val branchGrant = owner.grant(
            branch.actor, Ordinary, project.scope, 1, budget = mapOf(resource to 7)
        ).admitted()
        val branchParty = project.graph.party(branch.actor, branchGrant)
        val leafGrant = branchParty.grant(
            leaf.actor, Ordinary, project.scope, 1, budget = mapOf(resource to 5)
        ).admitted()
        val leafParty = project.graph.party(leaf.actor, leafGrant)
        val pending = project.proposition("pending", query = QueryExpr.Const(Truth.UNKNOWN))
        val work = leafParty.agree(Terms(leaf.actor, leaf.actor, pending), leafParty)
        leafParty.reserve(work, resource, 3, 0, 10, 1).admitted()
        owner.revoke(branchGrant, 2).admitted()
        assertFalse(project.snapshot.grantLive(leafGrant, 2))
        val exceeds = owner.grant(
            leaf.actor, Ordinary, project.scope, 2, budget = mapOf(resource to 8)
        )
        assertEquals(Clause.AUTHORITY, exceeds.refusal().clause)
        owner.grant(leaf.actor, Ordinary, project.scope, 2, budget = mapOf(resource to 7)).admitted()
    }

    @Test
    fun conditionalGrantsKeepTheirBudgetAndExpiryCannotBeBackdated() {
        val project = Project()
        val resource = project.engine.add(Resource("compute", 10, project.scope), 0).admitted()
        val owner = project.actor("owner", budget = mapOf(resource to 10))
        val recipient = project.actor("recipient")
        val (_, condition) = project.flag("offline", false)
        val grant = owner.grant(
            recipient.actor, Ordinary, project.scope, 1,
            condition = condition, expiry = 10, budget = mapOf(resource to 10)
        ).admitted()
        assertFalse(project.snapshot.grantLive(grant, 2))
        assertEquals(
            Clause.AUTHORITY,
            owner.grant(
                recipient.actor, Ordinary, project.scope, 2,
                budget = mapOf(resource to 1)
            ).refusal().clause
        )
        project.graph.tick(10)
        owner.grant(recipient.actor, Ordinary, project.scope, 2, budget = mapOf(resource to 10)).admitted()
        assertEquals(10, project.snapshot.transitions().last().at)
    }

    @Test
    fun exactPeakLoadAllowsAdjacentReservationsAndKeepsViolatedEscrow() {
        val project = Project()
        val resource = project.engine.add(Resource("capacity", 10, project.scope), 0).admitted()
        val worker = project.actor("worker", budget = mapOf(resource to 24))
        val (signal, invariant) = project.flag("healthy", true)
        val first = worker.agree(Terms(worker.actor, worker.actor, invariant, temporal = Temporal.MAINTAIN), worker)
        val goal = project.proposition("pending", query = QueryExpr.Const(Truth.UNKNOWN))
        val other = worker.agree(Terms(worker.actor, worker.actor, goal), worker)
        worker.reserve(first, resource, 6, 0, 10, 1).admitted()
        assertEquals(Clause.AUTHORITY, worker.reserve(other, resource, 6, 5, 15, 1).refusal().clause)
        worker.reserve(other, resource, 6, 10, 20, 1).admitted()
        assertEquals(4, project.snapshot.available(resource, 0, 20, 1))
        assertEquals(Clause.VALIDITY, worker.reserve(other, resource, 0, 10, 20, 1).refusal().clause)
        assertEquals(Clause.VALIDITY, worker.reserve(other, resource, 1, 10, 10, 1).refusal().clause)
        project.engine.observe(signal, (project.snapshot[signal] as Subject).with(false), 2).admitted()
        assertEquals(State.VIOLATED, project.state(first))
        assertEquals(4, project.snapshot.available(resource, 2, 9, 2))
        worker.release(first, 3).admitted()
        assertEquals(10, project.snapshot.available(resource, 3, 9, 3))
    }

    @Test
    fun legacyWriteOnlyDebtCanAttestOnlyItsOwnActiveUnpooledConsequent() {
        val project = Project()
        val debtor = project.actor("debtor", rights = setOf(Right.WRITE))
        val other = project.actor("other writer", rights = setOf(Right.WRITE))
        val alternate = project.engine.grant(debtor.actor, setOf(Right.WRITE), project.scope, 1).admitted()
        val otherGrant = project.graph.party(debtor.actor, alternate)
        val target = project.graph.store.allocate()
        val proposition = Proposition("result", project.scope, query = QueryExpr.Attested(target, Independence.SELF))
        project.engine.submit(1) {
            Patch("add", mapOf(target to proposition))
        }.admitted()

        assertEquals(Clause.VALIDITY, debtor.attest(target, "before committing", Truth.HOLDS, 2).refusal().clause)
        val work = debtor.agree(Terms(debtor.actor, debtor.actor, target), debtor)
        assertEquals(Clause.VALIDITY, other.attest(target, "foreign writer", Truth.HOLDS, 2).refusal().clause)
        assertEquals(Clause.VALIDITY, otherGrant.attest(target, "different grant", Truth.HOLDS, 2).refusal().clause)
        debtor.report(work, "running", 2).admitted()
        assertEquals(1, project.snapshot.incident(target).count { project.snapshot[it] is Attests })
        debtor.attest(target, "completed", Truth.HOLDS, 3).admitted()
        assertEquals(State.DISCHARGED, project.state(work))
        assertEquals(Clause.VALIDITY, debtor.attest(target, "after discharge", Truth.HOLDS, 4).refusal().clause)
    }

    @Test
    fun verifierRightsAndPoolApplyAndWithdrawalRevealsPriorEvidence() {
        val project = Project()
        val reviewer = project.actor("reviewer")
        val outsider = project.actor("outsider")
        val writer = project.actor("writer", rights = setOf(Right.WRITE))
        val target = project.engine.add(
            Proposition(
                "verified", project.scope,
                query = QueryExpr.Const(Truth.UNKNOWN), verifiers = setOf(reviewer.actor, writer.actor)
            ),
            1
        ).admitted()
        writer.agree(Terms(writer.actor, writer.actor, target), writer)
        assertEquals(Clause.VALIDITY, outsider.attest(target, "outside pool", Truth.HOLDS, 2).refusal().clause)
        assertEquals(Clause.VALIDITY, writer.attest(target, "no right", Truth.HOLDS, 2).refusal().clause)
        reviewer.attest(target, "original", Truth.HOLDS, 2).admitted()
        val latest = reviewer.attest(target, "contrary", Truth.FAILS, 3).admitted()
        assertEquals(Truth.FAILS, project.snapshot.standing(target, Independence.INDEPENDENT, 3))
        assertEquals(Clause.VALIDITY, outsider.withdraw(latest, 4).refusal().clause)
        reviewer.withdraw(latest, 4).admitted()
        assertEquals(Truth.HOLDS, project.snapshot.standing(target, Independence.INDEPENDENT, 4))
    }

    @Test
    fun unauthorizedWritesAreRefusedBeforeQueuingFailClosedGuards() {
        val project = Project(budget = 2)
        val owner = project.actor("owner")
        val intruder = project.actor("intruder", rights = setOf(Right.ATTEST))
        val target = project.element("target", 0, Files, "Subject")
        val blocker = project.element("blocker", 0, Files, "Subject")
        val heavy = project.proposition(
            "heavy guard",
            query = QueryExpr.All(
                listOf(
                    QueryExpr.Rule("exists", listOf(target)),
                    QueryExpr.Rule("exists", listOf(blocker)),
                    QueryExpr.Rule("equals", listOf(target), mapOf("value" to "0")),
                ),
            ),
        )
        owner.agree(Terms(owner.actor, owner.actor, heavy, timeout = Timeout.FAIL_CLOSED), owner)
        val refused = intruder.write(target, 2) { (it as Subject).with(1) }.refusal()
        assertEquals(Clause.AUTHORITY, refused.clause)
        assertEquals(0, project.graph.store.pending().size)
    }

    @Test
    fun legacyEngineGrantMissingNewRightsRetainsFullEngineAuthority() {
        val base = Store.genesis().image()
        val legacyElements = base.elements.map { write ->
            if (write.id == Store.ENGINE_GRANT) {
                val grant = write.element as Grants
                write.copy(element = grant.copy(rights = Right.entries.toSet() - Right.ATTEST - Right.RESERVE))
            } else {
                write
            }
        }
        val legacySnapshot = Snapshot.of(base.copy(elements = legacyElements))
        val graph = WorkGraph(Store(initial = legacySnapshot))
        val scope = graph.engine.add(Scope("legacy", ROOT), 1).admitted()
        val actor = graph.engine.add(Actor("worker", ActorRole.AGENT, scope), 1).admitted()
        val resource = graph.engine.add(Resource("slots", 4, scope), 1).admitted()
        val prop = graph.engine.add(
            Proposition("verified", scope, query = QueryExpr.Const(Truth.UNKNOWN), verifiers = setOf(Store.ENGINE)),
            1,
        ).admitted()
        val granted = graph.engine.grant(
            actor,
            setOf(Right.WRITE, Right.ATTEST, Right.RESERVE),
            scope,
            2,
            budget = mapOf(resource to 4),
        ).admitted()
        assertEquals(
            setOf(Right.WRITE, Right.ATTEST, Right.RESERVE),
            (graph.store.snapshot()[granted] as Grants).rights,
        )
        graph.engine.attest(prop, "legacy engine attestation", Truth.HOLDS, 3).admitted()
        val worker = graph.party(actor, granted)
        val work = worker.propose(Terms(actor, actor, prop), 3).admitted()
        worker.reserve(work, resource, 2, 0, 10, 3).admitted()
    }
}
