package dev.shibasis.reaktor.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LivenessTest {
    @Test
    fun aCycleWithNoWayToAFinalCannotFinish() {
        val spinning = object : StateMachine<Spin>(
            states = Spin.entries,
            entry = setOf(Spin.Start),
            finals = setOf(Spin.Done),
            name = "Spinning",
        ) {
            val begin by move(Spin.Start, into = setOf(Spin.Left, Spin.Done))
            val swing by move(Spin.Left to Spin.Right, Spin.Right to Spin.Left)
        }

        val report = spinning.explore()
        assertTrue(report.unreachable.isEmpty())
        assertTrue(report.sinks.isEmpty(), "a live-lock has no dead end for the sink check to find")
        assertEquals(setOf(Spin.Left, Spin.Right), report.cannotFinish)
        assertFalse(report.isValid)
        val failure = assertFailsWith<IllegalStateException> { spinning.assertValid() }
        assertTrue("Spinning can never finish from: Left, Right" in failure.message.orEmpty())
    }

    @Test
    fun anExitFromTheCycleMakesItFinish() {
        val escaping = object : StateMachine<Spin>(
            states = Spin.entries,
            entry = setOf(Spin.Start),
            finals = setOf(Spin.Done),
        ) {
            val begin by move(Spin.Start, into = Spin.Left)
            val swing by move(Spin.Left to Spin.Right, Spin.Right to Spin.Left)
            val leave by move(Spin.Right, into = Spin.Done)
        }
        assertEquals(emptySet(), escaping.assertValid().cannotFinish)
    }

    @Test
    fun aMachineWithoutFinalsPromisesNothingAboutFinishing() {
        val forever = object : StateMachine<Spin>(
            states = Spin.entries,
            entry = setOf(Spin.Start),
        ) {
            val begin by move(Spin.Start, into = Spin.Left)
            val swing by move(Spin.Left to Spin.Right, Spin.Right to Spin.Left)
            val wander by move(Spin.Right, into = Spin.Done)
            val back by move(Spin.Done, into = Spin.Start)
        }
        assertEquals(emptySet(), forever.assertValid().cannotFinish)
    }

    @Test
    fun theLeaseFixtureIsValidAndFinishesFromEverywhere() {
        val report = LeaseMachine().assertValid()
        assertTrue(report.cannotFinish.isEmpty())
    }
}
