package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StrictLawTest {
    private val lease = LeaseMachine()
    private val phaseOf: (Element) -> LeasePhase? = { element ->
        (element as? Subject)?.let { subject -> LeasePhase.entries.firstOrNull { it.name == subject.name } }
    }

    @Test
    fun aStrictLawRefusesAStateChangeUnderAnUnknownVerb() {
        val ledger = Ledger(strict = true)
        val id = ledger.create(LeasePhase.Idle)

        val typo = ledger.change(id, "taek", LeasePhase.Leased)
        val witness = assertIs<Outcome.Refused>(typo).witness
        assertEquals(Clause.VALIDITY, witness.clause)
        assertTrue("declares no move 'taek'" in witness.reason)

        assertIs<Outcome.Admitted>(ledger.change(id, "take", LeasePhase.Leased))
    }

    @Test
    fun aStrictLawLeavesCreationAndStateKeepingWritesAlone() {
        val ledger = Ledger(strict = true)
        val id = ledger.create(LeasePhase.Idle)
        assertIs<Outcome.Admitted>(ledger.change(id, "touch", LeasePhase.Idle))
    }

    @Test
    fun aStrictLawStillRefusesAKnownMoveAlongAnEdgeItLacks() {
        val ledger = Ledger(strict = true)
        val id = ledger.create(LeasePhase.Idle)
        assertIs<Outcome.Refused>(ledger.change(id, "probe", LeasePhase.Probing))
    }

    @Test
    fun explicitLegacyModeMatchesAnUnknownVerbAgainstTheEdgeSet() {
        val ledger = Ledger(strict = false)
        val id = ledger.create(LeasePhase.Idle)
        assertIs<Outcome.Admitted>(ledger.change(id, "taek", LeasePhase.Leased))
        assertIs<Outcome.Refused>(ledger.change(id, "whatever", LeasePhase.Probing))
    }

    @Test
    fun unknownMovesAreStrictByDefaultAndShadowHistoryEvictsLeastRecentlyUpdated() {
        val enforcing = Ledger()
        val id = enforcing.create(LeasePhase.Idle)
        assertIs<Outcome.Refused>(enforcing.change(id, "taek", LeasePhase.Leased))
        val evicted = mutableListOf<WorkId>()
        val findings = mutableListOf<DriftFinding<LeasePhase>>()
        val shadow = Ledger(strict = false)
        shadow.store.listen(lease.drift(phaseOf, capacity = 2, onEvicted = evicted::add, report = findings::add))
        val first = shadow.create(LeasePhase.Idle)
        val second = shadow.create(LeasePhase.Idle)
        assertIs<Outcome.Admitted>(shadow.change(first, "taek", LeasePhase.Leased))
        shadow.create(LeasePhase.Idle)
        assertEquals(listOf(second), evicted)
        assertEquals("taek", findings.single().verb)
        assertEquals(first, findings.single().id)
    }

    private inner class Ledger(strict: Boolean? = null) {
        private val law = if (strict == null) lease.law(phaseOf) else lease.law(phaseOf, strict = strict)
        val store = Store(laws = listOf(law))
        private val scope: WorkId = store.allocate()
        private var clock = 0L

        init {
            check(submit { Patch("setup", mapOf(scope to Scope("leases", ROOT))) } is Outcome.Admitted)
        }

        fun create(phase: LeasePhase): WorkId {
            val id = store.allocate()
            check(submit { Patch("open-lease", mapOf(id to subject(phase))) } is Outcome.Admitted)
            return id
        }

        fun change(id: WorkId, verb: String, phase: LeasePhase): Outcome = submit { view ->
            Patch(verb, mapOf(id to view.get<Subject>(id).copy(name = phase.name)))
        }

        private fun subject(phase: LeasePhase) = Subject(Kind.STATE, phase.name, Files, "Subject", null, scope)

        private fun submit(change: (View) -> Patch): Outcome = store.submit(
            Submission(actor = Store.ENGINE, grant = Store.ENGINE_GRANT, now = ++clock, change = change),
        )
    }
}
