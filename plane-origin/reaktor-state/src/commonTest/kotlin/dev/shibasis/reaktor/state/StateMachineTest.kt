package dev.shibasis.reaktor.state

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private enum class DeployStage {
    Locked,
    Ready,
    Promoting,
    Unknown,
    Soaking,
    Approved,
    Halted,
    RolledBack,
}

private object DeployMachine : StateMachine<DeployStage>(
    states = DeployStage.entries,
    entry = setOf(DeployStage.Locked, DeployStage.Ready),
    finals = setOf(DeployStage.RolledBack),
    inFlight = setOf(DeployStage.Promoting, DeployStage.Unknown),
    name = "DeployMachine",
) {
    val grant by move(DeployStage.Locked, into = DeployStage.Ready)
    val promote by move(DeployStage.Ready, into = DeployStage.Promoting)
    val finish by move(DeployStage.Promoting, into = setOf(DeployStage.Soaking, DeployStage.Approved))
    val lose by move(DeployStage.Promoting, into = DeployStage.Unknown, after = 30.minutes)
    val reconcile by move(
        DeployStage.Unknown,
        into = setOf(DeployStage.Soaking, DeployStage.Approved, DeployStage.Ready, DeployStage.Halted),
        after = 5.minutes,
    )
    val soak by move(DeployStage.Soaking, into = DeployStage.Approved, after = 60.minutes)
    val halt by move(setOf(DeployStage.Promoting, DeployStage.Soaking), into = DeployStage.Halted)
    val resume by move(DeployStage.Halted, into = DeployStage.Ready)
    val rollBack by move(setOf(DeployStage.Approved, DeployStage.Halted), into = DeployStage.RolledBack)
}

private enum class DoorState {
    Closed,
    Open,
    Locked,
}

private object DoorMachine : StateMachine<DoorState>(
    states = DoorState.entries,
    entry = setOf(DoorState.Closed),
    name = "DoorMachine",
) {
    val toggle by move(DoorState.Closed to DoorState.Open, DoorState.Open to DoorState.Closed)
    val lock by move(DoorState.Closed, into = DoorState.Locked)
    val unlock by move(DoorState.Locked, into = DoorState.Closed)
}

private enum class WideState {
    S00,
    S01,
    S02,
    S03,
    S04,
    S05,
    S06,
    S07,
    S08,
    S09,
    S10,
    S11,
    S12,
    S13,
    S14,
    S15,
    S16,
    S17,
    S18,
    S19,
    S20,
    S21,
    S22,
    S23,
    S24,
    S25,
    S26,
    S27,
    S28,
    S29,
    S30,
    S31,
    S32,
    S33,
    S34,
    S35,
}

private object WideMachine : StateMachine<WideState>(
    states = WideState.entries,
    entry = setOf(WideState.S00),
    finals = setOf(WideState.S35),
    name = "WideMachine",
) {
    val jump by move(WideState.S00, into = setOf(WideState.S33, WideState.S35))
    val finish by move(WideState.S33, into = WideState.S35)
}

private class TestWorkspace(val store: Store) {
    val scope: WorkId = store.allocate()

    init {
        val outcome = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = 0L,
                change = { Patch("setup", mapOf(scope to Scope("test", ROOT))) },
            ),
        )
        check(outcome is Outcome.Admitted)
    }

    fun submit(now: Long, change: (View) -> Patch): Outcome = store.submit(
        Submission(
            actor = Store.ENGINE,
            grant = Store.ENGINE_GRANT,
            now = now,
            change = change,
        ),
    )

    fun stateSubject(name: String): Subject = Subject(Kind.STATE, name, Files, "Subject", null, scope)
}

class StateMachineTest {
    @Test
    fun typedAndIntTableMovesWorkWithoutIllegalTransitions() {
        assertEquals(DeployStage.Promoting, DeployMachine.next(DeployStage.Ready, DeployMachine.promote))
        assertNull(DeployMachine.next(DeployStage.Locked, DeployMachine.promote))
        assertEquals(
            DeployStage.Soaking,
            DeployMachine.next(DeployStage.Promoting, DeployMachine.finish, DeployStage.Soaking),
        )
        assertNull(DeployMachine.next(DeployStage.Promoting, DeployMachine.finish, DeployStage.Locked))

        assertEquals(DeployStage.Unknown, DeployMachine.step(DeployStage.Promoting, DeployMachine.lose))
        assertEquals(
            DeployStage.Approved,
            DeployMachine.step(DeployStage.Unknown, DeployMachine.reconcile, DeployStage.Approved),
        )

        val refusal = assertFailsWith<Refusal> {
            DeployMachine.step(DeployStage.Locked, DeployMachine.promote)
        }
        assertEquals(Clause.VALIDITY, refusal.witness.clause)
        assertTrue(refusal.witness.reason.contains("DeployMachine"))
        assertTrue(refusal.witness.reason.contains("promote"))

        assertTrue(DeployMachine.allows(DeployStage.Halted, DeployStage.Ready))
        assertFalse(DeployMachine.allows(DeployStage.Locked, DeployStage.Approved))
        assertEquals(DeployMachine.promote, DeployMachine.move("promote"))
        assertNull(DeployMachine.move("missing"))

        val openFromPromoting = DeployMachine.moves(DeployStage.Promoting)
        assertEquals(
            listOf(DeployMachine.finish, DeployMachine.lose, DeployMachine.halt),
            openFromPromoting,
        )
        assertTrue(openFromPromoting === DeployMachine.moves(DeployStage.Promoting))

        assertEquals(DoorState.Open, DoorMachine.step(DoorState.Closed, DoorMachine.toggle))
        assertEquals(DoorState.Closed, DoorMachine.step(DoorState.Open, DoorMachine.toggle))
    }

