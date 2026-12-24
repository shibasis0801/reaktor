package dev.shibasis.reaktor.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private enum class Pump {
    Idle,
    Running,
    Stopped,
}

private object ReservedNamesMachine : StateMachine<Pump>(
    states = Pump.entries,
    entry = setOf(Pump.Idle),
    finals = setOf(Pump.Stopped),
    inFlight = setOf(Pump.Running),
    name = "Pump",
) {
    val next by move(Pump.Idle, into = Pump.Running)
    val step by move(Pump.Running, into = Pump.Running)
    val init by move(Pump.Running, into = Pump.Idle, after = 5.seconds)
    val halt by move(setOf(Pump.Idle, Pump.Running), into = Pump.Stopped)
}

class TlaExportTest {
    @Test
    fun movesNamedAfterGeneratedOperatorsNoLongerRedefineThem() {
        val source = ReservedNamesMachine.tla("PumpSpec")
        val definitions = source.lines().filter { " == " in it }.map { it.substringBefore(" == ") }
        assertEquals(definitions.distinct(), definitions, "every operator is defined exactly once")

        assertTrue("Move_next == (state = \"Idle\" /\\ state' = \"Running\")" in source)
        assertTrue("Move_step == (state = \"Running\" /\\ state' = \"Running\")" in source)
        assertTrue("Next == Move_next \\/ Move_step \\/ Move_init \\/ Move_halt \\/ Settle" in source)
        assertTrue("Halt == Move_halt" in source, "a non-colliding move keeps its capitalised alias")
        assertFalse("Init == Move_init" in source)
        assertTrue("WF_state(Move_init)" in source, "fairness falls back to the prefixed action")
        assertTrue("Step(from, to) == state = from /\\ <<from, to>> \\in Edges /\\ state' = to" in source)
    }

    @Test
    fun theModuleCarriesFinalsInFlightAndItsTemporalProperties() {
        val source = LeaseMachine().tla("LeaseSpec")
        assertTrue(source.startsWith("---- MODULE LeaseSpec ----"))
        assertTrue(source.endsWith("===="))
        assertTrue("Finals == {\"Released\"}" in source)
        assertTrue("InFlight == {\"Leased\", \"Probing\"}" in source)
        assertTrue("Settle == state \\in Finals /\\ UNCHANGED state" in source)
        assertTrue("FinalsAbsorb == [][(state \\in Finals) => (state' = state)]_state" in source)
        assertTrue(
            "LeavesInFlight == [](state = \"Leased\" => <>(state # \"Leased\")) /\\ " +
                "[](state = \"Probing\" => <>(state # \"Probing\"))" in source,
        )
        assertTrue(
            "Spec == Init /\\ [][Next]_state /\\ WF_state(Lapse) /\\ WF_state(Move_settle)" in source,
            "settle's alias would shadow the generated Settle, so its fairness names Move_settle",
        )
    }

    @Test
    fun aMachineWithNothingInFlightLeavesTheLivenessPropertyTriviallyTrue() {
        val door = object : StateMachine<Pump>(
            states = Pump.entries,
            entry = setOf(Pump.Idle),
            finals = setOf(Pump.Stopped),
        ) {
            val start by move(Pump.Idle, into = Pump.Running)
            val stop by move(Pump.Running, into = Pump.Stopped)
        }
        val source = door.tla("DoorSpec")
        assertTrue("LeavesInFlight == TRUE" in source)
        assertTrue("InFlight == {}" in source)
        assertTrue("Spec == Init /\\ [][Next]_state\n" in source, "no timed move, no fairness")
    }

    @Test
    fun theConfigurationChecksTheSpecItsTypeAndItsProperties() {
        val spec = ReservedNamesMachine.tlaSpec("PumpSpec")
        assertEquals("PumpSpec", spec.module)
        assertEquals(ReservedNamesMachine.tla("PumpSpec"), spec.source)
        assertEquals(
            listOf("SPECIFICATION Spec", "INVARIANT TypeOK", "PROPERTIES FinalsAbsorb LeavesInFlight"),
            spec.config.lines().filter(String::isNotBlank),
        )
    }
}
