package dev.shibasis.reaktor.exemplar

import dev.shibasis.reaktor.actor.findActorPortCycles
import dev.shibasis.reaktor.core.state.Loadable
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.exemplar.model.BoardIntent
import dev.shibasis.reaktor.exemplar.model.BoardOverlay
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.exemplar.model.TaskFilter
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.model.TaskPhase
import dev.shibasis.reaktor.exemplar.model.TaskPriority
import dev.shibasis.reaktor.exemplar.runtime.TaskSyncCommand
import dev.shibasis.reaktor.exemplar.runtime.startAppGraphs
import dev.shibasis.reaktor.graph.core.Placement
import dev.shibasis.reaktor.graph.core.shape
import dev.shibasis.reaktor.graph.core.wiringReport
import dev.shibasis.reaktor.graph.navigation.routeFor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalCoroutinesApi::class)
class ExemplarEndToEndTest {
    @Test
    fun fullStackGraphExercisesSubgraphsRoutesLedgerActorStateMachineAndSpans() = runTest {
        val app = startAppGraphs(
            database = MemoryObjectDatabase(),
            placement = Placement.FullStack,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        try {
            val interactor = requireNotNull(app.interactor)
            val syncActor = requireNotNull(app.syncActor)
            val ledger = requireNotNull(app.ledger)

            assertTrue(app.root.wiringReport().isFullyWired)
            assertTrue(app.root.findActorPortCycles().isEmpty())
            assertEquals("task-1", app.root.routeFor("/tasks/task-1")?.params?.get("id"))
            assertNotNull(app.root.shape().nodes.firstOrNull { it.attributes["machine"] == "TaskLifecycle" })

            interactor.start()
            advanceUntilIdle()
            assertEquals(emptyList(), assertIs<Loadable.Ready<List<Task>>>(interactor.state.value.content).value)

            interactor.dispatch(BoardIntent.OpenComposer)
            assertEquals(BoardOverlay.Composer, interactor.state.value.overlay)
            interactor.dispatch(BoardIntent.CreateTask("Ship exemplar", "Fractal full-stack graph", TaskPriority.High))
            advanceUntilIdle()

            val created = interactor.state.value.allTasks.single()
            assertEquals(TaskPhase.Backlog, created.phase)
            assertTrue(ledger.store.snapshot().revision > 0)

            interactor.dispatch(BoardIntent.TransitionTask(created.id, TaskLifecycle.submit.name))
            advanceUntilIdle()
            assertEquals(TaskPhase.Backlog, interactor.state.value.allTasks.single().phase)
            assertTrue(interactor.state.value.notice.orEmpty().contains("TaskLifecycle"))

            interactor.dispatch(BoardIntent.TransitionTask(created.id, TaskLifecycle.start.name))
            advanceUntilIdle()
            interactor.dispatch(BoardIntent.TransitionTask(created.id, TaskLifecycle.submit.name))
            advanceUntilIdle()
            assertEquals(TaskPhase.InReview, interactor.state.value.allTasks.single().phase)

            interactor.dispatch(BoardIntent.SelectFilter(TaskFilter.InReview))
            assertEquals(1, interactor.state.value.visibleTasks.size)

            syncActor.send(TaskSyncCommand.ArmReviewEscalation(created.id, after = 24.hours))
            advanceTimeBy(24.hours)
            advanceUntilIdle()
            assertEquals(TaskPhase.Blocked, interactor.state.value.allTasks.single().phase)

            interactor.dispatch(BoardIntent.RequestArchive(created.id))
            assertIs<BoardOverlay.ConfirmArchive>(interactor.state.value.overlay)
            interactor.dispatch(BoardIntent.ConfirmArchive(created.id))
            advanceUntilIdle()
            assertEquals(emptyList(), interactor.state.value.allTasks)
            assertTrue(app.spans.snapshot().isNotEmpty())
        } finally {
            app.close()
        }
    }

    @Test
    fun clientPlacementSkipsServerNodesAndWiresRemoteContract() = runTest {
        val app = startAppGraphs(
            database = null,
            placement = Placement.Client,
            remoteBaseUrl = "https://tasks.example.test",
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        try {
            assertNull(app.ledger)
            assertNotNull(app.syncActor)
            assertNotNull(app.interactor)
            assertTrue(app.root.wiringReport().isFullyWired)
            assertNotNull(app.root.routeFor("/tasks"))
        } finally {
            app.close()
        }
    }
}
