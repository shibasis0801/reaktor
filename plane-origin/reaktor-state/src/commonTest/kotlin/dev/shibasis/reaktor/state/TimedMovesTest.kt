package dev.shibasis.reaktor.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class TimedMovesTest {
    private val lease = LeaseMachine()
    private val settleToIdle = TimedChoice<LeasePhase> { _, _ -> LeasePhase.Idle }

    @Test
    fun aTimedMoveFiresWhenItsDelayElapsesAndNotBefore() = runTest {
        val instance = MachineInstance(lease) { testScheduler.currentTime }
        val fired = mutableListOf<MachinePosition<LeasePhase>>()
        val timers = TimedMoves(instance, backgroundScope, settleToIdle, fired::add)
        runCurrent()
        instance.fire(lease.take)

        advance(30.seconds - 1.milliseconds)
        assertEquals(LeasePhase.Leased, instance.state)

        advance(1.milliseconds)
        assertEquals(LeasePhase.Expired, instance.state)
        assertEquals(listOf(lease.lapse), fired.map { it.by })
        timers.close()
    }

    @Test
    fun aSelfLoopRestartsTheClockForTheNewVisit() = runTest {
        val instance = MachineInstance(lease) { testScheduler.currentTime }
        TimedMoves(instance, backgroundScope, settleToIdle)
        instance.fire(lease.take)
        advance(20.seconds)
        instance.fire(lease.renew)

        advance(20.seconds)
        assertEquals(LeasePhase.Leased, instance.state, "the renewal bought a fresh 30 seconds")

        advance(10.seconds)
        assertEquals(LeasePhase.Expired, instance.state)
    }

    @Test
    fun leavingTheStateFirstDisarmsItsTimer() = runTest {
        val instance = MachineInstance(lease) { testScheduler.currentTime }
        TimedMoves(instance, backgroundScope, settleToIdle)
        instance.fire(lease.take)
        advance(10.seconds)
        instance.fire(lease.release)

        advance(5.minutes)
        assertEquals(LeasePhase.Released, instance.state)
        assertEquals(2L, instance.position.value.taken)
    }

    @Test
    fun timedMovesChainAndATimedChoiceAsksTheHostForItsBranch() = runTest {
        val instance = MachineInstance(lease) { testScheduler.currentTime }
        val asked = mutableListOf<LeasePhase>()
        val choice = TimedChoice<LeasePhase> { move, from ->
            asked += from
            assertEquals(lease.settle, move)
            LeasePhase.Released
        }
        TimedMoves(instance, backgroundScope, choice)
        instance.fire(lease.take)
        advance(30.seconds)
        instance.fire(lease.probe)

        advance(1.minutes)
        assertEquals(LeasePhase.Released, instance.state)
        assertEquals(listOf(LeasePhase.Probing), asked)
    }

    @Test
    fun aMachineWithATimedChoiceRefusesTimersThatCannotChoose() = runTest {
        assertFailsWith<IllegalArgumentException> { TimedMoves(MachineInstance(lease), backgroundScope) }
    }

    @Test
    fun closingStopsEveryTimer() = runTest {
        val instance = MachineInstance(lease) { testScheduler.currentTime }
        val timers = TimedMoves(instance, backgroundScope, settleToIdle)
        instance.fire(lease.take)
        runCurrent()
        timers.close()

        advance(10.minutes)
        assertEquals(LeasePhase.Leased, instance.state)
    }

    @Test
    fun theSoonestTimedMoveIsDue() {
        val timers = TimedMoves(MachineInstance(lease), TestScope(), settleToIdle)
        assertEquals(lease.lapse, timers.due(LeasePhase.Leased))
        assertEquals(lease.settle, timers.due(LeasePhase.Probing))
        assertEquals(null, timers.due(LeasePhase.Idle))
        timers.close()
    }

    private fun TestScope.advance(by: Duration) {
        advanceTimeBy(by)
        runCurrent()
    }
}
