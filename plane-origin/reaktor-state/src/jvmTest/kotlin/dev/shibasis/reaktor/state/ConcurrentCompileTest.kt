package dev.shibasis.reaktor.state

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrentCompileTest {
    @Test
    fun threadsRacingTheFirstAccessShareOneTableAndItsIndexes() {
        repeat(20) {
            val machine = LeaseMachine()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(8)
            val seen = (0 until 8).map {
                pool.submit<Pair<Table, List<Move<LeasePhase>>>> {
                    start.await()
                    machine.table to machine.moves(LeasePhase.Leased)
                }
            }
            start.countDown()
            val results = seen.map { it.get(10, TimeUnit.SECONDS) }
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))

            assertTrue(results.all { it.first === results.first().first }, "one compiled table")
            results.forEach { (_, moves) -> assertEquals(listOf("renew", "release", "lapse"), moves.map { it.name }) }
        }
    }

    @Test
    fun instancesRacingTheSameMoveAgreeOnOneWinner() {
        val machine = LeaseMachine()
        repeat(50) {
            val instance = MachineInstance(machine)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(4)
            val attempts = (0 until 4).map {
                pool.submit<LeasePhase?> {
                    start.await()
                    instance.tryFire(machine.take)
                }
            }
            start.countDown()
            val winners = attempts.mapNotNull { it.get(10, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(listOf(LeasePhase.Leased), winners)
            assertEquals(1L, instance.position.value.taken)
        }
    }
}
