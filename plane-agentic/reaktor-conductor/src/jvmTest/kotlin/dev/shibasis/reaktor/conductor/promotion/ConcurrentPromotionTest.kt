package dev.shibasis.reaktor.conductor.promotion

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ConcurrentPromotionTest {
    @Test
    fun concurrentObservationsPreserveEveryDistinctRun() {
        val workers = 4
        val runsPerWorker = 12
        val runCount = workers * runsPerWorker
        val promoter = WorkflowPromoter(PromotionPolicy(minObservations = runCount, minSteps = 1))
        val step = ObservedStep("check", "check", emptyList(), 0, "sha256:" + "0".repeat(64))
        val start = CyclicBarrier(workers)

        Executors.newFixedThreadPool(workers).use { pool ->
            val jobs = List(workers) { lane ->
                pool.submit {
                    start.await(10, TimeUnit.SECONDS)
                    repeat(runsPerWorker) { run ->
                        promoter.observe(WorkflowObservation("verify", "$lane-$run", listOf(step), emptyList(), 1L))
                    }
                }
            }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        }

        val promoted = assertNotNull(promoter.activeWorkflow("verify"))
        assertEquals(PromotionPhase.Promoted, promoter.phaseOf("verify"))
        assertEquals(runCount, promoted.verifiedObservationCount)
        assertEquals(1, promoted.version)
    }
}
