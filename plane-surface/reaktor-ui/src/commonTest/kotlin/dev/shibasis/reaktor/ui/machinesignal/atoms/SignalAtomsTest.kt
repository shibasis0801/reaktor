package dev.shibasis.reaktor.ui.machinesignal.atoms

import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.surface.Ink
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignalAtomsTest {
    private data class RowEntry(val id: String, val name: String, val latencyMs: Int)

    private fun sampleTree(): SignalTreeState<String> = SignalTreeState(
        roots = listOf(
            SignalTreeNode(
                id = "src",
                label = "src",
                payload = "src",
                children = listOf(
                    SignalTreeNode(
                        id = "src/atoms",
                        label = "atoms",
                        payload = "src/atoms",
                        children = listOf(
                            SignalTreeNode("src/atoms/Tree.kt", "Tree.kt", "src/atoms/Tree.kt"),
                            SignalTreeNode("src/atoms/Charts.kt", "Charts.kt", "src/atoms/Charts.kt"),
                        ),
                    ),
                    SignalTreeNode("src/App.kt", "App.kt", "src/App.kt"),
                ),
            ),
            SignalTreeNode("README.md", "README.md", "README.md"),
        ),
    )

    @Test
    fun treeStateFlatteningExpansionAndCollapse() {
        val initial = sampleTree()
        assertEquals(listOf("src", "README.md"), initial.visibleRows.map { it.node.id })

        val openedSrc = initial.toggleExpanded("src")
        assertEquals(listOf("src", "src/atoms", "src/App.kt", "README.md"), openedSrc.visibleRows.map { it.node.id })
        assertEquals(listOf(0, 1, 1, 0), openedSrc.visibleRows.map { it.depth })
        assertEquals("src", openedSrc.visibleRows[1].parentId)

        val allOpen = initial.expandAll()
        assertEquals(6, allOpen.visibleRows.size)

        val allClosed = allOpen.collapseAll()
        assertEquals(listOf("src", "README.md"), allClosed.visibleRows.map { it.node.id })
    }

    @Test
    fun treeStateFilteringAutoExpandsMatchingBranches() {
        val filtered = sampleTree().withFilter("charts")
        val rows = filtered.visibleRows
        assertEquals(listOf("src", "src/atoms", "src/atoms/Charts.kt"), rows.map { it.node.id })
        assertTrue(rows[0].expanded)
        assertFalse(rows[0].matchedQuery)
        assertTrue(rows[1].expanded)
        assertFalse(rows[1].matchedQuery)
        assertTrue(rows[2].matchedQuery)

        val cleared = filtered.withFilter("")
        assertEquals(listOf("src", "README.md"), cleared.visibleRows.map { it.node.id })
    }

    @Test
    fun treeStateKeyboardNavigationWalksHierarchy() {
        val s0 = sampleTree()
        val s1 = s0.onKeyAction(SignalTreeKeyAction.MoveDown)
        assertEquals("src", s1.selectedId)

        val s2 = s1.onKeyAction(SignalTreeKeyAction.ExpandOrChild)
        assertEquals("src", s2.selectedId)
        assertTrue("src" in s2.expandedIds)

        val s3 = s2.onKeyAction(SignalTreeKeyAction.ExpandOrChild)
        assertEquals("src/atoms", s3.selectedId)

        val s4 = s3.onKeyAction(SignalTreeKeyAction.MoveDown)
        assertEquals("src/App.kt", s4.selectedId)

        val s5 = s4.onKeyAction(SignalTreeKeyAction.CollapseOrParent)
        assertEquals("src", s5.selectedId)

        val s6 = s5.onKeyAction(SignalTreeKeyAction.CollapseOrParent)
        assertFalse("src" in s6.expandedIds)
        assertEquals("src", s6.selectedId)

        val empty = SignalTreeState<String>(emptyList()).onKeyAction(SignalTreeKeyAction.MoveUp)
        assertNull(empty.selectedId)
    }

    @Test
    fun dataTableSortingFilteringAndSelection() {
        val rows = listOf(
            RowEntry("b", "Beta", 120),
            RowEntry("a", "Alpha", 40),
            RowEntry("c", "Gamma", 210),
        )
        val columns = listOf(
            SignalColumn<RowEntry>(
                id = "name",
                header = "Name",
                comparator = compareBy { it.name },
                cell = {},
            ),
            SignalColumn<RowEntry>(
                id = "latency",
                header = "Latency",
                numeric = true,
                comparator = compareBy { it.latencyMs },
                cell = {},
            ),
        )
        val sortAsc = SignalSortState("name")
        assertEquals(listOf("a", "b", "c"), sortTableRows(rows, columns, sortAsc).map { it.id })

        val sortDesc = sortAsc.toggle("name")
        assertEquals(SignalSortDirection.Descending, sortDesc.direction)
        assertEquals(listOf("c", "b", "a"), sortTableRows(rows, columns, sortDesc).map { it.id })

        val switchCol = sortDesc.toggle("latency")
        assertEquals(SignalSortState("latency", SignalSortDirection.Ascending), switchCol)
        assertEquals(listOf("a", "b", "c"), sortTableRows(rows, columns, switchCol).map { it.id })

        val filtered = filterTableRows(rows, "  gam ") { item, q -> item.name.contains(q, ignoreCase = true) }
        assertEquals(listOf("c"), filtered.map { it.id })

        assertEquals(0, nextTableSelectionIndex(rows, { it.id }, null, 1))
        assertEquals(2, nextTableSelectionIndex(rows, { it.id }, null, -1))
        assertEquals(0, nextTableSelectionIndex(rows, { it.id }, "b", 0))
        assertEquals(1, nextTableSelectionIndex(rows, { it.id }, "b", 1))
        assertEquals(2, nextTableSelectionIndex(rows, { it.id }, "c", 1))
        assertNull(nextTableSelectionIndex(emptyList<RowEntry>(), { it.id }, null, 1))
    }

    @Test
    fun chartRangeNormalizationAndBucketingHandleEdgeCases() {
        val emptyRange = computeChartRange(emptyList())
        assertEquals(0.0, emptyRange.min)
        assertEquals(1.0, emptyRange.max)
        assertEquals(4, emptyRange.ticks.size)

        val singleRange = computeChartRange(listOf(42.0), includeZero = false)
        assertTrue(singleRange.max > singleRange.min)
        val singleNorm = normalizeSeries(listOf(42.0), singleRange)
        assertEquals(1, singleNorm.size)
        assertTrue(singleNorm.first() in 0f..1f)

        val nonFiniteRange = computeChartRange(listOf(0.0, 100.0))
        val nonFiniteNorm = normalizeSeries(listOf(Double.NaN, 50.0, Double.POSITIVE_INFINITY), nonFiniteRange)
        assertEquals(0f, nonFiniteNorm[0])
        assertTrue(nonFiniteNorm[1] in 0.4f..0.6f)
        assertEquals(0f, nonFiniteNorm[2])

        assertEquals(emptyList(), bucketSeries(emptyList(), 5))
        assertEquals(listOf(7.0), bucketSeries(listOf(7.0), 5))
        val downsampled = bucketSeries(listOf(10.0, 20.0, 30.0, 40.0), 2)
        assertEquals(listOf(15.0, 35.0), downsampled)

        assertNull(nearestBucketIndex(-5f, 0f, 100f, 4))
        assertEquals(0, nearestBucketIndex(50f, 0f, 100f, 1))
        assertEquals(3, nearestBucketIndex(99f, 0f, 100f, 4))
        assertEquals(1, barGroupIndexAt(45f, 0f, 100f, 3))
        assertNull(barGroupIndexAt(110f, 0f, 100f, 3))
    }

    @Test
    fun donutWaterfallAndCompactNumberMath() {
        assertEquals(emptyList(), computeDonutFractions(emptyList()))
        val zeroFractions = computeDonutFractions(listOf(SignalDonutSegment("A", 0.0), SignalDonutSegment("B", -5.0)))
        assertEquals(listOf(0f, 0f), zeroFractions)

        val fractions = computeDonutFractions(
            listOf(
                SignalDonutSegment("Ok", 75.0, Ink.Ok),
                SignalDonutSegment("Warn", 25.0, Ink.Warn),
            ),
        )
        assertTrue(abs(fractions[0] - 0.75f) < 1e-4f)
        assertTrue(abs(fractions[1] - 0.25f) < 1e-4f)
        assertEquals(0, donutSegmentIndexAt(30f, 0f, 15f, 50f, fractions))
        assertEquals(1, donutSegmentIndexAt(-30f, -10f, 15f, 50f, fractions))
        assertNull(donutSegmentIndexAt(5f, 0f, 15f, 50f, fractions))

        val spans = computeWaterfallSpans(
            spans = listOf(
                SignalWaterfallSpan("s1", "Compile", 0.0, 40.0),
                SignalWaterfallSpan("s2", "Link", 40.0, 60.0),
                SignalWaterfallSpan("s3", "Tiny", 99.9, 0.05),
            ),
            totalDurationMs = 100.0,
        )
        assertEquals(0f, spans[0].startFraction)
        assertTrue(abs(spans[0].widthFraction - 0.4f) < 1e-4f)
        assertTrue(abs(spans[1].startFraction - 0.4f) < 1e-4f)
        assertTrue(spans[2].widthFraction >= 0.01f)

        assertEquals("0", formatCompactNumber(Double.NaN))
        assertEquals("7", formatCompactNumber(7.0))
        assertEquals("42.5", formatCompactNumber(42.5))
        assertEquals("12.4K", formatCompactNumber(12_400.0))
        assertEquals("1.3M", formatCompactNumber(1_260_000.0))

        assertEquals("0ms", formatDurationMs(0.0))
        assertEquals("420ms", formatDurationMs(420.0))
        assertEquals("12.4s", formatDurationMs(12_400.0))
        assertEquals("5m 42s", formatDurationMs(342_400.0))
        assertEquals("1m 00s", formatDurationMs(59_960.0))
        assertEquals("—", formatDurationMs(Double.NaN))
        assertFalse("Kms" in formatDurationMs(342_400.0))

        val roundedPct = computeDonutPercentages(listOf(0.746f, 0.254f))
        assertEquals(listOf(75, 25), roundedPct)
        assertEquals(100, roundedPct.sum())
        assertEquals(100, computeDonutPercentages(listOf(1f / 3f, 1f / 3f, 1f / 3f)).sum())
    }

    @Test
    fun inspectorAndCopyStateMachinesEnforceTransitions() {
        val inspectorExploration = SignalInspectorMachine.assertValid()
        SignalCopyMachine.assertValid()
        val pinnedPath = inspectorExploration.shortestPath(SignalInspectorMode.Pinned)
        assertEquals(
            listOf(SignalInspectorMachine.open, SignalInspectorMachine.pin),
            pinnedPath?.map { it.move },
        )

        val inspectorMachine = MachineInstance(SignalInspectorMachine, initial = SignalInspectorMode.Closed)
        assertNull(inspectorMachine.tryFire(SignalInspectorMachine.pin))
        assertEquals(SignalInspectorMode.Open, inspectorMachine.fire(SignalInspectorMachine.open))
        assertEquals(SignalInspectorMode.Pinned, inspectorMachine.fire(SignalInspectorMachine.pin))
        assertEquals(SignalInspectorMode.Open, inspectorMachine.fire(SignalInspectorMachine.unpin))
        assertEquals(SignalInspectorMode.Closed, inspectorMachine.fire(SignalInspectorMachine.close))

        val state0 = SignalInspectorState()
        assertFalse(state0.isVisible)
        val state1 = state0.open().togglePin()
        assertTrue(state1.isVisible)
        assertTrue(state1.isPinned)
        val state2 = state1.toggleSection("metrics")
        assertFalse(state2.isSectionExpanded("metrics"))
        assertTrue(state2.toggleSection("metrics").isSectionExpanded("metrics"))
        assertFalse(state2.close().isVisible)

        val copyMachine = MachineInstance(SignalCopyMachine)
        assertNull(copyMachine.tryFire(SignalCopyMachine.reset))
        assertEquals(SignalCopyPhase.Copied, copyMachine.fire(SignalCopyMachine.copy))
        assertEquals(SignalCopyPhase.Copied, copyMachine.fire(SignalCopyMachine.copy))
        assertEquals(SignalCopyPhase.Idle, copyMachine.fire(SignalCopyMachine.reset))
    }
}
