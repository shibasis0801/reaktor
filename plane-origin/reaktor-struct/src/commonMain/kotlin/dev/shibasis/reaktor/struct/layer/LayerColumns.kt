package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.spec.StructSpec

/** Dictionary IDs address sorted row keys first, followed by external targets in first-use order. */
internal class LayerColumns(val image: VerifiedImage, private val layout: LayerLayout) {
    private val root = image.readI32(StructSpec.HDR_OFF_ROOT_ANY + 8) * 8
    private val symbols = column("symbols", 8)
    private val offsets = column("offsets", 4)
    private val targets = column("targets", layout.width)
    private val units = column("units", 4)
    private val dead = column("deadUnits", 8)
    private val membership = column("membership", 8)
    private val external = dictionary("external", 8)
    private val names = dictionary("names", 16)
    private val paths = dictionary("paths", 16)

    val size get() = symbols.length
    val named get() = paths.length != 0 || names.length != 0
    val pathCount get() = paths.length
    private val keyCount get() = size + external.length

    private fun column(name: String, width: Int): LayerColumn {
        val ref = image.readI32(root + layout.shape.fieldOffset(name))
        return LayerColumn(ref * 8, image.arrayLength(ref, width))
    }

    private fun dictionary(name: String, width: Int) =
        if (layout == LayerLayout.Direct) LayerColumn(0, 0) else column(name, width)

    fun key(index: Int): ULong =
        if (index < size) symbols.readLong(image, index).toULong()
        else external.readLong(image, index - size).toULong()

    fun name(index: Int): String = names.readString(image, index)

    fun path(index: Int): String = paths.readString(image, index)

    fun unit(index: Int): Int = units.readInt(image, index)

    fun masked(index: Int): Boolean {
        val unit = unit(index)
        return dead.readLong(image, unit ushr 6) and (1L shl (unit and 63)) != 0L
    }

    fun offset(index: Int): Int = offsets.readInt(image, index)

    private fun targetId(edge: Int): Int =
        if (layout == LayerLayout.Compact) targets.readShort(image, edge) else targets.readInt(image, edge)

    fun target(edge: Int): ULong =
        if (layout == LayerLayout.Direct) targets.readLong(image, edge).toULong() else key(targetId(edge))

    fun targetName(edge: Int): String = name(targetId(edge))

    fun mayContain(symbol: ULong): Boolean = membership.mayContain(image, symbol)

    fun validate(): Boolean {
        val unitCount = if (named) pathCount + 1 else size
        return validDimensions(unitCount) && validDictionary() && validRows(unitCount)
    }

    private fun validDimensions(unitCount: Int): Boolean {
        if (offsets.length != size + 1 || units.length != size || dead.length != deadWords(unitCount)) return false
        if (offset(0) != 0 || offset(size) != targets.length || membership.length != filterWords(size)) return false
        val used = unitCount and 63
        return used == 0 || dead.readLong(image, dead.length - 1) ushr used == 0L
    }

    private fun validRows(unitCount: Int): Boolean {
        val filter = SymbolFilter(size)
        for (index in 0 until size) {
            if (offset(index + 1) !in offset(index)..targets.length) return false
            if (index > 0 && key(index) <= key(index - 1)) return false
            if (unit(index) !in 0 until unitCount) return false
            if (named && masked(index) != (unit(index) == pathCount)) return false
            filter.add(key(index))
        }
        return filter.matches(image, membership)
    }

    private fun validDictionary(): Boolean {
        if (layout == LayerLayout.Direct) return true
        if (layout == LayerLayout.Compact && keyCount > 65536) return false
        for (edge in 0 until targets.length) {
            if (targetId(edge) !in 0 until keyCount) return false
        }
        if (!named) return true
        if (names.length != keyCount) return false
        return validStrings(names) { index, address -> symbolHash(address) == key(index) } &&
            validStrings(paths) { index, value -> index == 0 || value > path(index - 1) }
    }

    // An interned pointer may be reused. Bound decoding work before hashing or comparing repeated large values.
    private inline fun validStrings(column: LayerColumn, valid: (Int, String) -> Boolean): Boolean {
        var budget = image.imageLength
        for (index in 0 until column.length) {
            budget -= column.stringLength(image, index)
            if (budget < 0) return false
            val value = column.readString(image, index)
            if (value.isBlank() || !valid(index, value)) return false
        }
        return true
    }
}