    @Test
    fun multiWordBitmasksWorkPastThirtyTwoStates() {
        assertEquals(2, WideMachine.table.words)
        assertTrue(WideMachine.allows(WideState.S00, WideMachine.jump, WideState.S33))
        assertTrue(WideMachine.allows(WideState.S00, WideMachine.jump, WideState.S35))
        assertFalse(WideMachine.allows(WideState.S00, WideMachine.jump, WideState.S32))
        assertTrue(WideMachine.allows(WideState.S00, WideState.S35))
        assertEquals(WideState.S35, WideMachine.step(WideState.S33, WideMachine.finish))
    }

    @Test
    fun compilerRefusesInvalidDeclarations() {
        assertFailsWith<IllegalArgumentException> {
            val bad = object : StateMachine<DoorState>(
                states = DoorState.entries,
                entry = setOf(DoorState.Closed),
                inFlight = setOf(DoorState.Open),
                name = "UntimedInFlight",
            ) {
                val open by move(DoorState.Closed, into = DoorState.Open)
                val close by move(DoorState.Open, into = DoorState.Closed)
            }
            bad.table
        }

        assertFailsWith<IllegalArgumentException> {
            val bad = object : StateMachine<DoorState>(
                states = DoorState.entries,
                entry = setOf(DoorState.Closed),
                finals = setOf(DoorState.Locked),
                name = "FinalWithExit",
            ) {
                val lock by move(DoorState.Closed, into = DoorState.Locked)
                val unlock by move(DoorState.Locked, into = DoorState.Closed)
            }
            bad.table
        }

        assertFailsWith<IllegalArgumentException> {
            val bad = object : StateMachine<DoorState>(
                states = DoorState.entries,
                entry = setOf(DoorState.Closed),
                name = "AmbiguousMoveTo",
            ) {
                val branch by move(DoorState.Closed to DoorState.Open, DoorState.Closed to DoorState.Locked)
            }
            bad.table
        }

        assertFailsWith<IllegalStateException> {
            val bad = object : StateMachine<DoorState>(
                states = DoorState.entries,
                entry = setOf(DoorState.Closed),
                name = "LateRegistration",
            ) {
                val open by move(DoorState.Closed, into = DoorState.Open)

                init {
                    table
                }

                val late by move(DoorState.Open, into = DoorState.Closed)
            }
            bad.late
        }
    }

    @Test
    fun explorationFindsShortestPathsAndCatchesPlantedFaults() {
        val valid = DeployMachine.assertValid()
        assertTrue(valid.isValid)
        val toRolledBack = requireNotNull(valid.shortestPath(DeployStage.RolledBack))
        assertEquals(3, toRolledBack.size)
        assertEquals(DeployStage.Ready, toRolledBack.first().from)
        assertEquals(DeployStage.RolledBack, toRolledBack.last().to)

        val broken = object : StateMachine<DoorState>(
            states = DoorState.entries,
            entry = setOf(DoorState.Closed),
            name = "BrokenDoor",
        ) {
            val open by move(DoorState.Closed, into = DoorState.Open)
        }
        val report = broken.explore()
        assertFalse(report.isValid)
        assertEquals(setOf(DoorState.Locked), report.unreachable)
        assertEquals(setOf(DoorState.Open), report.sinks)
        assertFailsWith<IllegalStateException> { broken.assertValid() }
    }

    @Test
    fun tlaGenerationIncludesStepEdgesAndWeakFairnessForTimedMoves() {
        val spec = DeployMachine.tla(module = "DeploySpec")
        assertTrue(spec.contains("---- MODULE DeploySpec ----"))
        assertTrue(spec.contains("TypeOK == state \\in States"))
        assertTrue(spec.contains("Step(from, to) == state = from /\\ <<from, to>> \\in Edges /\\ state' = to"))
        assertTrue(spec.contains("WF_state(Lose)"))
        assertTrue(spec.contains("WF_state(Reconcile)"))
        assertTrue(spec.contains("WF_state(Soak)"))
        assertFalse(spec.contains("WF_state(Promote)"))
    }

