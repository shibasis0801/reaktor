package dev.shibasis.reaktor.core.backend

import dev.shibasis.reaktor.core.time.ClockReading
import dev.shibasis.reaktor.core.truth.TruthClass
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_CHAR
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import kotlin.uuid.Uuid

/** [CoreKernel] answered by `libreaktor_core` through Panama FFM downcalls. */
internal class CppCoreKernel(symbols: NativeSymbols) : CoreKernel {
    override val backend: KernelBackend = KernelBackend.NativeCpp

    private val rank = symbols.function("rcore_truth_rank", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS))
    private val pair = symbols.function(
        "rcore_truth_join",
        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS),
    )
    private val all = symbols.function(
        "rcore_truth_join_all",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS),
    )
    private val spaced = symbols.function("rcore_stable_uuid", TEXT_PAIR)
    private val placed = symbols.function("rcore_stable_node_id", TEXT_PAIR)
    private val child = symbols.function(
        "rcore_stable_child_id",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS),
    )
    private val tick = symbols.function(
        "rcore_clock_monotonic_next",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS),
    )
    private val merge = symbols.function(
        "rcore_clock_observe",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS),
    )
    private val order = symbols.function(
        "rcore_clock_compare",
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS),
    )

    override fun truthRank(truth: TruthClass): Int = Arena.ofConfined().use { arena ->
        val out = arena.allocate(JAVA_INT)
        accept(rank.invokeExact(truth.ordinal, out) as Int)
        out.get(JAVA_INT, 0)
    }

    override fun join(first: TruthClass, second: TruthClass): TruthClass = Arena.ofConfined().use { arena ->
        val out = arena.allocate(JAVA_INT)
        accept(pair.invokeExact(first.ordinal, second.ordinal, out) as Int)
        TruthClass.entries[out.get(JAVA_INT, 0)]
    }

    override fun weakest(truths: List<TruthClass>): TruthClass = Arena.ofConfined().use { arena ->
        val classes = arena.allocate(JAVA_INT, truths.size.toLong())
        truths.forEachIndexed { index, truth -> classes.setAtIndex(JAVA_INT, index.toLong(), truth.ordinal) }
        val out = arena.allocate(JAVA_INT)
        accept(all.invokeExact(classes, truths.size.toLong(), out) as Int)
        TruthClass.entries[out.get(JAVA_INT, 0)]
    }

    override fun uuid(namespace: String, name: String): Uuid = identify(spaced, namespace, name)

    override fun nodeId(parent: String, name: String): Uuid = identify(placed, parent, name)

    override fun nodeId(parent: Uuid, name: String): Uuid = Arena.ofConfined().use { arena ->
        val owner = arena.allocate(UUID)
        parent.toLongs { most, least ->
            owner.set(JAVA_LONG, 0, most)
            owner.set(JAVA_LONG, Long.SIZE_BYTES.toLong(), least)
        }
        val id = arena.allocate(UUID)
        accept(child.invokeExact(owner, arena.utf16(name), name.length.toLong(), id) as Int)
        id.uuid()
    }

    override fun next(last: ClockReading, nowMillis: Long): ClockReading = Arena.ofConfined().use { arena ->
        val out = arena.allocate(READING)
        accept(tick.invokeExact(arena.reading(last), nowMillis, out) as Int)
        out.reading()
    }

    override fun observe(
        local: ClockReading,
        remote: ClockReading,
        nowMillis: Long,
        maxDriftMillis: Long,
    ): ClockReading? = Arena.ofConfined().use { arena ->
        val out = arena.allocate(READING)
        val code = merge.invokeExact(arena.reading(local), arena.reading(remote), nowMillis, maxDriftMillis, out) as Int
        if (code == REJECTED) null else out.also { accept(code) }.reading()
    }

    override fun compare(first: ClockReading, second: ClockReading): Int = Arena.ofConfined().use { arena ->
        val out = arena.allocate(JAVA_INT)
        accept(order.invokeExact(arena.reading(first), arena.reading(second), out) as Int)
        out.get(JAVA_INT, 0)
    }

    private fun identify(function: MethodHandle, first: String, second: String): Uuid =
        Arena.ofConfined().use { arena -> identify(arena, function, first, second) }

    private fun identify(arena: Arena, function: MethodHandle, first: String, second: String): Uuid {
        val id = arena.allocate(UUID)
        val code = function.invokeExact(
            arena.utf16(first),
            first.length.toLong(),
            arena.utf16(second),
            second.length.toLong(),
            id,
        ) as Int
        accept(code)
        return id.uuid()
    }
}

private const val OK = 0
private const val REJECTED = 2

private val TEXT_PAIR = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS)
private val UUID: MemoryLayout = MemoryLayout.structLayout(JAVA_LONG.withName("most"), JAVA_LONG.withName("least"))
private val READING: MemoryLayout = MemoryLayout.structLayout(
    JAVA_LONG.withName("wall_millis"),
    JAVA_INT.withName("counter"),
    JAVA_INT.withName("reserved"),
)

private fun accept(code: Int) = require(code == OK) { "libreaktor_core refused the arguments (status $code)" }

private fun Arena.utf16(text: String): MemorySegment =
    allocate(JAVA_CHAR, text.length.toLong()).copyFrom(MemorySegment.ofArray(text.toCharArray()))

private fun Arena.reading(reading: ClockReading): MemorySegment = allocate(READING).also { segment ->
    segment.set(JAVA_LONG, 0, reading.wallMillis)
    segment.set(JAVA_INT, Long.SIZE_BYTES.toLong(), reading.counter)
}

private fun MemorySegment.reading(): ClockReading =
    ClockReading(get(JAVA_LONG, 0), get(JAVA_INT, Long.SIZE_BYTES.toLong()))

private fun MemorySegment.uuid(): Uuid = Uuid.fromLongs(get(JAVA_LONG, 0), get(JAVA_LONG, Long.SIZE_BYTES.toLong()))
