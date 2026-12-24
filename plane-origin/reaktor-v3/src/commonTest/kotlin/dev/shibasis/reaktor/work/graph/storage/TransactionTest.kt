package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Box
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.asInt
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.await
import dev.shibasis.reaktor.work.graph.box
import dev.shibasis.reaktor.work.graph.clear
import dev.shibasis.reaktor.work.graph.json
import dev.shibasis.reaktor.work.graph.precondition
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import dev.shibasis.reaktor.work.graph.transact
import dev.shibasis.reaktor.work.graph.transactAwaiting
import dev.shibasis.reaktor.work.graph.with
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransactionTest {
    @Test
    fun enteringReviewDoesNotWaiveTheGuardInTheSameTransaction() {
        val project = Project()
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val (flag, ready) = project.flag("ready", true)
        val id = owner.agree(Terms(worker.actor, owner.actor, ready, creditorDecides = true), worker)
        val before = project.snapshot
        val (_, outcome) = worker.transact("report-and-edit", 2) {
            report(id, "ready")
            write(flag) { (it as Subject).with(false) }
        }
        assertEquals(Clause.GUARD, outcome.refusal().clause)
        assertTrue(before === project.snapshot)
    }

    @Test
    fun aCompositeWriteCannotBypassAnExistingGuardOrLease() {
        val project = Project()
        val owner = project.actor("owner")
        val worker = project.actor("worker")
        val (flag, ready) = project.flag("ready", true)
        val file = project.element("file", 0)
        owner.agree(Terms(worker.actor, owner.actor, ready, lease = setOf(file), temporal = Temporal.MAINTAIN), worker)
        val before = project.snapshot
        val guarded = worker.transact("edit", 2) {
            write(file) { (it as Subject).with(1) }
            write(flag) { (it as Subject).with(false) }
        }
        val leased = owner.transact("replace", 3) {
            add(Resource("temporary", 1, project.scope))
            write(file) { (it as Subject).with(2) }
        }
        assertEquals(Clause.GUARD, guarded.second.refusal().clause)
        assertEquals(Clause.LEASE, leased.second.refusal().clause)
        assertTrue(before === project.snapshot)
    }

    @Test
    fun multiVerbTransactionCommitsAtomicallyAndMaintainsGuardInvariants() {
        val project = Project()
        val slot = project.engine.add(Resource("slot", 2, project.scope), 0).admitted()
        val worker = project.actor("worker", ActorRole.AGENT, budget = mapOf(slot to 2))
        val done = project.flag("done").second

        val (ids, outcome) = worker.transact("propose-commit-reserve", now = 5) {
            val c = propose(Terms(debtor = worker.actor, creditor = worker.actor, consequent = done))
            commit(c)
            val hold = reserve(c, slot, 1, from = 5, until = 100)
            c to hold
        }
        outcome.admitted()
        val (commitment, hold) = ids!!
        assertEquals(State.ACTIVE, project.state(commitment))
        assertEquals(1L, project.snapshot.available(slot, 5, 100, 5))
        assertTrue(project.snapshot[hold] is Uses)
    }

    @Test
    fun compoundSwapPassesStandingGuardThatWouldRejectEitherStepAlone() {
        val project = Project()
        val owner = project.actor("owner")
        val a = project.element("box A", Box(0, 0, 10, 2))
        val b = project.element("box B", Box(0, 5, 10, 7))
        val disjoint = project.proposition("A and B do not overlap", query = clear(a, b))
        owner.precondition(disjoint, 1).admitted()

        assertEquals(Clause.GUARD, owner.set(a, Box(0, 5, 10, 7), 2).refusal().clause)

        val (_, outcome) = owner.transact("swap-boxes", now = 3) {
            write(a) { (it as Subject).with(Box(0, 5, 10, 7)) }
            write(b) { (it as Subject).with(Box(0, 0, 10, 2)) }
        }
        outcome.admitted()
        assertEquals(Box(0, 5, 10, 7), project.extent(a).box())
        assertEquals(Box(0, 0, 10, 2), project.extent(b).box())
    }

    @Test
    fun orElseRollsBackFailedBranchAndCommitsFallback() {
        val project = Project()
        val primary = project.engine.add(Resource("primary", 1, project.scope), 0).admitted()
        val backup = project.engine.add(Resource("backup", 1, project.scope), 0).admitted()
        val holder = project.actor("holder", ActorRole.AGENT, budget = mapOf(primary to 1))
        val worker = project.actor("worker", ActorRole.AGENT, budget = mapOf(primary to 1, backup to 1))
        val heldTask = task(project, holder)
        holder.reserve(heldTask, primary, 1, 0, 100, 1).admitted()

        val marker = project.element("marker", 0, Files, "Subject")
        val work = task(project, worker)

        val (chosen, outcome) = worker.transact("pick-slot", now = 2) {
            orElse(
                {
                    write(marker) { (it as Subject).with(99) }
                    guard(available(primary, 2, 100) >= 1)
                    reserve(work, primary, 1, 2, 100)
                    primary
                },
                {
                    guard(available(backup, 2, 100) >= 1)
                    reserve(work, backup, 1, 2, 100)
                    backup
                },
            )
        }
        outcome.admitted()
        assertEquals(backup, chosen)
        assertEquals(0, project.extent(marker).asInt())
        assertEquals(0L, project.snapshot.available(primary, 2, 100, 2))
        assertEquals(0L, project.snapshot.available(backup, 2, 100, 2))
    }

    @Test
    fun transactionCannotForgeVerbalElementAlongsideValidVerb() {
        val project = Project()
        val actor = project.actor("actor")
        val existing = task(project, actor)

        val (result, outcome) = actor.transact("mixed-forge", now = 2) {
            commit(existing)
            write(existing) { (it as Commits).copy(state = State.DISCHARGED) }
        }
        assertNull(result)
        assertEquals(Clause.VALIDITY, outcome.refusal().clause)
        assertEquals(State.PROPOSED, project.state(existing))
    }

    @Test
    fun commitmentInitializationRecordsConditionReadsAgainstConcurrentWrites() {
        val project = Project()
        val owner = project.actor("owner")
        val target = project.element("target", 10, Files, "Subject")
        val prop = project.proposition("target stays below 20", query = QueryExpr.Rule("below", listOf(target), mapOf("value" to "20")))
        val c = owner.propose(Terms(debtor = owner.actor, creditor = owner.actor, consequent = prop, temporal = Temporal.MAINTAIN), 1).admitted()

        val base = project.snapshot
        owner.set(target, 15, 2).admitted()

        val stale = project.graph.store.submit(
            Submission(owner.actor, owner.grant, 3, { view -> owner.buildCommit(view, c) }, base = base),
        )
        assertEquals(Clause.FRESHNESS, stale.refusal().clause)
        assertEquals(target, stale.refusal().predicate)
    }

    @Test
    fun awaitWakesOnlyWhenReadPredicateOrDependentChanges() = runTest {
        val project = Project()
        val (flag, _) = project.flag("ready")
        val unrelated = project.element("unrelated", 0, Files, "Subject")
        var evaluations = 0

        val waiter = async {
            project.graph.store.await(now = { 10L }) {
                evaluations++
                guard(get<Subject>(flag).extent == json(true))
                snapshot.revision
            }
        }
        yield()
        assertEquals(1, evaluations)

        project.engine.set(unrelated, 1, 2).admitted()
        project.engine.set(unrelated, 2, 3).admitted()
        yield()
        assertEquals(1, evaluations)

        project.engine.set(flag, true, 4).admitted()
        val rev = waiter.await()
        assertEquals(project.snapshot.revision, rev)
        assertEquals(2, evaluations)
    }

    @Test
    fun awaitWakesOnDependentAttachmentAndEscrowRelease() = runTest {
        val project = Project()
        val slot = project.engine.add(Resource("gpu", 1, project.scope), 0).admitted()
        val holder = project.actor("holder", ActorRole.AGENT, budget = mapOf(slot to 1))
        val waiterActor = project.actor("waiter", ActorRole.AGENT, budget = mapOf(slot to 1))
        val heldTask = task(project, holder)
        holder.reserve(heldTask, slot, 1, 0, 100, 1).admitted()
        val waitingTask = task(project, waiterActor)

        val claimed = async {
            waiterActor.transactAwaiting("wait-for-gpu", now = { 5L }) {
                guard(available(slot, 5, 100) >= 1)
                commit(waitingTask)
                reserve(waitingTask, slot, 1, 5, 100)
            }
        }
        yield()
        assertEquals(State.PROPOSED, project.state(waitingTask))

        holder.cancel(heldTask, "done early", 4).admitted()
        val (holdId, outcome) = claimed.await()
        outcome.admitted()
        assertTrue(project.snapshot[holdId!!] is Uses)
        assertEquals(State.ACTIVE, project.state(waitingTask))
        assertEquals(0L, project.snapshot.available(slot, 5, 100, 5))
    }

    @Test
    fun orElseAwaitingWakesWhenEitherBranchPredicateChanges() = runTest {
        val project = Project()
        val (left, _) = project.flag("left")
        val (right, _) = project.flag("right")

        val chosen = async {
            project.graph.store.await(now = { 1L }) {
                orElse(
                    {
                        guard(get<Subject>(left).extent == json(true))
                        "left"
                    },
                    {
                        guard(get<Subject>(right).extent == json(true))
                        "right"
                    },
                )
            }
        }
        yield()
        project.engine.set(right, true, 2).admitted()
        assertEquals("right", chosen.await())
    }

    @Test
    fun emptyReadSetRetryFailsFastAndCancelledWaitCleansUp() = runTest {
        val project = Project()
        assertFailsWith<IllegalStateException> {
            project.graph.store.await(now = { 1L }) { retry() }
        }

        val (flag, _) = project.flag("never")
        val job = launch {
            project.graph.store.await(now = { 1L }) {
                guard(get<Subject>(flag).extent == json(true))
            }
        }
        yield()
        job.cancelAndJoin()
        project.engine.set(flag, true, 2).admitted()
        assertEquals(json(true), project.extent(flag))
    }
}
