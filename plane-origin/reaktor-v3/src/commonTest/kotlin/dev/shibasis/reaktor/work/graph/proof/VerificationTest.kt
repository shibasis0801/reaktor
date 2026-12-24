package dev.shibasis.reaktor.work.graph.proof

import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.EvidencePolicy
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.independence
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.transact
import dev.shibasis.reaktor.work.graph.verifiedProposition
import dev.shibasis.reaktor.work.graph.with
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VerificationTest {
    private val journal = MemoryJournal()
    private val project = Project(journal = journal)
    private val owner = project.actor("owner")
    private val maker = project.actor("maker")
    private val checker = project.actor("checker", checker = true)
    private val outsider = project.actor("other checker", checker = true)
    private val flag = project.flag("ready", true)
    private val selected = Terms(
        maker.actor, owner.actor, flag.second, verificationPool = setOf(checker.actor),
        evidenceKind = EvidenceKind.DECISION, maxEvidenceAge = 4,
    )

    private fun measured(): WorkId {
        val id = project.graph.store.allocate()
        val policy = EvidencePolicy(
            checker.actor, flag.first, "a", EvidenceKind.MEASUREMENT, maxAge = 2,
            rule = MeasurementRule("latency", "ms", 0.0, 10.0),
        )
        project.engine.submit(1) {
            Patch("bind", mapOf(id to verifiedProposition("latency limit", project.scope, id, policy)))
        }.admitted()
        return id
    }

    @Test
    fun aWriterCannotReplaceANestedVerifierSelectionWithAnUnconditionalPass() {
        val proof = QueryExpr.Attested(flag.second, verificationPool = setOf(checker.actor))
        val query = QueryExpr.All(listOf(QueryExpr.Quorum(1, listOf(proof))))
        val goal = Proposition("accepted", project.scope, query = query)
        val id = project.engine.add(goal, 1).admitted()
        maker.write(id, 2) { goal.copy(query = QueryExpr.Const(Truth.HOLDS)) }.refusal()
        assertEquals(goal, project.snapshot[id])
    }

    @Test
    fun theCreditorSelectsTheVerifierAndTheClassSeparatelyFromStrength() {
        val work = owner.agree(selected, maker)
        outsider.attest(flag.second, "green", Truth.HOLDS, 2).refusal()
        maker.write(flag.second, 2) { (it as Proposition).copy(verifiers = setOf(outsider.actor)) }.refusal()
        maker.report(work, "ready", 2).admitted()
        assertEquals(State.ACTIVE, project.state(work))
        val id = checker.attest(flag.second, "approved", Truth.HOLDS, 3).admitted()
        val proof = project.snapshot[id] as Attests
        assertEquals(Independence.MECHANICAL, proof.independence)
        assertEquals(EvidenceKind.DECISION, proof.kind)
        assertEquals(State.DISCHARGED, project.state(work))
        val requiresReading = QueryExpr.Attested(flag.second, kind = EvidenceKind.MEASUREMENT)
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).evaluate(requiresReading))
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).evaluate(QueryExpr.Not(requiresReading)))
    }

    @Test
    fun theEngineChecksCandidateMetricUnitAndInclusiveRange() {
        val goal = measured()
        val reading = Measurement(flag.first, "a", "latency", "ms", 10.0)
        checker.attest(goal, "trust me", Truth.HOLDS, 1, setOf(flag.first)).refusal()
        for (bad in listOf(
            reading.copy(unit = "s"), reading.copy(metric = "rate"), reading.copy(candidate = "b"),
            reading.copy(subject = flag.second), reading.copy(value = Double.NaN),
        )) checker.measure(goal, bad, 1).refusal()
        checker.measure(goal, reading.copy(value = 10.001), 2).admitted()
        assertEquals(Truth.FAILS, project.graph.store.view(2).truth(goal))
        val id = checker.measure(goal, reading, 3).admitted()
        val restored = Store(initial = Store.replay(journal.entries()))
        assertEquals(reading, restored.view(5).currentAttestation(id)?.measurement)
        assertEquals(Truth.HOLDS, restored.view(5).truth(goal))
        assertEquals(Truth.UNKNOWN, restored.view(6).truth(goal))
        assertNull(restored.view(6).currentAttestation(id))
    }

    @Test
    fun inferredLeaseAndNestedRuleInputsExpireEvenWhenTheCallerOmitsThem() {
        val nested = project.proposition("nested", query = QueryExpr.Holds(flag.second))
        val file = project.element("lease", "v1")
        val terms = selected.copy(consequent = nested, lease = setOf(file), creditorDecides = true)
        owner.agree(terms, maker)
        val id = checker.attest(nested, "approved", Truth.HOLDS, 2).admitted()
        assertTrue((project.snapshot[id] as Attests).about.containsAll(setOf(file, flag.first)))
        val query = QueryExpr.Attested(nested, requireFresh = false)
        assertEquals(Truth.HOLDS, project.graph.store.view(2).evaluate(query))
        maker.set(file, "v2", 3).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).evaluate(query))
        checker.attest(nested, "approved again", Truth.HOLDS, 4).admitted()
        maker.set(flag.first, true, 5).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(5).evaluate(query))
    }

    @Test
    fun transactionProofsCannotReferToSyntheticFutureRevisionsOrSubsequentChanges() {
        val goal = measured()
        val reading = Measurement(flag.first, "a", "latency", "ms", 5.0)
        val proof = checker.transact("verify", 2) {
            write(flag.first) { (it as Subject).with(false) }
            write(flag.first) { (it as Subject).with(true) }
            measure(goal, reading)
        }
        proof.second.admitted()
        val id = requireNotNull(proof.first)
        val view = project.graph.store.view(2)
        assertEquals(Truth.HOLDS, view.truth(goal))
        assertEquals(reading, view.currentAttestation(id)?.measurement)
        val before = project.snapshot
        checker.transact("change after verification", 3) {
            measure(goal, reading)
            write(flag.first) { (it as Subject).with(false) }
        }.second.refusal()
        assertTrue(before === project.snapshot)
    }

    @Test
    fun maintenanceWakesOnAgeAndRecomputesAfterRestart() {
        val id = owner.agree(selected.copy(temporal = Temporal.MAINTAIN), maker)
        assertTrue(project.commitment(id).atRisk)
        checker.attest(flag.second, "pass", Truth.HOLDS, 2).admitted()
        assertFalse(project.commitment(id).atRisk)
        val restored = WorkGraph(Store(initial = Store.replay(journal.entries())))
        assertEquals(7L, restored.nextDue(2))
        assertEquals(7L, project.graph.nextDue(2))
        project.graph.tick(6)
        assertFalse(project.commitment(id).atRisk)
        project.graph.tick(7)
        restored.tick(7)
        assertTrue(project.commitment(id).atRisk)
        assertEquals(project.commitment(id), restored.store.snapshot()[id])
    }

    @Test
    fun lateCommonControlAndRevokedAuthorityCannotPreserveStanding() {
        val controller = project.actor("controller", rights = Right.entries.toSet())
        val terms = selected.copy(creditorDecides = true)
        owner.agree(terms, maker)
        checker.attest(flag.second, "approved", Truth.HOLDS, 2).admitted()
        assertEquals(Truth.HOLDS, project.graph.store.view(2).accepted(terms))
        for (actor in listOf(maker.actor, checker.actor)) {
            controller.grant(actor, setOf(Right.WRITE), project.scope, 3).admitted()
        }
        assertEquals(Independence.RELATED, project.graph.store.view(3).independence(checker.actor, flag.second))
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).accepted(terms))
        project.engine.revoke(checker.grant, 4).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(4).evaluate(QueryExpr.Attested(flag.second, Independence.SELF)))
    }
}