    @Test
    fun v3FragmentAndTableReadSatisfyBothRoundTripLaws() {
        val journal = MemoryJournal()
        val store = Store(journal = journal)
        val workspace = TestWorkspace(store)

        val fragment = DeployMachine.fragment(workspace.scope, store::allocate)
        val admitted = workspace.submit(1) { Patch("install-machine", fragment.toWriteMap()) }
        assertIs<Outcome.Admitted>(admitted)

        val readTable = Table.read(store.snapshot(), fragment.machine)
        assertEquals(DeployMachine.table, readTable)

        val serialized = WorkGraphJson.encodeToString(
            ListSerializer(JournalEntry.serializer()),
            journal.entries(),
        )
        val replayed = Store.replay(
            WorkGraphJson.decodeFromString(ListSerializer(JournalEntry.serializer()), serialized),
        )
        assertEquals(DeployMachine.table, Table.read(replayed, fragment.machine))
    }

    @Test
    fun branchChoiceOverloadRestrictsTargetsPerSourceState() {
        val branchMachine = object : StateMachine<DoorState>(
            states = DoorState.entries,
            entry = setOf(DoorState.Closed),
            finals = setOf(DoorState.Locked),
        ) {
            val stepForward by choice(
                DoorState.Closed to setOf(DoorState.Closed, DoorState.Open),
                DoorState.Open to setOf(DoorState.Open, DoorState.Locked),
            )
        }
        branchMachine.assertValid()
        assertTrue(branchMachine.allows(DoorState.Closed, branchMachine.stepForward, DoorState.Open))
        assertFalse(branchMachine.allows(DoorState.Closed, branchMachine.stepForward, DoorState.Locked))
        assertTrue(branchMachine.allows(DoorState.Open, branchMachine.stepForward, DoorState.Locked))
        assertFalse(branchMachine.allows(DoorState.Open, branchMachine.stepForward, DoorState.Closed))
    }

    @Test
    fun storeLawEnforcesMachineAndDriftReportsWithoutRefusing() {
        val stateExtractor: (Element) -> DoorState? = { element ->
            (element as? Subject)?.let { subject ->
                DoorState.entries.firstOrNull { it.name == subject.name }
            }
        }

        val enforcedStore = Store(laws = listOf(DoorMachine.law(stateExtractor)))
        val enforced = TestWorkspace(enforcedStore)
        val doorId = enforcedStore.allocate()

        val badStart = enforced.submit(1) {
            Patch("init", mapOf(doorId to enforced.stateSubject(DoorState.Open.name)))
        }
        assertEquals(Clause.VALIDITY, assertIs<Outcome.Refused>(badStart).witness.clause)

        assertIs<Outcome.Admitted>(
            enforced.submit(2) {
                Patch("init", mapOf(doorId to enforced.stateSubject(DoorState.Closed.name)))
            },
        )
        assertIs<Outcome.Admitted>(
            enforced.submit(3) { view ->
                val current = view.get<Subject>(doorId)
                Patch("toggle", mapOf(doorId to current.copy(name = DoorState.Open.name)))
            },
        )
        val illegalLock = enforced.submit(4) { view ->
            val current = view.get<Subject>(doorId)
            Patch("lock", mapOf(doorId to current.copy(name = DoorState.Locked.name)))
        }
        assertEquals(Clause.VALIDITY, assertIs<Outcome.Refused>(illegalLock).witness.clause)

        val drifts = mutableListOf<DriftFinding<DoorState>>()
        val shadowStore = Store()
        shadowStore.listen(DoorMachine.drift(stateExtractor, report = drifts::add))
        val shadow = TestWorkspace(shadowStore)
        val shadowDoor = shadowStore.allocate()

        assertIs<Outcome.Admitted>(
            shadow.submit(1) {
                Patch("init", mapOf(shadowDoor to shadow.stateSubject(DoorState.Open.name)))
            },
        )
        assertIs<Outcome.Admitted>(
            shadow.submit(2) { view ->
                val current = view.get<Subject>(shadowDoor)
                Patch("lock", mapOf(shadowDoor to current.copy(name = DoorState.Locked.name)))
            },
        )
        assertEquals(1, drifts.size)
        assertEquals(DoorState.Open, drifts.single().from)
        assertEquals(DoorState.Locked, drifts.single().to)
        assertEquals(DoorMachine.lock, drifts.single().move)
    }

    @Test
    fun timedMoveRejectsNonPositiveDelay() {
        assertFailsWith<IllegalArgumentException> {
            val bad = object : StateMachine<DoorState>(
                states = DoorState.entries,
                entry = setOf(DoorState.Closed),
            ) {
                val open by move(DoorState.Closed, into = DoorState.Open, after = 0.seconds)
            }
            bad.table
        }
    }
}
