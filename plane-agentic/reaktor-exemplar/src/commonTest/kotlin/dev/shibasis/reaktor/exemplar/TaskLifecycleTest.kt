package dev.shibasis.reaktor.exemplar

import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.exemplar.store.TaskLedger
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TaskLifecycleTest {
    @Test
    fun lifecycleExplorationShortestPathsAndTlaAreSound() {
        val exploration = TaskLifecycle.assertValid()
        val toDone = requireNotNull(exploration.shortestPath(TaskPhase.Done))
        assertEquals(
            listOf(TaskLifecycle.start, TaskLifecycle.submit, TaskLifecycle.review),
            toDone.map { it.move },
        )

        val spec = TaskLifecycle.tla(module = "TaskLifecycleSpec")
        assertTrue(spec.contains("---- MODULE TaskLifecycleSpec ----"))
        assertTrue(spec.contains("WF_state(Escalate)"))
        assertTrue(spec.contains("Step(from, to)"))
    }

    @Test
    fun ledgerInstallsMachineInV3StoreAndEnforcesTransitionsWithLaw() {
        val ledger = TaskLedger()
        assertEquals(TaskLifecycle.table, Table.read(ledger.store.snapshot(), ledger.machineScope))

        val (_, badStart) = ledger.registerTask(initialPhase = TaskPhase.Done, now = 1L)
        assertEquals(Clause.VALIDITY, assertIs<Outcome.Refused>(badStart).witness.clause)

        val (taskId, registered) = ledger.registerTask(initialPhase = TaskPhase.Backlog, now = 2L)
        assertIs<Outcome.Admitted>(registered)
        assertEquals(TaskPhase.Backlog, ledger.phase(taskId))

        val illegalSkip = ledger.applyMove(taskId, TaskLifecycle.submit, TaskPhase.InReview, now = 3L)
        assertEquals(Clause.VALIDITY, assertIs<Outcome.Refused>(illegalSkip).witness.clause)

        assertIs<Outcome.Admitted>(ledger.applyMove(taskId, TaskLifecycle.start, TaskPhase.Active, now = 4L))
        assertIs<Outcome.Admitted>(ledger.applyMove(taskId, TaskLifecycle.submit, TaskPhase.InReview, now = 5L))
        assertIs<Outcome.Admitted>(ledger.applyMove(taskId, TaskLifecycle.review, TaskPhase.Done, now = 6L))
        assertEquals(TaskPhase.Done, ledger.phase(taskId))
    }
}
