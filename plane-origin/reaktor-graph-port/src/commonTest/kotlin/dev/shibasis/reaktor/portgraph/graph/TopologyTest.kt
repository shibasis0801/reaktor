package dev.shibasis.reaktor.portgraph.graph

import dev.shibasis.reaktor.portgraph.OfferGraph
import dev.shibasis.reaktor.portgraph.Relay
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TopologyTest {
    private fun topology(lists: List<List<Int>>): Topology {
        val offsets = IntArray(lists.size + 1)
        lists.forEachIndexed { at, consumed -> offsets[at + 1] = offsets[at] + consumed.size }
        return Topology(offsets, lists.flatten().toIntArray())
    }

    private fun randomLists(random: Random): List<List<Int>> {
        val size = 1 + random.nextInt(40)
        return List(size) { List(random.nextInt(4)) { random.nextInt(size) } }
    }

    private fun recursiveTeardown(lists: List<List<Int>>): List<Int> {
        val visited = BooleanArray(lists.size)
        val finished = ArrayList<Int>()
        fun visit(member: Int) {
            if (visited[member]) return
            visited[member] = true
            lists[member].forEach(::visit)
            finished += member
        }
        lists.indices.forEach(::visit)
        return finished.asReversed()
    }

    private fun reachesItself(lists: List<List<Int>>, member: Int): Boolean {
        val seen = BooleanArray(lists.size)
        val frontier = ArrayDeque(lists[member])
        while (frontier.isNotEmpty()) {
            val next = frontier.removeFirst()
            if (next == member) return true
            if (!seen[next]) frontier.addAll(lists[next].also { seen[next] = true })
        }
        return false
    }

    @Test
    fun theIterativeWalkMatchesTheRecursiveDefinition() {
        val random = Random(17)
        repeat(300) {
            val lists = randomLists(random)
            assertEquals(recursiveTeardown(lists), topology(lists).teardown().toList())
        }
    }

    @Test
    fun aMemberIsCyclicExactlyWhenItReachesItself() {
        val random = Random(29)
        repeat(300) {
            val lists = randomLists(random)
            val expected = lists.indices.map { reachesItself(lists, it) }
            assertEquals(expected, topology(lists).cycles().toList())
        }
    }

    @Test
    fun onlyOtherActiveConsumersHoldAMemberUp() {
        val ring = topology(listOf(listOf(1), listOf(2), listOf(0, 3), listOf(4, 4), emptyList(), listOf(5)))
        val active = booleanArrayOf(false, false, true, true, false, true)
        assertContentEquals(booleanArrayOf(true, false, false, true, true, false), ring.relied(active))
        assertFailsWith<IllegalArgumentException> { ring.relied(BooleanArray(2)) }
    }

    @Test
    fun drainingInTeardownOrderMeetsRelianceOnlyOnCycles() {
        val random = Random(41)
        repeat(300) {
            val topology = topology(randomLists(random))
            val cyclic = topology.cycles()
            val active = BooleanArray(topology.size) { true }
            topology.teardown().forEach { member ->
                assertTrue(!topology.relied(active)[member] || cyclic[member], "member $member drained while relied on")
                active[member] = false
            }
        }
    }

    @Test
    fun deepChainsTearDownWithoutExhaustingTheStack() {
        val length = 100_000
        val chain = topology(List(length) { if (it + 1 < length) listOf(it + 1) else emptyList() })
        assertContentEquals(IntArray(length) { it }, chain.teardown())
        assertTrue(chain.cycles().none { it })
    }

    @Test
    fun everyBrokenAdmissionRuleIsRefused() {
        assertNull(Topology(intArrayOf(0), IntArray(0)).refusal)
        val broken = listOf(
            Topology(IntArray(0), IntArray(0)),
            Topology(intArrayOf(1, 1), intArrayOf(0)),
            Topology(intArrayOf(0, 2, 1), intArrayOf(0)),
            Topology(intArrayOf(0, 1), intArrayOf(0, 0)),
            Topology(intArrayOf(0, 1), intArrayOf(1)),
            Topology(intArrayOf(0, 1), intArrayOf(-1)),
        )
        broken.forEach { topology ->
            assertNotNull(topology.refusal)
            assertFailsWith<IllegalArgumentException> { topology.teardown() }
            assertFailsWith<IllegalArgumentException> { topology.cycles() }
        }
    }

    @Test
    fun ofListsEachProviderOncePerConsumerInPortOrder() {
        val graph = OfferGraph()
        val (first, second, third) = listOf("first", "second", "third").map { Relay(graph, it) }
        listOf(first, second, third).forEach { graph.attach(it) }
        connect(first.codecs, third.port).getOrThrow()
        connect(first.codecs, second.port).getOrThrow()
        connect(third.codecs, third.port).getOrThrow()

        val topology = Topology.of(listOf(first, second, third))
        assertContentEquals(intArrayOf(0, 2, 2, 3), topology.offsets)
        assertContentEquals(intArrayOf(1, 2, 2), topology.providers)
        assertContentEquals(booleanArrayOf(false, false, true), topology.cycles())
    }
}
