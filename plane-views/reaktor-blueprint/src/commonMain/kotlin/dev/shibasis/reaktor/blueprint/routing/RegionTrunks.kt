package dev.shibasis.reaktor.blueprint.routing

import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.Frame
import kotlin.math.max
import kotlin.math.min

/** One relation between two regions, in one direction. */
internal data class TrunkKey(val from: String, val to: String, val family: String) : Comparable<TrunkKey> {
    val id: String get() = "trunk:$from>$to:$family"

    override fun compareTo(other: TrunkKey): Int = compareValuesBy(this, other, { it.from }, { it.to }, { it.family })
}

/** The wires of one key as a single line between two gates. [members] keeps every wire it stands for. */
internal class Trunk(val key: TrunkKey, val members: List<String>, val exit: RouteEnd, val entry: RouteEnd) {
    fun request() = RouteRequest(key.id, exit, entry)
}

/** Places the gates: where trunks leave one region and enter the next, spread along the sides that face each other. */
internal class RegionGates(private val regions: Map<String, Frame>) {
    fun trunks(crossing: Map<TrunkKey, List<String>>): List<Trunk> {
        val keys = crossing.keys.sorted()
        val doors = keys.flatMap { key -> listOf(Door(key, exit = true), Door(key, exit = false)) }
        val ends = doors.groupBy { it.region to it.side }.values.flatMap(::spread).toMap()
        return keys.map { key ->
            Trunk(key, crossing.getValue(key), ends.getValue(key to true), ends.getValue(key to false))
        }
    }

    private fun spread(doors: List<Door>): List<Pair<Pair<TrunkKey, Boolean>, RouteEnd>> {
        val side = doors.first().side
        val region = doors.first().region
        val level = side == RouteSide.Bottom
        val low = if (level) region.x + Inset else region.y + BlueprintEngine.FrameTop + Inset
        val high = if (level) region.x + region.width - Inset else region.y + region.height - Inset
        val ordered = doors.sortedWith(compareBy({ it.wanted(level) }, { it.key }, { it.exit }))
        val places = spaced(ordered.map { it.wanted(level) }, min(low, high), max(low, high))
        return ordered.mapIndexed { at, door -> (door.key to door.exit) to gate(region, side, places[at]) }
    }

    private fun gate(region: Frame, side: RouteSide, along: Double): RouteEnd = when (side) {
        RouteSide.Left -> RouteEnd(region.x, along, side, region.key)
        RouteSide.Right -> RouteEnd(region.x + region.width, along, side, region.key)
        RouteSide.Top -> RouteEnd(along, region.y, side, region.key)
        RouteSide.Bottom -> RouteEnd(along, region.y + region.height, side, region.key)
    }

    private fun spaced(wanted: List<Double>, low: Double, high: Double): List<Double> {
        val pitch = min(Pitch, (high - low) / max(1, wanted.size - 1))
        var next = low
        return wanted.mapIndexed { at, value ->
            val last = high - (wanted.lastIndex - at) * pitch
            value.coerceIn(next, max(next, last)).also { next = it + pitch }
        }
    }

    /** One gate of one trunk. A region's title runs along its top, so gates use the other three sides. */
    private inner class Door(val key: TrunkKey, val exit: Boolean) {
        val region = regions.getValue(if (exit) key.from else key.to)
        private val far = regions.getValue(if (exit) key.to else key.from)
        val side: RouteSide = when {
            far.x >= region.x + region.width -> RouteSide.Right
            far.x + far.width <= region.x -> RouteSide.Left
            far.y >= region.y + region.height -> RouteSide.Bottom
            middle(far, level = true) < middle(region, level = true) -> RouteSide.Left
            else -> RouteSide.Right
        }

        fun wanted(level: Boolean): Double = middle(far, level)
    }

    private companion object {
        const val Inset = 32.0
        const val Pitch = 36.0

        fun middle(frame: Frame, level: Boolean) = if (level) frame.x + frame.width / 2 else frame.y + frame.height / 2
    }
}
