package dev.shibasis.reaktor.work.graph

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybookTest {
    private val roles = mapOf("builder" to ActorRole.AGENT, "checker" to ActorRole.SERVICE, "reviewer" to ActorRole.PERSON)
    private val build = PlaybookStep("build", PlaybookAction.Agent("compile"), "builder", "reviewer", signals = setOf("changed"))
    private val check = PlaybookStep("check", PlaybookAction.Check("unit"), "checker", "reviewer", PlaybookNeed.At("build"))
    private val review = PlaybookStep("review", PlaybookAction.Review("inspect"), "builder", "reviewer", PlaybookNeed.At("check"))
    private val good = PlaybookReceipt("evidence", true)

    private fun bind(vararg steps: PlaybookStep, cycles: List<PlaybookCycles> = emptyList()): PlaybookRun =
        PlaybookRun.instantiate(WorkGraph(), Playbook("example", roles, steps.toList(), cycles = cycles), emptyMap(), 1)

    @Test
    fun aStepOnlyAcceptsItsOwnFreshExecutionReceipt() {
        val run = bind(build)
        val goal = run.state("build").terms.consequent
        val query = (run.snapshot()[goal] as Proposition).query as QueryExpr.Attested
        assertTrue(query.requireFresh)
        run.party("checker").attest(query.proposition, "wrong step", Truth.HOLDS, 2).second.playbookAdmitted()
        assertEquals(State.ACTIVE, run.state("build").state)
        run.report("build", good, 3)
        assertEquals(State.DISCHARGED, run.state("build").state)
        val builder = run.party("builder").actor
        val receipt = run.snapshot().all<Attests>().single {
            it.second.proposition == query.proposition && it.second.verifier == builder
        }.second
        assertEquals(Independence.SELF, receipt.independence)
        val subject = run.snapshot().all<Subject>().single { it.second.name == good.id }.first
        run.graph.engine.write(subject, 4) { (it as Subject).copy(name = "changed") }.playbookAdmitted()
        assertEquals(Truth.UNKNOWN, run.graph.store.view(4).truth(goal))
        assertNull(run.receipt("build"))
    }

    @Test
    fun restoringAPlaybookNeverTurnsAnUnrelatedReportIntoProof() {
        val run = bind(build)
        val goal = run.state("build").terms.consequent
        val query = (run.snapshot()[goal] as Proposition).query as QueryExpr.Attested
        run.party("checker").attest(query.proposition, "unrelated", Truth.HOLDS, 2).second.playbookAdmitted()
        val persisted = Json.encodeToString(PlaybookCheckpoint.serializer(), run.checkpoint())
        val restored = PlaybookRun.restore(Json.decodeFromString(PlaybookCheckpoint.serializer(), persisted))
        assertEquals(State.ACTIVE, restored.state("build").state)
        assertNull(restored.receipt("build"))
        restored.report("build", good, 3)
        val replay = PlaybookRun.restore(restored.checkpoint())
        assertEquals(good, replay.receipt("build"))
        assertEquals(State.DISCHARGED, replay.state("build").state)
    }

    @Test
    fun unreadyStepsNeverCallWorkAndBindingsCarryParameters() = runTest {
        val parameters = mapOf("revision" to JsonPrimitive("c0"))
        val graph = WorkGraph()
        val run = PlaybookRun.instantiate(graph, Playbook("example", roles, listOf(check, build), parameters.keys), parameters, 1)
        val invoked = mutableListOf<String>()
        val work = PlaybookWork {
            assertEquals(parameters, it.parameters)
            assertEquals(run.commitment(it.step.key), it.commitment)
            invoked += it.step.key
            good
        }
        assertFailsWith<IllegalArgumentException> { run.execute("check", { 2 }, work) }
        run.execute("build", { 3 }, work)
        run.execute("check", { 4 }, work)
        assertEquals(listOf("build", "check"), invoked)
        assertEquals(good, run.receipt("check"))
        assertTrue(run.finished())
        val evidence = assertNotNull(run.snapshot().all<Subject>().firstOrNull { it.second.name == good.id })
        assertEquals(Modality.REALISED, evidence.second.modality)
    }

    @Test
    fun invalidTemplatesLeaveTheStoreAlone() {
        val graph = WorkGraph()
        val revision = graph.store.snapshot().revision
        val cyclic = build.copy(needs = PlaybookNeed.At("check"))
        val serviceApproval = review.copy(creditor = "checker", needs = null)
        val selfApproval = review.copy(debtor = "reviewer", needs = null)
        for (steps in listOf(listOf(cyclic, check), listOf(check), listOf(build, build), listOf(serviceApproval), listOf(selfApproval))) {
            assertFailsWith<IllegalArgumentException> {
                PlaybookRun.instantiate(graph, Playbook("example", roles, steps), emptyMap(), 1)
            }
            assertEquals(revision, graph.store.snapshot().revision)
        }
    }

    @Test
    fun branchesWithoutTheirSignalReleaseAfterPredecessorsSettle() {
        val run = bind(build, check.copy(needs = PlaybookNeed.Signal("build", "changed")))
        assertEquals(emptySet(), run.skipUnavailable(2))
        assertFailsWith<IllegalArgumentException> { run.report("build", good.copy(signals = setOf("unlisted")), 2) }
        run.report("build", good, 2)
        assertEquals(setOf("check"), run.skipUnavailable(3))
        assertEquals(State.RELEASED, run.state("check").state)
    }

    @Test
    fun aReviewNeedsTheCreditorAndRejectionNeedsDefects() {
        val run = bind(review.copy(needs = null), cycles = listOf(PlaybookCycles("repairs", 1, "reviewer")))
        run.report("review", good.copy(success = false), 2)
        assertFailsWith<IllegalArgumentException> { run.decide("review", run.party("builder"), Stance.REJECT, 3, listOf("defect")) }
        assertFailsWith<IllegalArgumentException> { run.decide("review", run.party("reviewer"), Stance.REJECT, 3) }
        assertFailsWith<Refusal> { run.decide("review", run.party("reviewer"), Stance.ADOPT, 3) }
        assertIs<Outcome.Admitted>(run.reserveCycle("repairs", "review", 3))
        run.decide("review", run.party("reviewer"), Stance.REJECT, 4, listOf("defect"))
        assertIs<Outcome.Refused>(run.reserveCycle("repairs", "review", 5))
        run.report("review", good, 6)
        run.decide("review", run.party("reviewer"), Stance.ADOPT, 7)
        assertEquals(State.DISCHARGED, run.state("review").state)
    }

    @Test
    fun onlyOneRepairCanExecuteAfterTheInitialAttempt() = runTest {
        val run = bind(build, cycles = listOf(PlaybookCycles("repairs", 1, "reviewer")))
        val repair = build.copy(key = "repair", needs = PlaybookNeed.At("build"), cycle = "repairs")
        assertFailsWith<IllegalArgumentException> { run.extend(listOf(repair), 2) }
        run.report("build", good, 3)
        run.extend(listOf(repair), 4)
        assertFailsWith<IllegalArgumentException> { run.report("repair", good, 5) }
        var calls = 0
        val work = PlaybookWork { calls++; good }
        run.execute("repair", { 6 }, work)
        run.extend(listOf(repair.copy(key = "repair-again", needs = PlaybookNeed.At("repair"))), 7)
        assertFailsWith<Refusal> { run.execute("repair-again", { 8 }, work) }
        assertEquals(1, calls)
    }

    @Test
    fun revokedDebtorCannotInvokeOrReport() {
        val run = bind(build)
        assertFailsWith<IllegalArgumentException> { run.invocation("build", NEVER) }
        run.graph.engine.revoke(run.party("builder").grant, 2).playbookAdmitted()
        assertFailsWith<IllegalArgumentException> { run.invocation("build", 3) }
        assertFailsWith<IllegalArgumentException> { run.report("build", good, 3) }
        assertNull(run.receipt("build"))
    }

    @Test
    fun aJoinWakesOnlyWhenAllDelegatesHaveDischarged() = runTest {
        val second = build.copy(key = "second", delegate = true)
        val join = check.copy(needs = PlaybookNeed.All(listOf(PlaybookNeed.At("build"), PlaybookNeed.At("second"))))
        val run = bind(build.copy(delegate = true), second, join)
        assertEquals(run.state("build").parent, run.state("second").parent)
        run.report("build", good, 2)
        assertEquals(listOf("second"), run.ready().map(PlaybookStep::key))
        run.report("second", good, 3)
        assertEquals(listOf("check"), run.awaitReady().map(PlaybookStep::key))
        assertEquals(State.DISCHARGED, (run.snapshot()[requireNotNull(run.state("build").parent)] as Commits).state)
    }

    @Test
    fun aWatchWakesWhenTheCreditorSettlesAnEarlierReview() = runTest {
        val approval = review.copy(needs = null, action = PlaybookAction.Gate("approve"))
        val run = bind(approval, check.copy(needs = PlaybookNeed.At("review")))
        assertFailsWith<IllegalArgumentException> { run.invocation("review", 2) }
        run.report("review", good, 2)
        val waiting = async { run.awaitReady() }
        yield()
        assertTrue(!waiting.isCompleted)
        run.decide("review", run.party("reviewer"), Stance.ADOPT, 3)
        assertEquals(listOf("check"), waiting.await().map(PlaybookStep::key))
    }

    @Test
    fun forksKeepTheEarlierReceiptsAndGiveLaterStepsNewCommitments() {
        val run = bind(build, check, review)
        run.report("build", good, 2)
        val past = run.snapshot()
        run.report("check", good, 3)
        val laterDigest = run.snapshot().digest()
        val fork = run.fork("fix", past, 4)
        assertNotEquals(run.scope, fork.scope)
        assertEquals(run.commitment("build"), fork.commitment("build"))
        assertNotEquals(run.commitment("check"), fork.commitment("check"))
        assertEquals(good, fork.receipt("build"))
        assertNull(fork.receipt("check"))
        assertEquals(listOf("check"), fork.ready().map(PlaybookStep::key))
        fork.report("check", good, 5)
        assertEquals(laterDigest, run.snapshot().digest())
        val checkpoint = Json.decodeFromString<PlaybookCheckpoint>(Json.encodeToString(fork.checkpoint()))
        assertEquals(fork.snapshot().digest(), PlaybookRun.restore(checkpoint).snapshot().digest())
    }
}
