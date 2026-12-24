package dev.shibasis.reaktor.surface

interface ItemSource<out T> : CollectionItems {
    operator fun get(index: Int): T
    fun originalKey(index: Int): String = key(index)
}

interface TreeSource<out T> : ItemSource<T>, TreeItems

fun interface SurfaceDiagnostics {
    fun duplicateKeys(keys: Set<String>)

    companion object {
        val None = SurfaceDiagnostics {}
    }
}

fun <T> listSource(
    items: List<T>,
    key: (T) -> String,
    text: (T) -> String? = { null },
    enabled: (T) -> Boolean = { true },
    selectable: (T) -> Boolean = { true },
    checked: (T) -> Boolean? = { null },
    diagnostics: SurfaceDiagnostics = SurfaceDiagnostics.None,
    activateOnPress: (T) -> Boolean = { false },
): ItemSource<T> = ListSource(items, key, text, enabled, selectable, checked, diagnostics, activateOnPress)

fun <T> treeSource(
    roots: List<T>,
    key: (T) -> String,
    children: (T) -> List<T>,
    expanded: Set<String>,
    text: (T) -> String? = { null },
    enabled: (T) -> Boolean = { true },
    selectable: (T) -> Boolean = { true },
    diagnostics: SurfaceDiagnostics = SurfaceDiagnostics.None,
    activateOnPress: (T) -> Boolean = { false },
    filter: ((T) -> Boolean)? = null,
    expandable: (T) -> Boolean = { children(it).isNotEmpty() },
): TreeSource<T> {
    val items = ArrayList<T>()
    var depths = IntArray(16)
    var parents = IntArray(16)
    var rowCount = 0
    val opened: MutableSet<String>? = if (filter != null) HashSet(expanded) else null
    val openSnapshot: Set<String> = opened ?: if (expanded.isEmpty()) emptySet() else HashSet(expanded)

    fun push(item: T, depth: Int, parent: Int): Int {
        val index = rowCount
        if (index == depths.size) {
            val grown = depths.size * 2
            depths = depths.copyOf(grown)
            parents = parents.copyOf(grown)
        }
        items.add(item)
        depths[index] = depth
        parents[index] = parent
        rowCount = index + 1
        return index
    }

    fun visit(item: T, depth: Int, parent: Int): Boolean {
        val index = push(item, depth, parent)
        var cachedKey: String? = null
        val traverseChildren = if (filter != null) {
            true
        } else {
            val k = key(item)
            cachedKey = k
            k in expanded
        }
        if (traverseChildren) {
            val childItems = children(item)
            for (i in childItems.indices) visit(childItems[i], depth + 1, index)
        }
        val descendants = rowCount > index + 1
        if (filter != null && !filter(item) && !descendants) {
            items.removeAt(index)
            rowCount = index
            return false
        }
        if (filter != null && descendants) {
            opened!!.add(cachedKey ?: key(item))
        }
        return true
    }

    for (i in roots.indices) visit(roots[i], 0, -1)
    return TreeRows(
        listSource(items, key, text, enabled, selectable, diagnostics = diagnostics, activateOnPress = activateOnPress),
        depths,
        parents,
        expandable,
        openSnapshot,
    )
}

private class KeyIndex(
    val originals: List<String>,
    val keys: List<String>,
    val positions: Map<String, Int>,
)

private class ListSource<T>(
    private val items: List<T>,
    private val keyOf: (T) -> String,
    private val textOf: (T) -> String?,
    private val enabledOf: (T) -> Boolean,
    private val selectableOf: (T) -> Boolean,
    private val checkedOf: (T) -> Boolean?,
    private val diagnostics: SurfaceDiagnostics,
    private val activateOnPressOf: (T) -> Boolean,
) : ItemSource<T> {
    private val index by lazy { buildKeyIndex() }

    // Single-pass index build: pre-sized backing structures avoid intermediate sets/maps
    // and repeated rehashes on the common unique-key path.
    private fun buildKeyIndex(): KeyIndex {
        val count = items.size
        if (count == 0) return KeyIndex(emptyList(), emptyList(), emptyMap())
        val mapCapacity = (count * 4) / 3 + 2
        val originals = ArrayList<String>(count)
        val positions = HashMap<String, Int>(mapCapacity)
        var firstDuplicate = -1
        for (i in 0 until count) {
            val raw = keyOf(items[i])
            originals.add(raw)
            if (firstDuplicate < 0) {
                val previous = positions.put(raw, i)
                if (previous != null) {
                    positions[raw] = previous
                    firstDuplicate = i
                }
            }
        }
        if (firstDuplicate < 0) {
            return KeyIndex(originals, originals, positions)
        }
        val occupied = HashSet<String>(mapCapacity)
        for (i in 0 until count) occupied.add(originals[i])
        val occurrences = HashMap<String, Int>(mapCapacity)
        val repeated = LinkedHashSet<String>()
        val unique = ArrayList<String>(count)
        positions.clear()
        for (i in 0 until count) {
            val raw = originals[i]
            val occurrence = (occurrences[raw] ?: 0) + 1
            occurrences[raw] = occurrence
            val resolved = if (occurrence == 1) {
                raw
            } else {
                repeated.add(raw)
                var suffix = occurrence
                var candidate = "$raw#$suffix"
                while (!occupied.add(candidate)) candidate = "$raw#${++suffix}"
                candidate
            }
            unique.add(resolved)
            positions[resolved] = i
        }
        if (repeated.isNotEmpty()) diagnostics.duplicateKeys(repeated)
        return KeyIndex(originals, unique, positions)
    }

    override val size: Int get() = items.size
    override fun get(index: Int): T = items[index]
    override fun key(index: Int): String = this.index.keys[index]
    override fun originalKey(index: Int): String = this.index.originals[index]
    override fun indexOf(key: String): Int = index.positions[key] ?: -1
    override fun enabled(index: Int): Boolean = enabledOf(items[index])
    override fun text(index: Int): String? = textOf(items[index])
    override fun selectable(index: Int): Boolean = selectableOf(items[index])
    override fun checked(index: Int): Boolean? = checkedOf(items[index])
    override fun activateOnPress(index: Int): Boolean = activateOnPressOf(items[index])
}

private class TreeRows<T>(
    rows: ItemSource<T>,
    private val depths: IntArray,
    private val parents: IntArray,
    private val expandable: (T) -> Boolean,
    private val open: Set<String>,
) : TreeSource<T>, ItemSource<T> by rows {
    override fun depth(index: Int): Int {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return depths[index]
    }
    override fun parent(index: Int): Int {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return parents[index]
    }
    override fun expandable(index: Int): Boolean = expandable(get(index))
    override fun expanded(index: Int): Boolean = originalKey(index) in open
}
