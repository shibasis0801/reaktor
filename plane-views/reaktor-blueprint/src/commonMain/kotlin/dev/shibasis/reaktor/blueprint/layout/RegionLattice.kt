package dev.shibasis.reaktor.blueprint.layout

import dev.shibasis.reaktor.blueprint.BlueprintBody
import dev.shibasis.reaktor.blueprint.FixedPlacement
import kotlin.math.ceil
import kotlin.math.max

/**
 * A region of equal cards. Members take free slots in the order given. [held] is an earlier [LatticeLayout.slots]: a
 * member in it keeps its slot, and the region keeps its size while it still has room.
 */
data class LatticeRegion(val key: String, val members: List<String>, val held: Map<String, Int> = emptyMap())

/**
 * The card every slot holds, the streets between slots, and the margins that leave room for titles and wires.
 * [above] is the room over a lower shelf, where its region names stand when the whole map is in view.
 */
data class LatticeSpec(
    val card: BlueprintBody = BlueprintBody(272.0, 92.0),
    val street: Double = 88.0,
    val gap: Double = 44.0,
    val side: Double = 48.0,
    val top: Double = 96.0,
    val between: Double = 120.0,
    val above: Double = 250.0,
) {
    internal val across: Double get() = card.width + street
    internal val down: Double get() = card.height + gap

    internal fun width(columns: Int): Double = columns * across - street + side * 2

    internal fun height(rows: Int): Double = rows * down - gap + top + side
}

/** Where everything lies. [slots] has each member's slot and, under a region's own key, how many it has room for. */
class LatticeLayout(
    val cards: Map<String, FixedPlacement>,
    val regions: Map<String, FixedPlacement>,
    val slots: Map<String, Int>,
)

/**
 * Places regions of equal cards on one fixed lattice. The answer depends on the regions and [LatticeSpec] alone, never
 * on a window. Every region keeps spare slots, so a new member normally moves nothing.
 */
class RegionLattice(private val spec: LatticeSpec = LatticeSpec()) {
    fun place(regions: List<LatticeRegion>, aspect: Double): LatticeLayout {
        val sized = regions.filter { it.members.isNotEmpty() }.map(::Sized)
            .sortedWith(compareByDescending<Sized> { it.capacity }.thenBy { it.region.key })
        val shelves = best(sized, aspect)
        val cards = LinkedHashMap<String, FixedPlacement>()
        val boxes = LinkedHashMap<String, FixedPlacement>()
        val slots = LinkedHashMap<String, Int>()
        var y = 0.0
        shelves.forEach { shelf ->
            var x = 0.0
            shelf.regions.forEach { item ->
                val columns = item.columns(shelf.rows)
                boxes[item.region.key] = FixedPlacement(x, y, spec.width(columns), spec.height(shelf.rows))
                slots[item.region.key] = item.capacity
                item.slots.forEach { (member, slot) ->
                    slots[member] = slot
                    cards[member] = slot(x, y, slot, shelf.rows)
                }
                x += spec.width(columns) + spec.between
            }
            y += spec.height(shelf.rows) + spec.above
        }
        return LatticeLayout(cards, boxes, slots)
    }

    /** Slots run down a column and then on to the next, so an ordered region reads from left to right. */
    private fun slot(x: Double, y: Double, slot: Int, rows: Int) = FixedPlacement(
        x = x + spec.side + slot / rows * spec.across,
        y = y + spec.top + slot % rows * spec.down,
        width = spec.card.width,
        height = spec.card.height,
    )

    /** The shelves that show the whole map largest in a window of this [aspect]. */
    private fun best(regions: List<Sized>, aspect: Double): List<Shelf> {
        if (regions.isEmpty()) return emptyList()
        val widest = regions.sumOf { spec.width(it.columns(1)) }
        val options = (1..regions.size).flatMap { count ->
            val split = split(regions, count)
            generateSequence(spec.width(1)) { it + spec.across }.takeWhile { it < widest + spec.across }
                .map { width -> split.map { shelf(it, width) } }
        }
        return options.minBy { shelves -> max(shelves.maxOf(::width) / aspect, height(shelves)) }
    }

    private fun split(regions: List<Sized>, count: Int): List<List<Sized>> {
        val total = regions.sumOf { it.capacity }
        var before = 0
        return regions.groupBy { item ->
            val middle = before + item.capacity / 2.0
            before += item.capacity
            (middle * count / total).toInt()
        }.values.toList()
    }

    private fun shelf(regions: List<Sized>, width: Double): Shelf {
        val tallest = regions.maxOf { it.capacity }
        val rows = (1..tallest).firstOrNull { width(Shelf(regions, it)) <= width } ?: tallest
        return Shelf(regions, rows)
    }

    private fun width(shelf: Shelf): Double =
        shelf.regions.sumOf { spec.width(it.columns(shelf.rows)) } + spec.between * (shelf.regions.size - 1)

    private fun height(shelves: List<Shelf>): Double =
        shelves.sumOf { spec.height(it.rows) } + spec.above * (shelves.size - 1)

    private class Shelf(val regions: List<Sized>, val rows: Int)

    private class Sized(val region: LatticeRegion) {
        val slots: Map<String, Int> = assign()
        val capacity: Int = max(region.members.size, (slots.values.maxOrNull() ?: 0) + 1).let { needed ->
            region.held[region.key]?.takeIf { it >= needed } ?: roomFor(needed)
        }

        fun columns(rows: Int): Int = ceil(capacity / rows.toDouble()).toInt()

        private fun assign(): Map<String, Int> {
            val taken = HashSet<Int>()
            val kept = region.members.mapNotNull { member ->
                region.held[member]?.takeIf { it >= 0 && taken.add(it) }?.let { member to it }
            }.toMap()
            val free = generateSequence(0) { it + 1 }.filter { it !in taken }.iterator()
            return region.members.associateWith { kept[it] ?: free.next() }
        }

        /** Room grows in steps of about a fifth, so that a region keeps its size while members come and go. */
        private fun roomFor(members: Int): Int {
            var step = 2
            while (step * 8 <= members) step *= 2
            return (members / step + 1) * step
        }
    }
}
