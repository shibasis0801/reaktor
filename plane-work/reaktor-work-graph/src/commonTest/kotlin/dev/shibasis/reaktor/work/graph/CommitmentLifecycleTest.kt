package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.state.DriftFinding
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.fragment
import dev.shibasis.reaktor.state.tla
import dev.shibasis.reaktor.work.graph.hash.seal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CommitmentLifecycleTest {
    @Test
    fun commitmentLifecycleIsValidAndRoundTripsThroughV3Store() {
        val exploration = CommitmentLifecycle.assertValid()
        assertTrue(exploration.unreachable.isEmpty())
        assertTrue(exploration.sinks.isEmpty())
        assertFalse(CommitmentLifecycle.allows(State.DISCHARGED, State.ACTIVE))
        assertTrue(CommitmentLifecycle.allows(State.VIOLATED, CommitmentLifecycle.amend, State.ACTIVE))
        assertTrue(CommitmentLifecycle.tla("CommitmentMachine").contains("MODULE CommitmentMachine"))

        val store = Store()
        val workspace = store.allocate()
        val machineFragment = CommitmentLifecycle.fragment(workspace, store::allocate)
        val writes = LinkedHashMap<WorkId, Element>()
        writes[workspace] = Scope("commitments", ROOT)
        writes.putAll(machineFragment.toWriteMap())

        val admitted = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = 0L,
                change = { Patch("install-commitment-machine", writes) },
            ),
        )
        assertIs<Outcome.Admitted>(admitted)
        assertEquals(CommitmentLifecycle.table, Table.read(store.snapshot(), machineFragment.machine))
    }

    @Test
    fun verbsAndLivenessReactionsProduceZeroDriftAndPassGateLaw() {
        val drifts = mutableListOf<DriftFinding<State>>()
        val store = Store(laws = listOf(CommitmentLifecycle.commitmentLaw()))
        val graph = WorkGraph(store)
        store.listen(CommitmentLifecycle.commitmentDrift(drifts::add))

        val engine = graph.engine
        val (scope, scopeOut) = engine.add(Scope("project", ROOT), now = 1L)
        assertIs<Outcome.Admitted>(scopeOut)
        val (creditorId, _) = engine.add(Actor("creditor", ActorRole.PERSON, scope), now = 2L)
        val (debtorId, _) = engine.add(Actor("debtor", ActorRole.AGENT, scope), now = 3L)
        val (credGrant, _) = engine.grant(creditorId, Right.entries.toSet(), scope, now = 4L)
        val (debtGrant, _) = engine.grant(debtorId, Right.entries.toSet(), scope, now = 5L)

        val creditor = graph.party(creditorId, credGrant)
        val debtor = graph.party(debtorId, debtGrant)

        val (goal, _) = creditor.add(Proposition("shipped", scope, query = QueryExpr.Const(Truth.UNKNOWN)), now = 6L)
        val (done, _) = creditor.add(
            Proposition("accepted", scope, query = QueryExpr.Attested(goal, minIndependence = Independence.SELF)),
            now = 7L,
        )

        // Flow 1: propose -> commit (ACTIVE) -> miss deadline (VIOLATED) -> amend (ACTIVE) -> report (DISCHARGED)
        val (c1, p1) = creditor.propose(
            Terms(debtor = debtorId, creditor = creditorId, consequent = goal, acceptance = done, deadline = 20L),
            now = 8L,
        )
        assertIs<Outcome.Admitted>(p1)
        assertIs<Outcome.Admitted>(debtor.commit(c1, now = 9L))
        assertEquals(State.ACTIVE, (store.snapshot()[c1] as Commits).state)

        graph.tick(now = 25L)
        assertEquals(State.VIOLATED, (store.snapshot()[c1] as Commits).state)

        val extended = (store.snapshot()[c1] as Commits).terms.copy(deadline = 100L)
        assertIs<Outcome.Admitted>(creditor.amend(c1, extended, now = 26L))
        assertIs<Outcome.Admitted>(debtor.amend(c1, extended, now = 27L))
        assertEquals(State.ACTIVE, (store.snapshot()[c1] as Commits).state)

        assertIs<Outcome.Admitted>(debtor.attest(goal, "build green", Truth.HOLDS, now = 28L).second)
        assertEquals(State.DISCHARGED, (store.snapshot()[c1] as Commits).state)

        // Flow 2: propose -> decline
        val (c2, _) = creditor.propose(Terms(debtor = debtorId, creditor = creditorId, consequent = goal), now = 30L)
        assertIs<Outcome.Admitted>(debtor.decline(c2, "busy", now = 31L))
        assertEquals(State.DECLINED, (store.snapshot()[c2] as Commits).state)

        // Flow 3: propose -> cancel
        val (c3, _) = creditor.propose(Terms(debtor = debtorId, creditor = creditorId, consequent = goal), now = 32L)
        assertIs<Outcome.Admitted>(debtor.cancel(c3, "withdrawn", now = 33L))
        assertEquals(State.CANCELLED, (store.snapshot()[c3] as Commits).state)

        // Flow 4: propose -> release
        val (c4, _) = creditor.propose(Terms(debtor = debtorId, creditor = creditorId, consequent = goal), now = 34L)
        assertIs<Outcome.Admitted>(creditor.release(c4, now = 35L))
        assertEquals(State.RELEASED, (store.snapshot()[c4] as Commits).state)

        assertTrue(drifts.isEmpty(), "Expected zero drift findings, got: $drifts")

        // Law refuses an illegal direct reopen from DISCHARGED -> ACTIVE
        val closed = store.snapshot()[c1] as Commits
        val reopenPatch = Patch("commit", mapOf(c1 to closed.copy(state = State.ACTIVE)), commitment = c1)
        val beforeView = View(store.snapshot(), now = 40L)
        val afterSnapshot = Store.replay(
            listOf(
                JournalEntry(
                    Transition(store.snapshot().revision + 1, "commit", Store.ENGINE, c1, emptyList(), 40L),
                    listOf(Write(c1, closed.copy(state = State.ACTIVE))),
                ).seal(store.snapshot().journalDigest),
            ),
            from = store.snapshot(),
        )
        val witness = CommitmentLifecycle.commitmentLaw().admit(reopenPatch, beforeView, View(afterSnapshot, now = 40L))
        assertEquals(Clause.VALIDITY, witness?.clause)
        assertEquals(c1, witness?.predicate)
    }
}
