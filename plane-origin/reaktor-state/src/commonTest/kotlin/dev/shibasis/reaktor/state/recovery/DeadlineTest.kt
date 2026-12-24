package dev.shibasis.reaktor.state.recovery

import dev.shibasis.reaktor.state.LeaseMachine
import dev.shibasis.reaktor.state.LeasePhase
import dev.shibasis.reaktor.state.MachineCheckpoint
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.TimedChoice
import dev.shibasis.reaktor.state.TimedMoves
import dev.shibasis.reaktor.state.runningSubject
import dev.shibasis.reaktor.work.graph.ROOT
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class DeadlineTest {
    private val machine = LeaseMachine()
    private val choose = TimedChoice<LeasePhase> { _, _ -> LeasePhase.Released }

    @Test
    fun checkpointAndReplayCountOnlyTheRemainingTimeOfTheLatestVisit() = runTest {
        val now = { testScheduler.currentTime }
        val live = MachineInstance(machine, clock = now)
        val history = mutableListOf(live.checkpoint())
        TimedMoves(live, backgroundScope, choose)
        live.fire(machine.take)
        history += live.checkpoint()
        advanceTimeBy(10_000)
        live.fire(machine.renew)
        history += live.checkpoint()
        advanceTimeBy(12_000)
        val bytes = Json.encodeToString(MachineCheckpoint.serializer(), history.last())
        val saved = Json.decodeFromString(MachineCheckpoint.serializer(), bytes)
        val restored = MachineInstance.resume(machine, saved, now)
        val replayed = MachineInstance.replay(machine, history, now)
        val cases = listOf(live, restored, replayed)
        cases.drop(1).forEach { TimedMoves(it, backgroundScope, choose) }
        val subject = restored.runningSubject(ROOT)
        assertEquals("Leased", subject.name)
        assertEquals("40000", subject.extent?.jsonObject?.get("dueAtMillis").toString())
        advanceTimeBy(17_999)
        cases.forEach { assertEquals(LeasePhase.Leased, it.state) }
        advanceTimeBy(1)
        runCurrent()
        cases.forEach { assertEquals(LeasePhase.Expired, it.state) }
        assertEquals(listOf(live.checkpoint()), cases.map { it.checkpoint() }.distinct())
    }

    @Test
    fun overdueChoiceFiresOnceAtItsOriginalDeadlineAndCannotMoveALaterVisit() = runTest {
        val active = MachineInstance.resume(machine, LeasePhase.Probing, 7, 50) { 100_000L }
        val prior = active.position.value
        TimedMoves(active, backgroundScope, choose)
        TimedMoves(active, backgroundScope, choose)
        runCurrent()
        assertEquals(LeasePhase.Released, active.state)
        assertEquals(8L, active.position.value.taken)
        assertEquals(60_050L, active.position.value.enteredAtMillis)
        assertFalse(active.fireFrom(prior, machine.settle, LeasePhase.Idle))
        assertNull(active.runningSubject(ROOT).extent?.jsonObject?.get("timer"))
    }

    @Test
    fun replayRejectsForeignMovesUnknownVerbsGapsAndClockRegression() {
        val live = MachineInstance(machine) { 5L }
        val start = live.checkpoint()
        assertNull(live.tryFire(LeaseMachine().take))
        live.fire(machine.take)
        val last = live.checkpoint()
        val invalid = listOf(
            last.copy(machine = "other"),
            last.copy(verb = "typo"),
            last.copy(verb = "renew"),
            last.copy(taken = 4),
            last.copy(enteredAtMillis = 4),
            last.copy(stateName = "missing"),
        )
        invalid.forEach {
            assertFailsWith<IllegalArgumentException> { MachineInstance.replay(machine, listOf(start, it)) }
        }
    }
}
