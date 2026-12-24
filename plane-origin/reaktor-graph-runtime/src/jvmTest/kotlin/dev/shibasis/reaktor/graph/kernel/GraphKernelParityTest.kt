package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.GoldenVectors
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibraryProbe
import dev.shibasis.reaktor.portgraph.graph.Topology
import dev.shibasis.reaktor.portgraph.port.Cardinality
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GraphKernelParityTest {
    private val vectors = GoldenVectors.of(GraphKernel.Library)
    private val cores = listOf(KernelBackend.PureKotlin, KernelBackend.NativeCpp).map(GraphKernel::select)

    @Test
    fun theVectorsWereWrittenFromThisSpec() = assertEquals(GraphKernel.Library.specFingerprint, vectors.fingerprint)

    @Test
    fun bothCoresAnswerEveryVectorAsTheSpecDoes() {
        val language = GraphParityLanguage(vectors)
        assertEquals(emptyList(), vectors.mismatches(cores, language::answer))
    }

    @Test
    fun bothCoresAgreeBitForBitOnRandomTopologies() {
        val random = Random(seed = 0x6A2F)
        repeat(times = 400) { index ->
            val topology = randomTopology(random)
            val active = BooleanArray(topology.size) { random.nextBoolean() }
            val (pure, native) = cores.map { core -> core.everyAnswer(topology, active) }
            assertEquals(pure, native, "topology $index of ${topology.size} members")
        }
    }

    @Test
    fun bothCoresResolveRandomOffersAlike() {
        val random = Random(seed = 0x0FFE)
        repeat(times = 3000) { index ->
            val query = randomQuery(random)
            val (pure, native) = cores.map { core -> runCatching { core.resolve(query) }.getOrElse { it::class } }
            assertEquals(pure, native, "query $index: $query")
        }
    }

    @Test
    fun drainingInTeardownOrderMeetsRelianceOnlyOnCycles() {
        val random = Random(seed = 0xD7A1)
        repeat(times = 120) {
            val topology = randomTopology(random)
            cores.forEach { core -> core.assertDrainsSafely(topology) }
        }
    }

    @Test
    fun aDeepChainTearsDownOnBothCores() {
        val length = 200_000
        val offsets = IntArray(length + 1) { minOf(it, length - 1) }
        val chain = Topology(offsets, IntArray(length - 1) { it + 1 })
        cores.forEach { core -> assertContentEquals(IntArray(length) { it }, core.teardown(chain)) }
    }

    @Test
    fun autoSelectsTheNativeCoreWhenItsLibraryLoads() =
        assertEquals(KernelBackend.NativeCpp, GraphKernel.select().backend)

    @Test
    fun aLibraryBuiltForAnotherSpecIsNeverBound() =
        assertNull(NativeLibraryProbe.bind(GraphKernel.Library.copy(specFingerprint = 0), ::CppGraphKernel))

    @Test
    fun theNativeCoreRefusesActivityThatDoesNotCoverEveryMember() {
        val pair = Topology(intArrayOf(0, 1, 1), intArrayOf(1))
        assertFailsWith<IllegalArgumentException> { cores[1].relied(pair, BooleanArray(1)) }
    }
}

private fun GraphKernel.everyAnswer(topology: Topology, active: BooleanArray): List<List<Any>> =
    listOf(teardown(topology).toList(), cycles(topology).toList(), relied(topology, active).toList())

private fun GraphKernel.assertDrainsSafely(topology: Topology) {
    val cyclic = cycles(topology)
    val active = BooleanArray(topology.size) { true }
    teardown(topology).forEach { member ->
        assertTrue(!relied(topology, active)[member] || cyclic[member], "$backend drained $member while relied on")
        active[member] = false
    }
}

private fun randomTopology(random: Random): Topology {
    val size = random.nextInt(from = 0, until = 200)
    val shape = random.nextInt(until = 4)
    val lists = List(size) { member ->
        val pool = when (shape) {
            0 -> member + 1 until size
            1 -> 0 until member
            else -> 0 until size
        }
        if (pool.isEmpty()) emptyList() else List(random.nextInt(until = 5)) { pool.random(random) }
    }
    val offsets = IntArray(size + 1)
    lists.forEachIndexed { member, consumed -> offsets[member + 1] = offsets[member] + consumed.size }
    return Topology(offsets, lists.flatten().toIntArray())
}

private fun randomQuery(random: Random): OfferQuery {
    val tight = random.nextBoolean()
    val values = if (tight) listOf(0, 1) else listOf(Int.MIN_VALUE, -1, 0, 1, 2, Int.MAX_VALUE)
    val scopes = List(random.nextInt(until = 10)) { random.nextInt(until = 3) }.sorted()
    val candidates = scopes.map { scope ->
        Candidate(scope, random.nextInt(until = 3), values.random(random), values.random(random), random.nextBoolean())
    }
    val listed = if (random.nextInt(until = 20) == 0) candidates.asReversed() else candidates
    val cardinality = Cardinality.entries.random(random)
    val pass = WiringPass.entries.random(random)
    return OfferQuery(cardinality, random.nextInt(until = 3), random.nextBoolean(), pass, listed)
}
