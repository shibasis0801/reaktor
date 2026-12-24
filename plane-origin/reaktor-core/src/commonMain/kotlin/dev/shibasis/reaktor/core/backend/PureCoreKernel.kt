package dev.shibasis.reaktor.core.backend

import dev.shibasis.reaktor.core.identity.nodePath
import dev.shibasis.reaktor.core.time.ClockReading
import dev.shibasis.reaktor.core.truth.TruthClass
import kotlin.uuid.Uuid

/**
 * The Kotlin reference core of [CoreKernel], read straight from `spec/core.spec.json`. The truth lattice, stable ids
 * and clock readings route their public functions through [CoreKernel.select], so this core computes every answer
 * itself and never calls them back.
 */
internal object PureCoreKernel : CoreKernel {
    private const val NODE_NAMESPACE = "reaktor.node:"
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val MIX_ADD = -7046029254386353131L
    private const val MIX_MUL = -4417276706812531889L
    private const val VERSION_CLEAR_MASK = -61441L
    private const val VERSION_5_BITS = 0x5000L
    private const val VARIANT_CLEAR_MASK = 0x3FFF_FFFF_FFFF_FFFFL

    /** Each class's place in the join order by ordinal: the classes that prove health first, then declaration order. */
    private val Ranks: IntArray = TruthClass.entries
        .sortedWith(compareBy<TruthClass>({ !it.provesHealth }, { it.ordinal }))
        .let { order -> IntArray(order.size) { ordinal -> order.indexOf(TruthClass.entries[ordinal]) } }

    override val backend: KernelBackend = KernelBackend.PureKotlin

    override fun truthRank(truth: TruthClass): Int = Ranks[truth.ordinal]

    override fun join(first: TruthClass, second: TruthClass): TruthClass =
        if (truthRank(second) > truthRank(first)) second else first

    override fun weakest(truths: List<TruthClass>): TruthClass = truths.reduceOrNull(::join) ?: TruthClass.Unknown

    override fun uuid(namespace: String, name: String): Uuid {
        require(namespace.endsWith(':')) { "A stable id namespace ends in ':', got '$namespace'" }
        return Uuid.fromLongs(
            (lane(namespace, name, FNV_OFFSET, 0L, FNV_PRIME) and VERSION_CLEAR_MASK) or VERSION_5_BITS,
            (lane(namespace, name, FNV_PRIME, MIX_ADD, MIX_MUL) and VARIANT_CLEAR_MASK) or Long.MIN_VALUE,
        )
    }

    override fun nodeId(parent: String, name: String): Uuid = uuid(NODE_NAMESPACE, nodePath(parent, name))

    override fun nodeId(parent: Uuid, name: String): Uuid = nodeId(parent.toString(), name)

    override fun next(last: ClockReading, nowMillis: Long): ClockReading {
        val time = nowMillis.coerceAtLeast(0)
        return if (time > last.wallMillis) ClockReading(time, 0) else carried(last.wallMillis, last.counter + 1L)
    }

    override fun observe(
        local: ClockReading,
        remote: ClockReading,
        nowMillis: Long,
        maxDriftMillis: Long,
    ): ClockReading? {
        require(maxDriftMillis >= 0) { "A drift bound is never negative, got $maxDriftMillis" }
        val time = nowMillis.coerceAtLeast(0)
        if (remote.wallMillis > time && remote.wallMillis - time > maxDriftMillis) return null
        val wall = maxOf(local.wallMillis, remote.wallMillis, time)
        val count = when {
            wall == local.wallMillis && wall == remote.wallMillis -> maxOf(local.counter, remote.counter) + 1L
            wall == local.wallMillis -> local.counter + 1L
            wall == remote.wallMillis -> remote.counter + 1L
            else -> 0L
        }
        return carried(wall, count)
    }

    override fun compare(first: ClockReading, second: ClockReading): Int = when (first.wallMillis) {
        second.wallMillis -> first.counter.compareTo(second.counter)
        else -> first.wallMillis.compareTo(second.wallMillis)
    }.coerceIn(-1, 1)

    /** The reading [counter] stamps in the millisecond [wall], borrowing the next millisecond once it overflows. */
    private fun carried(wall: Long, counter: Long): ClockReading {
        if (counter <= ClockReading.MAX_COUNTER) return ClockReading(wall, counter.toInt())
        require(wall < Long.MAX_VALUE) { "The last representable millisecond cannot carry a counter" }
        return ClockReading(wall + 1, 0)
    }

    /** One FNV-1a lane over the UTF-16 code units of [namespace] and then [name], with nothing between them. */
    private fun lane(namespace: String, name: String, seed: Long, offset: Long, multiplier: Long): Long {
        var hash = seed
        for (index in namespace.indices) hash = (hash xor (namespace[index].code.toLong() + offset)) * multiplier
        for (index in name.indices) hash = (hash xor (name[index].code.toLong() + offset)) * multiplier
        return hash
    }
}
