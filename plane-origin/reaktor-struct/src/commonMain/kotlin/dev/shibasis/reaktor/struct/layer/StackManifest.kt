package dev.shibasis.reaktor.struct.layer

/** Immutable snapshot, oldest first. Merge the cheapest adjacent pair before exposing a ninth layer. */
class StackManifest(layers: List<LayerRoot>) {
    private val stack = bound(layers)
    val depth: Int get() = stack.size

    fun append(layer: LayerRoot): StackManifest = StackManifest(stack + layer)

    fun query(symbol: ULong): List<ULong>? = lookup(symbol, null) { layer, row -> layer.targets(row) }

    fun query(symbol: String): List<String>? = lookup(symbolHash(symbol), symbol) { layer, row -> layer.names(row) }

    private inline fun <T> lookup(key: ULong, name: String?, read: (LayerRoot, Int) -> T): T? {
        for (index in stack.indices.reversed()) {
            val layer = stack[index]
            val row = layer.lookup(key, name)
            if (row < 0) continue
            if (layer.columns.masked(row)) return null
            if (layer.columns.named && index < stack.lastIndex) {
                val path = layer.columns.path(layer.columns.unit(row))
                for (newer in index + 1..stack.lastIndex) {
                    if (stack[newer].covers(path)) return null
                }
            }
            return read(layer, row)
        }
        return null
    }

    /** Full compaction may discard tombstones. Partial compaction must shadow keys even after a move or deletion. */
    fun flatten(): LayerRoot = compact(stack, retainMasks = false)

    companion object {
        const val MAX_LAYERS = 8

        private fun bound(input: List<LayerRoot>): List<LayerRoot> {
            val layers = ArrayList<LayerRoot>(MAX_LAYERS + 1)
            for (layer in input) {
                if (layer.size == 0 && !layer.columns.named) continue
                require(layers.isEmpty() || layer.columns.named == layers.first().columns.named) {
                    "A stack must use either named or numeric keys consistently"
                }
                layers.add(layer)
                if (layers.size > MAX_LAYERS) {
                    val pair = (0 until layers.lastIndex).minBy {
                        layers[it].image.imageLength.toLong() + layers[it + 1].image.imageLength
                    }
                    layers[pair] = compact(layers.subList(pair, pair + 2), retainMasks = pair > 0)
                    layers.removeAt(pair + 1)
                    if (layers[pair].size == 0 && !layers[pair].columns.named) layers.removeAt(pair)
                }
            }
            return layers
        }

        private fun compact(layers: List<LayerRoot>, retainMasks: Boolean): LayerRoot =
            if (layers.firstOrNull()?.columns?.named == true) {
                mergeNamed(layers, retainMasks)
            } else {
                mergeNumeric(layers, retainMasks)
            }

        private fun mergeNumeric(layers: List<LayerRoot>, retainMasks: Boolean): LayerRoot {
            val rows = ArrayList<LayerRow>()
            val dead = HashSet<Int>()
            val seen = HashSet<ULong>()
            for (layer in layers.asReversed()) {
                for (row in 0 until layer.size) {
                    val key = layer.columns.key(row)
                    if (!seen.add(key)) continue
                    if (layer.columns.masked(row)) {
                        if (!retainMasks) continue
                        dead.add(rows.size)
                    }
                    rows.add(LayerRow(key, layer.targets(row), rows.size))
                }
            }
            return LayerRoot.build(rows, dead)
        }

        private fun mergeNamed(layers: List<LayerRoot>, retainMasks: Boolean): LayerRoot {
            val rows = ArrayList<SymbolRow>()
            val removed = HashSet<String>()
            val seen = HashSet<String>()
            val covered = HashSet<String>()
            for (layer in layers.asReversed()) {
                val columns = layer.columns
                for (row in 0 until layer.size) {
                    val name = columns.name(row)
                    if (!seen.add(name)) continue
                    val path = if (columns.masked(row)) null else columns.path(columns.unit(row))
                    if (path != null && path !in covered) {
                        rows.add(SymbolRow(name, layer.names(row), path))
                    } else if (retainMasks) {
                        removed.add(name)
                    }
                }
                for (index in 0 until columns.pathCount) covered.add(columns.path(index))
            }
            return LayerRoot.buildNamed(rows, if (retainMasks) covered else emptySet(), removed)
        }
    }
}
