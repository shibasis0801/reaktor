package dev.shibasis.reaktor.actor

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ActorSupervisionTest {
    @Test
    fun aFailedTurnRestartsAFreshIncarnationByDefaultAndTellsTheObserver() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val failures = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { failures += it }
        val key = actorKey<WorkMsg>("restarts-by-default")
        val actor = graph.provides(key) { RecordingActor(it, key) }
        try {
            actor.send(WorkMsg.Note("before"))
            actor.send(WorkMsg.Fail)
            actor.send(WorkMsg.Note("after"))
            advanceUntilIdle()

            assertEquals(1, actor.resets, "Restart, not a silent Resume, is the default")
            assertEquals(listOf("after"), actor.notes)
            assertEquals(1L, actor.incarnation)
            assertEquals(2, actor.starts)
            assertEquals(1L, actor.metrics.restarts)
            assertIs<ActorStatus.Running>(actor.status.value)
            val failure = failures.single()
            assertEquals(ActorPhase.Receive, failure.phase)
            assertEquals(ActorDirective.Restart, failure.directive)
            assertEquals(actor.address, failure.actor)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aFailureThatKeepsRecurringEscalatesOnceTheRestartWindowIsFull() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("restarts-run-out")
        val policy = ActorRestartPolicy(maxRestarts = 2, initialBackoff = 10.milliseconds, maxBackoff = 40.milliseconds)
        val actor = graph.provides(key) { RecordingActor(it, key, policy) }
        try {
            repeat(3) { actor.send(WorkMsg.Fail) }
            advanceUntilIdle()
            assertEquals(2L, actor.metrics.restarts)
            assertIs<ActorStatus.Failed>(actor.status.value)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aFailingPreStartIsSupervisedAndRetriedInsteadOfKillingTheLoop() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val failures = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { failures += it }
        val key = actorKey<WorkMsg>("slow-starter")
        val actor = graph.provides(key) { RecordingActor(it, key, failStarts = 2) }
        try {
            actor.send(WorkMsg.Note("first"))
            advanceUntilIdle()

            assertEquals(3, actor.starts)
            assertEquals(listOf("first"), actor.notes)
            assertIs<ActorStatus.Running>(actor.status.value)
            assertEquals(listOf(ActorPhase.PreStart, ActorPhase.PreStart), failures.map { it.phase })
        } finally {
            graph.close()
        }
    }

    @Test
    fun aPreStartThatNeverSucceedsEscalatesRatherThanLoopingForever() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val key = actorKey<WorkMsg>("never-starts")
        val policy = ActorRestartPolicy(maxRestarts = 3, initialBackoff = Duration.ZERO, maxBackoff = Duration.ZERO)
        val actor = graph.provides(key) { RecordingActor(it, key, policy, failStarts = Int.MAX_VALUE) }
        try {
            advanceUntilIdle()
            assertEquals(4, actor.starts)
            assertIs<ActorStatus.Failed>(actor.status.value)
        } finally {
            graph.close()
        }
    }

    @Test
    fun jitteredBackoffStaysWithinItsSpreadAndUnderTheCap() {
        val policy = ActorRestartPolicy(initialBackoff = 100.milliseconds, maxBackoff = 1.seconds, jitter = 0.25)
        val random = Random(42)
        repeat(500) { sample ->
            val attempt = 1 + sample % 6
            val base = policy.backoffForAttempt(attempt)
            val jittered = policy.jitteredBackoff(attempt, random)
            assertTrue(jittered <= policy.maxBackoff, "attempt $attempt: $jittered over the cap")
            assertTrue(jittered >= base * 0.75, "attempt $attempt: $jittered below the spread of $base")
            assertTrue(jittered <= base * 1.25, "attempt $attempt: $jittered above the spread of $base")
        }
        assertEquals(Duration.ZERO, ActorRestartPolicy.Immediate.jitteredBackoff(3, random))
    }
}
