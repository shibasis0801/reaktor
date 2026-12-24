package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

class LayerBudgetTest {
    /** 50,000 rows and 11,250,000 edges used 90.8 MB of key, offset, unit and target columns alone. */
    @Test
    fun denseGraphFitsBudgetAndRecordedLookupsSurviveAnOverlay() {
        val rows = List(50_000) { row ->
            val edges = object : AbstractList<ULong>() {
                override val size = 225
                override fun get(index: Int): ULong = ((row + 31 * index) % 50_000).toULong()
            }
            LayerRow(row.toULong(), edges, row)
        }
        val base = LayerRoot.build(rows)
        assertTrue(base.image.imageLength <= 65_000_000)
        val changes = LayerRoot.build(listOf(LayerRow(7u, listOf(ULong.MAX_VALUE), 0)))
        val stack = StackManifest(listOf(base, changes))
        for (row in listOf(0, 1, 6, 8, 32_768, 49_999)) {
            assertEquals(rows[row].targets, stack.query(row.toULong()))
        }
        assertEquals(listOf(ULong.MAX_VALUE), stack.query(7u))
        assertEquals(rows[7].targets, base.query(7u))
    }

    @Test
    fun dictionaryExpandsBeforeAnOrdinalCanTruncate() {
        val edges = List(65_536) { (it + 1).toULong() }
        val root = LayerRoot.build(listOf(LayerRow(0u, edges + edges + edges, 0)))
        val shape = BlockVerifier.parseShapes(root.bytes).first.single()
        assertEquals(SlotKind.U32, shape.fields.single { it.name == "targets" }.elemKind)
        assertEquals(65_536uL, assertNotNull(root.query(0u))[65_535])
    }

    @Test
    fun warmSingleFileEditFitsThePublicationBudget() {
        val rows = List(64) { SymbolRow("module/symbol/$it", listOf("external/library/type"), "source.kt") }
        var stack = StackManifest(listOf(LayerRoot.buildNamed(rows)))
        val durations = List(15) { revision ->
            val edit = rows.dropLast(1) + rows.last().copy(targets = listOf("module/revision/$revision"))
            measureTime {
                val layer = LayerRoot.buildNamed(edit)
                assertTrue(layer.image.imageLength < 1_000_000)
                stack = stack.append(layer)
            }
        }
        val warm = durations.drop(4).sorted()
        assertTrue(warm[warm.size / 2] < 50.milliseconds, "Warm publication samples: $warm")
        assertEquals(listOf("module/revision/14"), stack.query(rows.last().symbol))
    }
}
