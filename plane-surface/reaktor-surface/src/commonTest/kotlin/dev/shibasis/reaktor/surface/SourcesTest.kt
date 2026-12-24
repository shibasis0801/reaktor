package dev.shibasis.reaktor.surface

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourcesTest {
    @Test
    fun repeatedKeysAreUniqueCollisionSafeAndReportedOnce() {
        val reports = mutableListOf<Set<String>>()
        val source = listSource(listOf("port", "port", "port#2", "port", ""), { it },
            diagnostics = SurfaceDiagnostics { reports += it })
        assertEquals(listOf("port", "port#3", "port#2", "port#4", ""), (0 until source.size).map(source::key))
        assertEquals(0, source.indexOf("port"))
        assertEquals("port", source.originalKey(1))
        repeat(5) { source.key(1); source.indexOf("port") }
        assertEquals(listOf(setOf("port")), reports)
    }

    @Test
    fun repeatedTreeKeysKeepTheirDepthParentsAndExpansion() {
        val reports = mutableListOf<Set<String>>()
        val roots = listOf(Node("a", listOf(Node("child"))), Node("a", listOf(Node("child"))))
        val source = treeSource(roots, { it.key }, { it.children }, setOf("a"),
            diagnostics = SurfaceDiagnostics { reports += it })
        assertEquals(listOf("a", "child", "a#2", "child#2"), (0 until source.size).map(source::key))
        assertEquals(listOf(-1, 0, -1, 2), (0 until source.size).map(source::parent))
        assertEquals(listOf(true, false, true, false), (0 until source.size).map(source::expanded))
        assertEquals(0, source.indexOf("a"))
        assertEquals(listOf(setOf("a", "child")), reports)
    }

    @Test
    fun filteringKeepsMatchingPathsAndDoesNotChangeRememberedExpansion() {
        val open = setOf("b")
        val source = treeSource(tree, { it.key }, { it.children }, open, filter = { it.key == "a1x" || it.key == "b1" })
        assertEquals(listOf("a", "a1", "a1x", "b", "b1"), (0 until source.size).map(source::key))
        assertEquals(listOf(-1, 0, 1, -1, 3), (0 until source.size).map(source::parent))
        assertTrue(source.expanded(0))
        assertTrue(source.expanded(1))
        val restored = treeSource(tree, { it.key }, { it.children }, open)
        assertEquals(listOf("a", "b", "b1", "c"), (0 until restored.size).map(restored::key))
        val empty = treeSource(tree, { it.key }, { it.children }, open, filter = { false })
        assertEquals(0, empty.size)
    }

    @Test
    fun unloadedFoldersHaveDisclosureWithoutReadingTheirChildren() {
        var reads = 0
        val source = treeSource(listOf("folder", "file"), { it }, { reads++; emptyList() }, emptySet(),
            expandable = { it == "folder" })
        assertEquals(0, reads)
        assertTrue(source.expandable(0))
        assertFalse(source.expandable(1))
        assertEquals(0, reads)
        val opened = treeSource(listOf("folder"), { it }, { reads++; listOf("file") }, setOf("folder"),
            expandable = { it == "folder" })
        assertEquals(1, reads)
        assertEquals(listOf("folder", "file"), (0 until opened.size).map(opened::key))
    }

    private class Node(val key: String, val children: List<Node> = emptyList())

    private val tree = listOf(
        Node("a", listOf(Node("a1", listOf(Node("a1x"))), Node("a2"))),
        Node("b", listOf(Node("b1"))),
        Node("c"),
    )

    @Test
    fun aListSourceBuildsItsKeyIndexOnTheFirstLookupAndKeepsIt() {
        var keyed = 0
        val source = listSource((0 until 1000).toList(), { "item-$it".also { keyed++ } })
        assertEquals(1000, source.size)
        assertEquals(42, source[42])
        assertEquals("item-7", source.key(7))
        assertEquals(1000, keyed)
        assertEquals(500, source.indexOf("item-500"))
        assertEquals(1000, keyed)
        assertEquals(3, source.indexOf("item-3"))
        assertEquals(-1, source.indexOf("missing"))
        assertEquals(1000, keyed)
        assertTrue(source.enabled(0))
        assertNull(source.text(0))
    }

    @Test
    fun aListSourceReadsTextAndEnabledFromItsItems() {
        val source = listSource(listOf("Alpha", "beta"), { it.lowercase() }, text = { it }, enabled = { it.first().isUpperCase() })
        assertEquals(listOf("alpha", "beta"), (0 until source.size).map(source::key))
        assertEquals("Alpha", source.text(0))
        assertEquals(listOf(true, false), (0 until source.size).map(source::enabled))
        assertEquals(listOf(true, true), (0 until source.size).map(source::selectable))
        val headed = treeSource(tree, { it.key }, { it.children }, setOf("a"), selectable = { it.children.isEmpty() })
        assertEquals(listOf(false, false, true, false, true), (0 until headed.size).map(headed::selectable))
    }

    @Test
    fun aTreeSourceFlattensOnlyTheExpandedBranches() {
        val visited = mutableListOf<String>()
        val source = treeSource(tree, { it.key }, { node -> node.children.also { visited += node.key } }, expanded = setOf("a"))
        assertEquals(listOf("a"), visited)
        val rows = 0 until source.size
        assertEquals(listOf("a", "a1", "a2", "b", "c"), rows.map(source::key))
        assertEquals(listOf(0, 1, 1, 0, 0), rows.map(source::depth))
        assertEquals(listOf(-1, 0, 0, -1, -1), rows.map(source::parent))
        assertEquals(listOf(true, false, false, false, false), rows.map(source::expanded))
        assertEquals(listOf(true, true, false, true, false), rows.map(source::expandable))
        assertEquals("a2", source[2].key)
        assertEquals(3, source.indexOf("b"))
        assertEquals(-1, source.indexOf("a1x"))
    }

    @Test
    fun expandingABranchAddsItsRowsAndAHiddenExpandedBranchStaysHidden() {
        val deeper = treeSource(tree, { it.key }, { it.children }, setOf("a", "a1", "b"))
        val rows = 0 until deeper.size
        assertEquals(listOf("a", "a1", "a1x", "a2", "b", "b1", "c"), rows.map(deeper::key))
        assertEquals(listOf(0, 1, 2, 1, 0, 1, 0), rows.map(deeper::depth))
        assertEquals(listOf(-1, 0, 1, 0, -1, 4, -1), rows.map(deeper::parent))
        val hidden = treeSource(tree, { it.key }, { it.children }, setOf("a1"))
        assertEquals(listOf("a", "b", "c"), (0 until hidden.size).map(hidden::key))
    }

    @Test
    fun chainedDuplicateCollisionsAndLargeUniqueFastPathStayExact() {
        val reports = mutableListOf<Set<String>>()
        val tricky = listSource(
            listOf("a", "a#2", "a", "a#3", "a", "b", "b"),
            { it },
            diagnostics = SurfaceDiagnostics { reports += it },
        )
        assertEquals(listOf("a", "a#2", "a#4", "a#3", "a#5", "b", "b#2"), (0 until tricky.size).map(tricky::key))
        assertEquals(listOf("a", "a#2", "a", "a#3", "a", "b", "b"), (0 until tricky.size).map(tricky::originalKey))
        for (i in 0 until tricky.size) assertEquals(i, tricky.indexOf(tricky.key(i)))
        assertEquals(listOf(setOf("a", "b")), reports)

        val largeCount = 20_000
        var keyed = 0
        val large = listSource((0 until largeCount).toList(), { keyed++; "k-$it" })
        assertEquals(0, keyed)
        assertEquals("k-0", large.key(0))
        assertEquals(largeCount, keyed)
        assertEquals(19_999, large.indexOf("k-19999"))
        assertEquals("k-12345", large.originalKey(12_345))
        assertEquals(-1, large.indexOf("missing"))
        assertEquals(largeCount, keyed)
    }
}
