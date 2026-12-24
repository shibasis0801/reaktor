package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.wire.BlockBuilder

/** The dictionary is local to the image. No dictionary ordinal crosses a layer boundary. */
internal class LayerWriter(
    private val rows: List<LayerRow>,
    private val deadUnits: Set<Int>,
    private val names: Map<ULong, String> = emptyMap(),
    private val paths: List<String> = emptyList(),
) {
    private val ids = LinkedHashMap<ULong, Int>()
    private val named = paths.isNotEmpty() || names.isNotEmpty()
    private val unitCount = if (named) paths.size + 1 else rows.size
    private val edges = rows.sumOf { it.targets.size.toLong() }
    private val limit = RsLimits().maxBytes

    fun encode(): ByteArray {
        require(rows.size * 16L + edges * 2L <= limit) { "Layer exceeds the image limit" }
        require(deadUnits.all { it in 0 until unitCount }) { "Unit outside the layer" }
        for ((index, row) in rows.withIndex()) {
            require(row.unit in 0 until unitCount) { "Unit outside the layer" }
            require(ids.put(row.symbol, index) == null) { "Duplicate symbol within a layer" }
        }
        for (row in rows) {
            for (target in row.targets) ids.getOrPut(target) { ids.size }
        }
        val indexed = if (ids.size <= 65536) LayerLayout.Compact else LayerLayout.Wide
        val indexedBytes = edges * indexed.width + (ids.size - rows.size) * 8L
        val layout = if (named || indexedBytes + 160 < edges * 8) indexed else LayerLayout.Direct
        val bytes = estimate(layout)
        require(bytes <= limit) { "Layer exceeds the image limit" }
        return write(layout, layout.builder(bytes.toInt()))
    }

    private fun estimate(layout: LayerLayout): Long {
        val masks = (deadWords(unitCount) + filterWords(rows.size)) * 8L
        val external = if (layout == LayerLayout.Direct) 0L else (ids.size - rows.size) * 8L
        val strings = names.values.sumOf(::stringBytes) + paths.sumOf(::stringBytes)
        return 1024L + rows.size * 16L + edges * layout.width + masks + external + strings
    }

    private fun stringBytes(value: String): Long {
        val length = value.encodeToByteArray(throwOnInvalidSequence = true).size
        return if (length <= 12) 16L else 16L + ((length + 7L) and -8L)
    }

    private fun write(layout: LayerLayout, builder: BlockBuilder): ByteArray {
        val shape = layout.shape
        val root = builder.allocHeap(shape.rowSize, shape.alignment)
        builder.setRootRef(1, root / 8)
        fun allocate(name: String, count: Int, width: Int): Int {
            val (start, ref) = builder.allocArray(count, width, minOf(width, 8))
            builder.putI32(root + shape.fieldOffset(name), ref)
            return start
        }
        val symbols = allocate("symbols", rows.size, 8)
        val offsets = allocate("offsets", rows.size + 1, 4)
        val units = allocate("units", rows.size, 4)
        val targets = allocate("targets", edges.toInt(), layout.width)
        val dead = allocate("deadUnits", deadWords(unitCount), 8)
        val membership = allocate("membership", filterWords(rows.size), 8)
        val filter = SymbolFilter(rows.size)
        var edge = 0
        for ((index, entry) in rows.withIndex()) {
            filter.add(entry.symbol)
            builder.putI64(symbols + index * 8, entry.symbol.toLong())
            builder.putI32(units + index * 4, entry.unit)
            for (target in entry.targets) {
                writeTarget(builder, layout, targets + edge++ * layout.width, target)
            }
            builder.putI32(offsets + (index + 1) * 4, edge)
        }
        filter.write(builder, membership)
        for (unit in deadUnits) {
            val offset = dead + (unit ushr 6) * 8
            val word = LittleEndianOps.getI64(builder.rawBuffer, offset) or (1L shl (unit and 63))
            builder.putI64(offset, word)
        }
        if (layout != LayerLayout.Direct) writeDictionary(builder, ::allocate)
        return builder.finish()
    }

    private fun writeTarget(builder: BlockBuilder, layout: LayerLayout, offset: Int, target: ULong) {
        when (layout) {
            LayerLayout.Direct -> builder.putI64(offset, target.toLong())
            LayerLayout.Compact -> builder.putU16(offset, ids.getValue(target))
            LayerLayout.Wide -> builder.putI32(offset, ids.getValue(target))
        }
    }

    private fun writeDictionary(builder: BlockBuilder, allocate: (String, Int, Int) -> Int) {
        val external = allocate("external", ids.size - rows.size, 8)
        val addresses = allocate("names", names.size, 16)
        val files = allocate("paths", paths.size, 16)
        for ((symbol, id) in ids) {
            if (id >= rows.size) builder.putI64(external + (id - rows.size) * 8, symbol.toLong())
            if (named) builder.writeStr16(addresses + id * 16, names.getValue(symbol))
        }
        for ((index, path) in paths.withIndex()) builder.writeStr16(files + index * 16, path)
    }
}
