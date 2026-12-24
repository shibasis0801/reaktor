package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeSymbols
import dev.shibasis.reaktor.portgraph.graph.Topology
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * [GraphKernel] answered by `libreaktor_graph` through Panama FFM downcalls. Topologies are copied off-heap
 * for each call; offer resolution passes its arrays in place through a critical downcall.
 */
internal class CppGraphKernel(symbols: NativeSymbols) : GraphKernel {
    override val backend: KernelBackend = KernelBackend.NativeCpp

    private val teardown = symbols.function("rgraph_teardown", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val cycles = symbols.function("rgraph_cycles", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
    private val relied = symbols.function("rgraph_relied", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
    private val resolve = symbols.function("rgraph_resolve", RESOLVE, critical = true)

    override fun teardown(topology: Topology): IntArray = Arena.ofConfined().use { arena ->
        val order = arena.allocate(JAVA_INT, topology.members)
        accept(teardown.invokeExact(arena.view(topology), order) as Int)
        order.toArray(JAVA_INT)
    }

    override fun cycles(topology: Topology): BooleanArray = Arena.ofConfined().use { arena ->
        val cyclic = arena.allocate(JAVA_BYTE, topology.members)
        accept(cycles.invokeExact(arena.view(topology), cyclic) as Int)
        cyclic.flags()
    }

    override fun relied(topology: Topology, active: BooleanArray): BooleanArray {
        require(active.size == topology.size) { "Activity covers ${active.size} members of ${topology.size}" }
        val activity = ByteArray(active.size) { if (active[it]) 1 else 0 }
        return Arena.ofConfined().use { arena ->
            val flags = arena.allocate(JAVA_BYTE, topology.members)
            val marked = arena.allocate(JAVA_BYTE, topology.members).copyFrom(MemorySegment.ofArray(activity))
            accept(relied.invokeExact(arena.view(topology), marked, flags) as Int)
            flags.flags()
        }
    }

    override fun resolve(query: OfferQuery): Resolution {
        val count = query.candidates.size
        val consumer = intArrayOf(query.cardinality.ordinal, query.partition, query.unkeyed.bit(), query.pass.ordinal)
        val offers = IntArray(count * OFFER_FIELDS)
        query.candidates.forEachIndexed { at, candidate -> candidate.packInto(offers, at * OFFER_FIELDS) }
        val order = IntArray(count)
        val chosen = IntArray(1)
        val verdict = IntArray(1)
        val code = resolve.invokeExact(
            MemorySegment.ofArray(consumer),
            MemorySegment.ofArray(offers),
            count,
            MemorySegment.ofArray(order),
            MemorySegment.ofArray(chosen),
            MemorySegment.ofArray(verdict),
        ) as Int
        accept(code)
        return Resolution(Verdict.entries[verdict[0]], order.copyOf(chosen[0]).asList())
    }
}

private const val OK = 0
private const val NO_MEMORY = 2
private const val OFFER_FIELDS = 5

private val RESOLVE: FunctionDescriptor =
    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS)

private val TOPOLOGY: MemoryLayout = MemoryLayout.structLayout(
    JAVA_INT.withName("nodes"),
    JAVA_INT.withName("edges"),
    ADDRESS.withName("offsets"),
    ADDRESS.withName("providers"),
)

private val Topology.members: Long get() = size.coerceAtLeast(0).toLong()

private fun accept(code: Int) {
    if (code == NO_MEMORY) throw OutOfMemoryError("libreaktor_graph could not allocate its scratch")
    require(code == OK) { "libreaktor_graph refused the arguments (status $code)" }
}

private fun Boolean.bit(): Int = if (this) 1 else 0

private fun Candidate.packInto(offers: IntArray, at: Int) {
    offers[at] = scope
    offers[at + 1] = partition
    offers[at + 2] = priority
    offers[at + 3] = ordinal
    offers[at + 4] = keyed.bit()
}

private fun MemorySegment.flags(): BooleanArray = toArray(JAVA_BYTE).let { bytes ->
    BooleanArray(bytes.size) { bytes[it] != 0.toByte() }
}

private fun offset(field: String): Long = TOPOLOGY.byteOffset(groupElement(field))

private fun Arena.view(topology: Topology): MemorySegment = allocate(TOPOLOGY).also { view ->
    val offsets = if (topology.offsets.isEmpty()) MemorySegment.NULL else copy(topology.offsets)
    view.set(JAVA_INT, offset("nodes"), topology.size)
    view.set(JAVA_INT, offset("edges"), topology.providers.size)
    view.set(ADDRESS, offset("offsets"), offsets)
    view.set(ADDRESS, offset("providers"), copy(topology.providers))
}

private fun Arena.copy(words: IntArray): MemorySegment = allocate(JAVA_INT, words.size.toLong()).also { segment ->
    MemorySegment.copy(words, 0, segment, JAVA_INT, 0, words.size)
}
