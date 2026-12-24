package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.Admission
import dev.shibasis.reaktor.struct.BlockTemplate
import dev.shibasis.reaktor.struct.VerifiedImage
import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

/** Outgoing edges for one symbol, owned by a layer-local unit. */
data class LayerRow(val symbol: ULong, val targets: List<ULong>, val unit: Int)

/** A named row owns a complete adjacency list. Paths identify replacement units across layers. */
data class SymbolRow(val symbol: String, val targets: List<String>, val path: String)

/** First eight SHA-256 bytes in network order, matching the semantic index. Verify the address on a hit. */
fun symbolHash(address: String): ULong {
    require(address.isNotBlank()) { "Blank symbol address" }
    val digest = Sha256.hash(address.encodeToByteArray(throwOnInvalidSequence = true))
    var result = 0uL
    for (index in 0 until 8) result = (result shl 8) or digest[index].toUByte().toULong()
    return result
}

/** Verified, read-only compressed sparse rows indexed by unsigned symbol hashes. */
class LayerRoot private constructor(internal val columns: LayerColumns) {
    val image: VerifiedImage get() = columns.image
    val bytes: ByteArray get() = image.bytes
    val size: Int get() = columns.size

    fun query(symbol: ULong): List<ULong>? = liveIndex(symbol)?.let { targets(it) }

    fun query(symbol: String): List<String>? =
        liveIndex(symbolHash(symbol), symbol)?.let { names(it) }

    private fun liveIndex(symbol: ULong, name: String? = null): Int? {
        val index = lookup(symbol, name)
        return index.takeIf { it >= 0 && !columns.masked(it) }
    }

    internal fun lookup(symbol: ULong, name: String? = null): Int {
        if (!columns.mayContain(symbol)) return -1
        val index = binarySearch(size) { columns.key(it).compareTo(symbol) }
        if (index < 0 || name == null) return index
        return if (columns.named && columns.name(index) == name) index else -1
    }

    internal fun covers(path: String): Boolean =
        binarySearch(columns.pathCount) { columns.path(it).compareTo(path) } >= 0

    internal fun targets(index: Int): List<ULong> = EdgeView(columns, index, columns::target)

    internal fun names(index: Int): List<String> = EdgeView(columns, index, columns::targetName)

    companion object {
        /** Constructs a deterministic layer with dead unit IDs in the range of row indices. */
        fun build(rows: List<LayerRow>, deadUnits: Set<Int> = emptySet()): LayerRoot =
            publish(LayerWriter(rows.sortedBy { it.symbol }, deadUnits))

        /** A covered path with no rows deletes the old file. Removed symbols shadow prior definitions by key. */
        fun buildNamed(
            rows: List<SymbolRow>,
            coveredPaths: Set<String> = emptySet(),
            removed: Set<String> = emptySet(),
        ): LayerRoot {
            val paths = (coveredPaths + rows.map { it.path }).sorted()
            require(paths.none { it.isBlank() }) { "Blank unit path" }
            val keys = HashMap<String, ULong>()
            val names = HashMap<ULong, String>()
            fun intern(name: String): ULong = keys.getOrPut(name) {
                val key = symbolHash(name)
                require(names.put(key, name) == null) { "Ambiguous symbol hash" }
                key
            }
            val entries = rows.mapTo(ArrayList<LayerRow>()) { row ->
                val targets = object : AbstractList<ULong>() {
                    override val size = row.targets.size
                    override fun get(index: Int): ULong = intern(row.targets[index])
                }
                LayerRow(intern(row.symbol), targets, paths.binarySearch(row.path))
            }
            for (name in removed) entries.add(LayerRow(intern(name), emptyList(), paths.size))
            entries.sortBy { it.symbol }
            val dead = if (removed.isEmpty()) emptySet() else setOf(paths.size)
            return publish(LayerWriter(entries, dead, names, paths))
        }

        private fun publish(writer: LayerWriter): LayerRoot {
            val image = BlockTemplate.admitOwned(writer.encode(), ROOT_SHAPE_ID, Admission.REMOTE, RsLimits())
            return checkNotNull(image?.let { admit(it) }) { "Layer writer emitted an invalid image" }
        }

        /** Validates the exact layer schema and the CSR invariants before exposing queries. */
        fun admit(bytes: ByteArray, admission: Admission = Admission.REMOTE): LayerRoot? {
            val image = BlockTemplate.admit(bytes, ROOT_SHAPE_ID, admission) ?: return null
            return admit(image)
        }

        /** Reuse an admitted stream candidate and its chunk sidecar without exporting and copying the block. */
        fun admit(image: VerifiedImage): LayerRoot? {
            if (image.rootShapeId != ROOT_SHAPE_ID) return null
            val root = image.readI32(StructSpec.HDR_OFF_ROOT_ANY)
            if (root and 0xff != SlotKind.REF.code) return null
            val layout = LayerLayout.of(image) ?: return null
            val columns = LayerColumns(image, layout)
            return if (columns.validate()) LayerRoot(columns) else null
        }

        private const val ROOT_SHAPE_ID = 1
    }
}

private inline fun binarySearch(size: Int, compare: (Int) -> Int): Int {
    var low = 0
    var high = size - 1
    while (low <= high) {
        val middle = low + (high - low) / 2
        val order = compare(middle)
        when {
            order < 0 -> low = middle + 1
            order > 0 -> high = middle - 1
            else -> return middle
        }
    }
    return -1
}

/** Keeps the owned image alive. Subscript checks must happen before adding the CSR offset. */
private class EdgeView<T>(
    columns: LayerColumns,
    index: Int,
    private val read: (Int) -> T,
) : AbstractList<T>(), RandomAccess {
    private val start = columns.offset(index)
    override val size = columns.offset(index + 1) - start

    override fun get(index: Int): T {
        if (index !in indices) throw IndexOutOfBoundsException("Edge $index outside row of size $size")
        return read(start + index)
    }
}

internal fun deadWords(rows: Int): Int = ((rows.toLong() + 63) / 64).toInt()
