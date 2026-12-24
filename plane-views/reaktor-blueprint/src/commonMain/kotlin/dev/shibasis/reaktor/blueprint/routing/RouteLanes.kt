package dev.shibasis.reaktor.blueprint.routing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Spreads wires that share a channel into lanes, ordered so that a wire turns off without crossing its neighbours. */
internal class RouteLanes(
    private val obstacles: RouteObstacles,
    private val options: RouteOptions,
    private val bounds: RouteBox?,
) {
    fun spread(paths: List<RoutePath>) {
        channels(paths, upright = true).flatMap(::pockets).forEach(::settle)
        channels(paths, upright = false).flatMap(::pockets).forEach(::settle)
    }

    /** Legs that could end up on top of each other, grouped. The first and last leg of a wire belong to its ports. */
    private fun channels(paths: List<RoutePath>, upright: Boolean): List<List<LaneLeg>> {
        val legs = paths.flatMap { path ->
            (1 until path.legs - 1)
                .filter { path.upright(it) == upright }
                .map { leg -> LaneLeg(path, leg, upright, bandOf(path, leg, upright)) }
        }.sortedBy { it.low }
        val group = IntArray(legs.size) { it }
        fun root(at: Int): Int {
            var top = at
            while (group[top] != top) top = group[top]
            group[at] = top
            return top
        }
        for (first in legs.indices) for (second in first + 1 until legs.size) {
            if (legs[second].low > legs[first].high) break
            if (legs[first].couldMeet(legs[second])) group[root(second)] = root(first)
        }
        return legs.indices.groupBy(::root).values.map { members -> members.map(legs::get) }
    }

    private fun bandOf(path: RoutePath, leg: Int, upright: Boolean): RouteBand {
        val along = if (upright) path.y else path.x
        val at = if (upright) path.x[leg] else path.y[leg]
        val band = obstacles.band(upright, at, min(along[leg], along[leg + 1]), max(along[leg], along[leg + 1]), Reach)
        val low = if (upright) bounds?.left else bounds?.top
        val high = if (upright) bounds?.right else bounds?.bottom
        return RouteBand(min(at, max(band.from, low ?: band.from)), max(at, min(band.to, high ?: band.to)))
    }

    /** Splits a chain of overlapping bands into pockets whose legs all have room in common. */
    private fun pockets(channel: List<LaneLeg>): List<List<LaneLeg>> {
        val pockets = ArrayList<MutableList<LaneLeg>>()
        var last = Double.NEGATIVE_INFINITY
        for (leg in channel.sortedBy { it.band.to }) {
            if (leg.band.from > last) {
                pockets += mutableListOf<LaneLeg>()
                last = leg.band.to - min(leg.band.width, options.lane * 2)
            }
            pockets.last() += leg
        }
        return pockets
    }

    private fun settle(channel: List<LaneLeg>) {
        val ordered = LaneOrder.of(channel)
        val lanes = IntArray(ordered.size)
        for (at in ordered.indices) for (before in 0 until at) {
            if (ordered[at].beside(ordered[before], options.lane)) lanes[at] = max(lanes[at], lanes[before] + 1)
        }
        val from = channel.maxOf { it.band.from }
        val to = max(from, channel.minOf { it.band.to })
        val wanted = (lanes.maxOrNull() ?: 0) + 1
        val room = min(wanted, ((to - from) / options.lane).toInt() + 1)
        val width = (room - 1) * options.lane
        val first = origin(channel, from, to, width)
        ordered.forEachIndexed { at, leg ->
            val lane = if (wanted <= room) lanes[at] else (lanes[at] * (room - 1.0) / (wanted - 1)).roundToInt()
            leg.slideTo(first + lane * options.lane)
        }
    }

    /** A narrow channel is filled from its middle. In open space the wires stay near where they were. */
    private fun origin(channel: List<LaneLeg>, from: Double, to: Double, width: Double): Double {
        val middle = if (to - from <= Channel) (from + to) / 2 else channel.sumOf { it.at } / channel.size
        return (middle - width / 2).coerceIn(from, max(from, to - width))
    }

    private companion object {
        const val Reach = 72.0
        const val Channel = Reach * 2 - 1
    }
}

/** One leg that may slide sideways. */
internal class LaneLeg(
    private val path: RoutePath,
    private val leg: Int,
    private val upright: Boolean,
    val band: RouteBand,
) {
    private val across = if (upright) path.x else path.y
    private val along = if (upright) path.y else path.x

    val at: Double = across[leg]
    val enters: Double = along[leg]
    val leaves: Double = along[leg + 1]
    val low: Double = min(enters, leaves)
    val high: Double = max(enters, leaves)

    /** Which way the wire comes from, and goes on to, seen across the channel: -1 before it, 1 after it. */
    val entersFrom: Int = side(across[leg - 1])
    val leavesTo: Int = side(across[leg + 2])

    fun couldMeet(other: LaneLeg): Boolean =
        band.from < other.band.to && other.band.from < band.to && low <= other.high && other.low <= high

    fun beside(other: LaneLeg, gap: Double): Boolean = low < other.high + gap && other.low < high + gap

    fun slideTo(to: Double) = path.slide(leg, upright, to.coerceIn(band.from, band.to))

    private fun side(value: Double): Int = if (value < at - Flat) -1 else if (value > at + Flat) 1 else 0

    private companion object {
        const val Flat = 1e-6
    }
}

/** Orders the legs of one channel so that the fewest wires cross. */
internal object LaneOrder {
    private const val Overlap = 4
    private const val Rounds = 6
    private const val SameLine = 3.0

    fun of(channel: List<LaneLeg>): List<LaneLeg> {
        val longestFirst = compareBy<LaneLeg>({ it.enters > it.leaves }, { -abs(it.leaves - it.enters) })
        val legs = channel.sortedWith(longestFirst).toMutableList()
        repeat(Rounds) {
            var moved = false
            for (at in 0 until legs.size - 1) {
                if (crossings(legs[at + 1], legs[at]) >= crossings(legs[at], legs[at + 1])) continue
                legs[at] = legs[at + 1].also { legs[at + 1] = legs[at] }
                moved = true
            }
            if (!moved) return legs
        }
        return legs
    }

    /** What it costs to put [before] ahead of [after] across the channel. */
    private fun crossings(before: LaneLeg, after: LaneLeg): Int {
        var cost = 0
        if (after.entersFrom < 0) cost += meets(after.enters, before) + shares(after.enters, before)
        if (after.leavesTo < 0) cost += meets(after.leaves, before) + shares(after.leaves, before)
        if (before.entersFrom > 0) cost += meets(before.enters, after)
        if (before.leavesTo > 0) cost += meets(before.leaves, after)
        return cost
    }

    private fun meets(line: Double, leg: LaneLeg): Int = if (line > leg.low && line < leg.high) 1 else 0

    /** Two wires on one line would read as a single wire. */
    private fun shares(line: Double, leg: LaneLeg): Int {
        val entering = leg.entersFrom > 0 && abs(leg.enters - line) < SameLine
        val leaving = leg.leavesTo > 0 && abs(leg.leaves - line) < SameLine
        return if (entering || leaving) Overlap else 0
    }
}
