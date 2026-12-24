package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal enum class Door {
    Closed,
    Open,
    Locked,
    Retired,
}

internal object DoorMachine : StateMachine<Door>(
    states = Door.entries,
    entry = setOf(Door.Closed),
    finals = setOf(Door.Retired),
    inFlight = setOf(Door.Open),
    name = "Door",
) {
    val open by move(Door.Closed, into = Door.Open)
    val shut by move(Door.Open, into = Door.Closed)
    val autoClose by move(Door.Open, into = Door.Closed, after = 30.seconds)
    val lock by move(Door.Closed, into = Door.Locked)
    val unlock by move(Door.Locked, into = Door.Closed)
    val retire by move(setOf(Door.Closed, Door.Locked), into = Door.Retired)
}

internal sealed interface DoorMsg {
    data class Open(val by: String) : DoorMsg
    data object Lock : DoorMsg
    data object Unlock : DoorMsg
    data object ForceOpenWhileLocked : DoorMsg
}

internal class DoorActor(graph: Graph, private val restored: Pair<Door, Int>? = null) :
    MachineActor<DoorMsg, Door, Int>(graph, DoorKey, DoorMachine, initialData = 0) {
    val moves = mutableListOf<Triple<Door, Move<Door>, Door>>()

    override suspend fun preStart() {
        restored?.let { (state, opened) -> resume(state, opened) }
    }

    override suspend fun receive(message: DoorMsg) {
        when (message) {
            is DoorMsg.Open -> fire(DoorMachine.open, data = data + 1)
            DoorMsg.Lock -> fire(DoorMachine.lock)
            DoorMsg.Unlock -> fire(DoorMachine.unlock)
            DoorMsg.ForceOpenWhileLocked -> fire(DoorMachine.open)
        }
    }

    override suspend fun onMoved(from: Door, move: Move<Door>, to: Door) {
        moves += Triple(from, move, to)
    }

    companion object {
        val DoorKey = actorKey<DoorMsg>("door")
    }
}

internal enum class Lamp {
    Idle,
    Waiting,
    Green,
    Red,
}

internal object LampMachine : StateMachine<Lamp>(
    states = Lamp.entries,
    entry = setOf(Lamp.Idle),
    finals = setOf(Lamp.Green, Lamp.Red),
    name = "Lamp",
) {
    val arm by move(Lamp.Idle, into = Lamp.Waiting)
    val disarm by move(Lamp.Waiting, into = Lamp.Idle)
    val decide by move(Lamp.Waiting, into = setOf(Lamp.Green, Lamp.Red), after = 10.seconds)
}

internal sealed interface LampMsg {
    data object Arm : LampMsg
    data object Disarm : LampMsg
    data object Fail : LampMsg
    data class Hold(val gate: CompletableDeferred<Unit>) : LampMsg
}

