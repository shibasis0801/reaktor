package dev.shibasis.reaktor.exemplar

import dev.shibasis.reaktor.exemplar.agentic.ChangeRun
import dev.shibasis.reaktor.exemplar.agentic.RunPhase
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.MachinePosition
import dev.shibasis.reaktor.state.TimedMoves
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tlaSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class ChangeRunTest {
    @Test
    fun runLawIsValidAndGeneratesATlcReadySpec() {
        val exploration = ChangeRun.assertValid()
        assertEquals(
            listOf(ChangeRun.verify, ChangeRun.hold),
            exploration.shortestPath(RunPhase.AwaitingPresence)?.map { it.move },
        )

        val spec = ChangeRun.tlaSpec(module = "ChangeRun")
        assertTrue(spec.source.startsWith("---- MODULE ChangeRun ----"))
        assertTrue("WF_state(Lapse)" in spec.source)
        assertTrue("PROPERTIES FinalsAbsorb LeavesInFlight" in spec.config)
    }

    @Test
    fun aHeldChangeLapsesOnVirtualTimeAndAnEarlierVisitsTimerNeverFires() = runTest {
        val run = MachineInstance(ChangeRun)
        val lapses = mutableListOf<MachinePosition<RunPhase>>()
        val timers = TimedMoves(run, backgroundScope, fired = lapses::add)
        run.fire(ChangeRun.verify)
        run.fire(ChangeRun.hold)
        advanceTimeBy(10.minutes)
        run.fire(ChangeRun.confirm)
        run.fire(ChangeRun.verify)
        run.fire(ChangeRun.hold)

        advanceTimeBy(15.minutes - 1.milliseconds)
        assertEquals(RunPhase.AwaitingPresence, run.state, "the first visit's timer died with its visit")

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(RunPhase.Idle, run.state)
        assertEquals(listOf(ChangeRun.lapse), lapses.map { it.by })
        assertEquals(6L, run.position.value.taken)
        timers.close()
    }
}
