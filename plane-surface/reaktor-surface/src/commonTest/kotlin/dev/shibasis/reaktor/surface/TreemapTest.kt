package dev.shibasis.reaktor.surface

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TreemapTest {
    @Test fun areasAreProportionalAndZeroEntriesHaveNoArea() {
        val input = listOf(TreemapValue("one", 1), TreemapValue("two", 2), TreemapValue("three", 3), TreemapValue("zero", 0))
        treemap(input, 600.0, 400.0).forEach { assertTrue(abs(it.width * it.height - 240000.0 * it.bytes / 6) < 0.000001) }
    }

    @Test fun rectanglesStayInsideBoundsAndDoNotOverlap() {
        val cells = treemap((1..80).map { TreemapValue("$it", (it * it).toLong()) }, 900.0, 240.0)
        cells.forEach { assertTrue(it.x >= 0 && it.y >= 0 && it.width >= 0 && it.height >= 0 && it.x + it.width <= 900.000001 && it.y + it.height <= 240.000001) }
        cells.forEachIndexed { index, a -> cells.drop(index + 1).forEach { b ->
            assertTrue(a.x + a.width <= b.x + 0.000001 || b.x + b.width <= a.x + 0.000001 || a.y + a.height <= b.y + 0.000001 || b.y + b.height <= a.y + 0.000001)
        } }
    }

    @Test fun placementAndInputOrderAreStable() {
        val values = listOf(TreemapValue("c", 3), TreemapValue("a", 5), TreemapValue("b", 5))
        assertEquals(treemap(values, 640.0, 320.0), treemap(values, 640.0, 320.0))
        assertEquals(values.map { it.key }, treemap(values, 640.0, 320.0).map { it.key })
    }

    @Test fun emptyAndSingleInputsHaveDefinedGeometry() {
        assertTrue(treemap(emptyList(), 10.0, 10.0).isEmpty())
        assertEquals(listOf(TreemapCell("only", 7, 0.0, 0.0, 90.0, 40.0)), treemap(listOf(TreemapValue("only", 7)), 90.0, 40.0))
        assertEquals(0.0, treemap(listOf(TreemapValue("zero", 0)), 90.0, 40.0).single().width)
        assertEquals(0.0, treemap(listOf(TreemapValue("hidden", 7)), 0.0, 40.0).single().height)
    }

    @Test fun nestedCellsStayInsideTheirParentsBody() {
        val root = TreemapNode("app", 100, listOf(
            TreemapNode("lib", 60, listOf(TreemapNode("lib/arm64", 40), TreemapNode("lib/x86", 20))),
            TreemapNode("classes.dex", 30), TreemapNode("res", 10, listOf(TreemapNode("res/a.png", 10))),
        ))
        val cells = nestedTreemap(root, 600.0, 400.0, header = 16.0, inset = 2.0)
        val byKey = cells.associateBy { it.key }
        assertEquals(listOf("app", "lib", "lib/arm64", "lib/x86", "classes.dex", "res", "res/a.png"), cells.map { it.key })
        listOf("lib/arm64" to "lib", "lib/x86" to "lib", "lib" to "app", "classes.dex" to "app", "res/a.png" to "res").forEach { (child, parent) ->
            val c = byKey.getValue(child); val p = byKey.getValue(parent)
            assertTrue(c.x >= p.x + 2 - 0.000001 && c.y >= p.y + 16 - 0.000001 && c.x + c.width <= p.x + p.width - 2 + 0.000001 && c.y + c.height <= p.y + p.height - 2 + 0.000001)
            assertEquals(p.depth + 1, c.depth)
        }
        assertTrue(byKey.getValue("lib").group && !byKey.getValue("classes.dex").group)
    }

    @Test fun nestedLimitKeepsTheLargestCellsAndEveryKeptCellsParent() {
        val root = TreemapNode("root", 1000, (1..40).map { group -> TreemapNode("g$group", 25, (1..5).map { TreemapNode("g$group/$it", 5) }) })
        val all = nestedTreemap(root, 800.0, 600.0, depth = 2)
        val kept = nestedTreemap(root, 800.0, 600.0, depth = 2, limit = 30)
        assertEquals(30, kept.size)
        assertEquals("root", kept.first().key)
        kept.filter { '/' in it.key }.forEach { child -> assertTrue(kept.any { it.key == child.key.substringBefore('/') }) }
        assertEquals(all.filter { it.key in kept.map(NestedTreemapCell::key) }, kept)
    }

    @Test fun nestedDepthStopsOpeningGroups() {
        val root = TreemapNode("a", 4, listOf(TreemapNode("a/b", 4, listOf(TreemapNode("a/b/c", 4)))))
        assertEquals(listOf("a"), nestedTreemap(root, 300.0, 200.0, depth = 0).map { it.key })
        assertEquals(listOf("a", "a/b"), nestedTreemap(root, 300.0, 200.0, depth = 1).map { it.key })
        assertEquals(false, nestedTreemap(root, 300.0, 200.0, depth = 1).last().group)
    }
}