internal class LampActor(graph: Graph) : MachineActor<LampMsg, Lamp, Unit>(
    graph,
    LampKey,
    LampMachine,
    initialData = Unit,
    restartPolicy = ActorRestartPolicy(initialBackoff = Duration.ZERO, maxBackoff = Duration.ZERO),
) {
    val choices = mutableListOf<Pair<Long, Lamp>>()

    override fun chooseTimed(move: Move.Choice<Lamp>, from: Lamp): Lamp {
        choices += incarnation to from
        return Lamp.Green
    }

    override suspend fun receive(message: LampMsg) {
        when (message) {
            LampMsg.Arm -> fire(LampMachine.arm)
            LampMsg.Disarm -> fire(LampMachine.disarm)
            LampMsg.Fail -> error("turn failed")
            is LampMsg.Hold -> message.gate.await()
        }
    }

    companion object {
        val LampKey = actorKey<LampMsg>("lamp")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MachineActorTest {
    @Test
    fun theDoorMachineIsValid() {
        DoorMachine.assertValid()
    }

    @Test
    fun messagesMoveTheMachineAndCarryItsData() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val door = graph.provides(DoorActor.DoorKey) { DoorActor(it) }
        try {
            door.send(DoorMsg.Open("ada"))
            runCurrent()
            assertEquals(Door.Open, door.state)
            assertEquals(1, door.data)
            assertEquals(Door.Open, door.snapshot.value.state)
            assertEquals("Open", door.shapeAttributes["machineState"])
            val opened: Triple<Door, Move<Door>, Door> = Triple(Door.Closed, DoorMachine.open, Door.Open)
            assertEquals(listOf(opened), door.moves)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aTimedMoveFiresInsideTheLoopOnceItsDelayElapses() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val door = graph.provides(DoorActor.DoorKey) { DoorActor(it) }
        try {
            door.send(DoorMsg.Open("ada"))
            runCurrent()
            advanceTimeBy(30.seconds - 1.milliseconds)
            runCurrent()
            assertEquals(Door.Open, door.state)

            advanceTimeBy(2.milliseconds)
            runCurrent()
            assertEquals(Door.Closed, door.state)
            assertEquals(DoorMachine.autoClose, door.moves.last().second)
            assertEquals(1, door.data, "a timed move keeps the data it found")
        } finally {
            graph.close()
        }
    }

    @Test
    fun anIllegalMoveIsAFailureAndTheRestartBeginsAFreshMachine() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val failures = mutableListOf<ActorFailure>()
        graph.actorErrorObserver = ActorErrorObserver { failures += it }
        val door = graph.provides(DoorActor.DoorKey) { DoorActor(it) }
        try {
            door.send(DoorMsg.Open("ada"))
            door.send(DoorMsg.ForceOpenWhileLocked)
            advanceUntilIdle()

            assertEquals(ActorDirective.Restart, failures.single().directive)
            assertEquals(Door.Closed, door.state, "the new incarnation starts at the machine's entry")
            assertEquals(0, door.data)
            assertEquals(1L, door.incarnation)

            advanceTimeBy(1.seconds)
            runCurrent()
            door.send(DoorMsg.Lock)
            runCurrent()
            assertEquals(Door.Locked, door.state)
        } finally {
            graph.close()
        }
    }

    @Test
    fun aRestoredCaseResumesWhereItWasAndRearmsItsTimer() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val door = graph.provides(DoorActor.DoorKey) { DoorActor(it, restored = Door.Open to 7) }
        try {
            runCurrent()
            assertEquals(Door.Open, door.state)
            assertEquals(7, door.data)

            advanceTimeBy(31.seconds)
            runCurrent()
            assertEquals(Door.Closed, door.state)
            assertTrue(door.moves.single().second === DoorMachine.autoClose)
        } finally {
            graph.close()
        }
    }

    @Test
    fun theLampMachineIsValid() {
        LampMachine.assertValid()
    }

    @Test
    fun aTimedChoiceQueuedForAVisitThatEndedNeverAsksChooseTimed() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val lamp = graph.provides(LampActor.LampKey) { LampActor(it) }
        try {
            lamp.send(LampMsg.Arm)
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            lamp.send(LampMsg.Hold(gate))
            lamp.send(LampMsg.Disarm)
            runCurrent()
            advanceTimeBy(10.seconds + 1.milliseconds)
            runCurrent()

            gate.complete(Unit)
            runCurrent()
            assertEquals(Lamp.Idle, lamp.state)
            assertEquals(emptyList(), lamp.choices, "the due move belonged to a visit that had ended")
        } finally {
            graph.close()
        }
    }

    @Test
    fun aTimedChoiceFromAnEarlierIncarnationNeverFiresOnAnEqualLaterVisit() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val lamp = graph.provides(LampActor.LampKey) { LampActor(it) }
        try {
            lamp.send(LampMsg.Arm)
            runCurrent()
            val gate = CompletableDeferred<Unit>()
            lamp.send(LampMsg.Hold(gate))
            lamp.send(LampMsg.Fail)
            lamp.send(LampMsg.Arm)
            runCurrent()
            advanceTimeBy(10.seconds + 1.milliseconds)
            runCurrent()

            gate.complete(Unit)
            runCurrent()
            assertEquals(1L, lamp.incarnation)
            assertEquals(Lamp.Waiting, lamp.state, "the restarted lamp waits its own full delay")
            assertEquals(emptyList(), lamp.choices)

            advanceTimeBy(10.seconds + 1.milliseconds)
            runCurrent()
            assertEquals(Lamp.Green, lamp.state)
            assertEquals(listOf(1L to Lamp.Waiting), lamp.choices)
        } finally {
            graph.close()
        }
    }

    @Test
    fun drainingAMachineActorFinishesItsQueuedMovesFirst() = runTest {
        val graph = actorGraph(StandardTestDispatcher(testScheduler))
        val door = graph.provides(DoorActor.DoorKey) { DoorActor(it) }
        try {
            door.send(DoorMsg.Lock)
            door.send(DoorMsg.Unlock)
            door.stop(StopMode.Drain(within = 5.seconds))
            assertEquals(Door.Closed, door.state)
            assertEquals(2, door.moves.size)
            assertEquals(ActorStatus.Stopped, door.status.value)
        } finally {
            graph.close()
        }
    }
}
