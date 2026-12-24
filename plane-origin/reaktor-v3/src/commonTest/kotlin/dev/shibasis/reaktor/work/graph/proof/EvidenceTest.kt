package dev.shibasis.reaktor.work.graph.proof

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.EvidencePolicy
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Ordinary
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.Witness
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.proof.Measurement
import dev.shibasis.reaktor.work.graph.proof.MeasurementRule
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.standing
import dev.shibasis.reaktor.work.graph.verifiedProposition
import dev.shibasis.reaktor.work.graph.with
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EvidenceTest {
    private val project = Project()
    private val client = project.actor("client")
    private val ci = project.actor("ci", ActorRole.SERVICE, checker = true)
    private val builder = project.actor("builder", ActorRole.AGENT, rights = Right.entries.toSet(), factors = setOf("model:opus"))
    private val reviewer = project.actor("reviewer")
    private val flag = project.flag("feature shipped")
    private val code = flag.first
    private val shipped = flag.second
    private val rule = MeasurementRule("elapsed", "ms", 0.0, 50.0)
    private val reading = Measurement(code, "v1", "elapsed", "ms", 21.0)
    private val work = Terms(builder.actor, client.actor, shipped, minIndependence = Independence.INDEPENDENT)

    private fun level(attestation: WorkId) = (project.snapshot[attestation] as Attests).independence

    private fun bound(policy: EvidencePolicy): WorkId {
        val id = project.graph.store.allocate()
        project.engine.submit(1) {
            Patch("bind", mapOf(id to verifiedProposition("candidate", project.scope, id, policy)))
        }.admitted()
        return id
    }

    @Test
    fun onlyTheSelectedVerifierCanMeasureTheExactFreshCandidate() {
        val policy = EvidencePolicy(ci.actor, code, "v1", EvidenceKind.MEASUREMENT, expiresAt = 8, rule = rule)
        val id = bound(policy)
        client.agree(Terms(builder.actor, client.actor, id), builder)
        reviewer.measure(id, reading, 2).refusal()
        ci.attest(id, "missing subject", Truth.HOLDS, 2).refusal()
        builder.write(id, 2) { (it as Proposition).copy(verifiers = emptySet()) }.refusal()
        val proof = ci.measure(id, reading, 3).admitted()
        val origin = requireNotNull((project.snapshot[proof] as Attests).provenance)
        assertEquals(policy, origin.policy)
        assertEquals(ci.grant, origin.authority)
        assertEquals(project.snapshot.lastWrite(code.predicate), origin.subjectRevision)
        val view = project.graph.store.view(3)
        assertEquals(Truth.HOLDS, view.truth(id))
        assertEquals(Truth.UNKNOWN, view.evaluate(QueryExpr.Attested(id, policy = policy.copy(candidate = "v2"))))
        assertEquals(Truth.UNKNOWN, project.graph.store.view(8).truth(id))
        project.engine.observe(code, (project.snapshot[code] as Subject).with(true), 4).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(4).truth(id))
    }

    @Test
    fun aPolicyCannotElevateAProducerOrARelatedVerifier() {
        val colleague = project.actor("colleague", factors = setOf("model:opus"))
        for (signer in listOf(builder, colleague)) {
            val id = bound(EvidencePolicy(signer.actor, code, "v1", EvidenceKind.MEASUREMENT, rule = rule))
            client.agree(Terms(builder.actor, client.actor, id), builder)
            signer.measure(id, reading, 2).refusal()
            assertEquals(Truth.UNKNOWN, project.graph.store.view(2).truth(id))
        }
    }

    @Test
    fun changingTheSelectedVerifiersFactorsInvalidatesExistingProofs() {
        val id = bound(EvidencePolicy(ci.actor, code, "v1", EvidenceKind.MEASUREMENT, rule = rule))
        val proof = ci.measure(id, reading, 2).admitted()
        assertEquals(Truth.HOLDS, project.graph.store.view(2).truth(id))
        project.engine.write(ci.actor, 3) { (it as Actor).copy(factors = setOf("different runner")) }.admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).truth(id))
        assertNull(project.graph.store.view(3).currentAttestation(proof))
    }

    @Test
    fun receiptsNeverSatisfyIndependentChecksAndLoseStandingOnRevocation() {
        val id = bound(EvidencePolicy(reviewer.actor, code, "delivery", EvidenceKind.RECEIPT))
        reviewer.attest(id, "received", Truth.HOLDS, 2, setOf(code)).admitted()
        assertEquals(Truth.HOLDS, project.graph.store.view(2).truth(id))
        assertEquals(Truth.UNKNOWN, project.snapshot.standing(id, Independence.INDEPENDENT, 2))
        project.engine.revoke(reviewer.grant, 3).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.view(3).truth(id))
    }

    @Test
    fun theDebtorsOwnEvidenceIsRecordedButNeverDischarges() {
        val c = client.agree(work, builder)
        builder.set(code, true, 2).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        val mine = builder.attest(shipped, "all tests pass on my machine", Truth.HOLDS, 3, about = setOf(code)).admitted()
        assertEquals(Independence.SELF, level(mine))
        builder.report(c, "done", 4).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        assertTrue(project.snapshot.all<Attests>().filter { it.second.verifier == builder.actor }.all { it.second.independence == Independence.SELF })
    }

    @Test
    fun aCheckerThatPredatesTheWorkDischargesItThroughTheReactor() {
        val c = client.agree(work.copy(verificationPool = setOf(ci.actor)), builder)
        builder.set(code, true, 2).admitted()
        val run = ci.attest(shipped, "ci run 42 green", Truth.HOLDS, 3, about = setOf(code)).admitted()
        assertEquals(Independence.MECHANICAL, level(run))
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun aLateCheckerIsIndependentAndAColleagueOnTheSameModelIsRelated() {
        val c = client.agree(work.copy(minIndependence = Independence.MECHANICAL), builder)
        builder.set(code, true, 2).admitted()
        val lateCi = project.actor("late ci", ActorRole.SERVICE, checker = true)
        val colleague = project.actor("colleague", ActorRole.AGENT, factors = setOf("model:opus"))
        assertEquals(Independence.INDEPENDENT, level(lateCi.attest(shipped, "late run", Truth.HOLDS, 3, about = setOf(code)).admitted()))
        assertEquals(Independence.RELATED, level(colleague.attest(shipped, "looks right", Truth.HOLDS, 4, about = setOf(code)).admitted()))
        assertEquals(Independence.INDEPENDENT, level(reviewer.attest(shipped, "reviewed", Truth.HOLDS, 5, about = setOf(code)).admitted()))
        assertEquals(State.ACTIVE, project.state(c))
        ci.attest(shipped, "ci run 43 green", Truth.HOLDS, 6, about = setOf(code)).admitted()
        assertEquals(State.ACTIVE, project.state(c))
        val terms = project.commitment(c).terms.copy(verificationPool = setOf(ci.actor))
        client.amend(c, terms, 7).admitted()
        builder.amend(c, terms, 8).admitted()
        assertEquals(State.DISCHARGED, project.state(c))
    }

    @Test
    fun puppetsAssistantsAndDelegatesAreNotIndependent() {
        val c = client.agree(work, builder)
        val puppet = builder.add(Actor("puppet reviewer", ActorRole.AGENT, project.scope), 2).admitted()
        val sock = project.graph.party(puppet, builder.grant(puppet, Ordinary, project.scope, 2).admitted())
        assertEquals(Independence.RELATED, level(sock.attest(shipped, "lgtm", Truth.HOLDS, 3).admitted()))
        val assistant = project.actor("assistant", ActorRole.AGENT)
        builder.grant(assistant.actor, setOf(Right.ACT_FOR), project.scope, 4).admitted()
        assertEquals(Independence.SELF, level(assistant.attest(shipped, "done for the builder", Truth.HOLDS, 5).admitted()))
        val helper = project.actor("helper", ActorRole.AGENT)
        val child = builder.delegate(c, Terms(helper.actor, builder.actor, project.flag("painted").second), 6).admitted()
        helper.commit(child, 7).admitted()
        assertEquals(Independence.SELF, level(helper.attest(shipped, "my part is in", Truth.HOLDS, 8).admitted()))
        assertEquals(State.ACTIVE, project.state(c))
    }

    @Test
    fun evidenceAuthorityAndCommitmentsCannotBeForged() {
        val c = client.agree(work, builder)
        val forged = Attests(shipped, shipped, ci.actor, Truth.HOLDS, emptySet(), project.snapshot.revision, project.scope, Independence.MECHANICAL)
        assertEquals(Clause.VALIDITY, builder.add(forged, 2).refusal().clause)
        assertEquals(Clause.VALIDITY, builder.add(Grants(Store.ENGINE, builder.actor, Right.entries.toSet(), ROOT), 3).refusal().clause)
        val mine = builder.attest(shipped, "mine", Truth.HOLDS, 4).admitted()
        assertEquals(Clause.VALIDITY, builder.write(mine, 5) { (it as Attests).copy(independence = Independence.MECHANICAL) }.refusal().clause)
        assertEquals(Clause.VALIDITY, builder.write(c, 6) { (it as Commits).close(State.DISCHARGED, 6) }.refusal().clause)
        assertEquals(Clause.VALIDITY, builder.write(builder.actor, 7) { (it as Actor).copy(checker = true) }.refusal().clause)
        assertEquals(Clause.AUTHORITY, builder.add(Record("x", ci.actor, 8, "ci says ok", project.scope), 8).refusal().clause)
        assertEquals(State.ACTIVE, project.state(c))
    }

    @Test
    fun evidenceIsPhantomSafeAndGoesStale() {
        val note = project.element("release note", "draft", Files, "Subject")
        val verified = project.proposition("independently verified", query = QueryExpr.Attested(shipped))
        val base = project.snapshot
        client.agree(work, builder)
        ci.attest(shipped, "ci green", Truth.HOLDS, 3, about = setOf(code)).admitted()
        assertEquals(Truth.HOLDS, project.graph.store.evaluate(verified, 3).truth)
        val late = project.graph.store.submit(
            Submission(reviewer.actor, reviewer.grant, 4, { view ->
                check(view.evaluate(QueryExpr.Attested(shipped)) == Truth.UNKNOWN)
                Patch("write", mapOf(note to view.get<Subject>(note).with("unverified")))
            }, base = base),
        )
        assertEquals(Witness(Clause.FRESHNESS, shipped, reason = late.refusal().reason), late.refusal())
        project.engine.observe(code, (project.snapshot[code] as Subject).with(false), 5).admitted()
        assertEquals(Truth.UNKNOWN, project.graph.store.evaluate(verified, 5).truth)
        val ever = project.proposition("verified at some point", query = QueryExpr.Attested(shipped, requireFresh = false))
        assertEquals(Truth.UNKNOWN, project.graph.store.evaluate(ever, 5).truth)
        val legacy = QueryExpr.Attested(shipped, Independence.SELF, requireFresh = false)
        assertEquals(Truth.UNKNOWN, project.graph.store.view(5).evaluate(legacy))
    }
}
