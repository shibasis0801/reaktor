package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.GoldenVectors
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibraryProbe
import dev.shibasis.reaktor.state.MachineDefinition
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.MoveSpec
import dev.shibasis.reaktor.state.Table
import dev.shibasis.reaktor.state.compileMachine
import dev.shibasis.reaktor.state.lifecycle.InertialLifecycle
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StateKernelParityTest {
    private val vectors = GoldenVectors.of(StateKernel.Library)
    private val cores = listOf(KernelBackend.PureKotlin, KernelBackend.NativeCpp).map(StateKernel::select)

    @Test
    fun theVectorsWereWrittenFromThisSpec() = assertEquals(StateKernel.Library.specFingerprint, vectors.fingerprint)

    @Test
    fun bothCoresAnswerEveryVectorAsTheSpecDoes() {
        val language = StateParityLanguage(vectors)
        assertEquals(emptyList(), vectors.mismatches(cores, language::answer))
    }

    @Test
    fun bothCoresAgreeOnEveryMoveOfRandomMachines() {
        val random = Random(seed = 0x57A7E)
        repeat(times = 150) { index ->
            val table = randomTable(random, "random$index")
            val (pure, native) = cores.map { core -> core.load(table).everyAnswer() }
            assertEquals(pure, native, table.machineName)
        }
    }

    @Test
    fun concurrentQueriesOnOneNativeTableMatchKotlin() {
        val table = InertialLifecycle(kernelBackend = KernelBackend.PureKotlin).table
        val pure = cores[0].load(table)
        val native = cores[1].load(table)
        val workers = minOf(4, table.states)
        val start = CyclicBarrier(workers)
        Executors.newFixedThreadPool(workers).use { pool ->
            val jobs = List(workers) { state ->
                pool.submit {
                    val expected = pure.answersFrom(state)
                    start.await(10, TimeUnit.SECONDS)
                    repeat(200) { assertEquals(expected, native.answersFrom(state)) }
                }
            }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        }
    }

    @Test
    fun autoSelectsTheNativeCoreWhenItsLibraryLoads() =
        assertEquals(KernelBackend.NativeCpp, StateKernel.select().backend)

    @Test
    fun aMachineRunsOnTheCoreItAsksFor() {
        val lifecycle = InertialLifecycle(kernelBackend = KernelBackend.NativeCpp)
        val instance = MachineInstance(lifecycle)
        instance.fire(lifecycle.activate)
        instance.fire(lifecycle.fail)
        assertEquals(KernelBackend.NativeCpp, lifecycle.transitions.backend)
        assertTrue(instance.isFinished)
    }

    @Test
    fun aLibraryBuiltForAnotherSpecIsNeverBound() =
        assertNull(NativeLibraryProbe.bind(StateKernel.Library.copy(specFingerprint = 0), ::CppStateKernel))

    @Test
    fun theNativeCoreRefusesArraysItsShapeDoesNotAccountForBeforeReadingThem() {
        val table = InertialLifecycle(kernelBackend = KernelBackend.PureKotlin).table
        assertFailsWith<IllegalArgumentException> { cores[1].load(table.with(choice = IntArray(0))) }
    }
}

private fun Transitions.everyAnswer(): List<String> = (0 until table.states).flatMap(::answersFrom)

private fun Transitions.answersFrom(state: Int): List<String> {
    val targets = 0 until table.states
    val moves = 0 until table.moves
    return listOf("$state final ${isFinal(state)}") +
        targets.map { to -> "$state reaches $to ${reaches(state, to)}" } +
        moves.map { move -> "$state next $move ${next(state, move)} ${step(state, move)}" } +
        moves.flatMap { move ->
            targets.map { to -> "$state allows $move $to ${allows(state, move, to)} ${step(state, move, to)}" }
        }
}

private fun randomTable(random: Random, name: String): Table {
    val states = random.nextInt(from = 1, until = 71)
    val finals = (1 until states).filter { random.nextInt(until = 9) == 0 }
    val sources = (0 until states).filterNot { it in finals }
    val moves = List(random.nextInt(until = 7)) { index -> randomMove(random, index, sources, states) }
    val names = Array(states) { "s$it" }
    return compileMachine(MachineDefinition(name, names, intArrayOf(0), finals.toIntArray(), IntArray(0), moves))
}

private fun randomMove(random: Random, index: Int, sources: List<Int>, states: Int): MoveSpec {
    val branching = random.nextInt(until = 5) < 2
    val from = sources.shuffled(random).take(random.nextInt(until = sources.size + 1))
    val edges = from.flatMap { source ->
        List(if (branching) random.nextInt(from = 1, until = 4) else 1) { source to random.nextInt(until = states) }
    }
    return MoveSpec(index, "m$index", isChoice = branching, afterMillis = Double.NaN, edges = edges)
}
