package dev.shibasis.reaktor.struct.layer

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompactLayersTest {
    @Test
    fun dictionaryUsesCanonicalKeysAndPreservesOrderMultiplicityAndExternalEdges() {
        assertEquals(0xba7816bf8f01cfeauL, symbolHash("abc"))
        val symbols = listOf("module/Name", "π/entry", "外部/a")
        val targets = List(400) { symbols[it % symbols.size] }
        val rows = listOf(SymbolRow("abc", targets, "source.kt"), SymbolRow(symbols.first(), emptyList(), "other.kt"))
        val layer = LayerRoot.buildNamed(rows)
        assertContentEquals(layer.bytes, LayerRoot.buildNamed(rows.reversed()).bytes)
        val bytes = layer.bytes
        val snapshot = assertNotNull(LayerRoot.admit(bytes))
        val shape = BlockVerifier.parseShapes(bytes).first.single()
        assertEquals(SlotKind.U16, shape.fields.single { it.name == "targets" }.elemKind)
        val view = assertNotNull(snapshot.query("abc"))
        bytes.fill(0)
        assertEquals(targets, view)
        assertEquals(targets.map(::symbolHash), snapshot.query(symbolHash("abc")))
        assertEquals(emptyList(), snapshot.query(symbols.first()))
        assertNull(snapshot.query(symbols.last()))
        assertFailsWith<IndexOutOfBoundsException> { view[-1] }
        assertFailsWith<IndexOutOfBoundsException> { view[view.size] }
        assertFailsWith<IllegalArgumentException> { LayerRoot.buildNamed(rows + rows) }
    }

    @Test
    fun partialCompactionRetainsMasksAcrossMovesDeletesAndReintroductions() {
        val base = List(80) { SymbolRow("k$it", listOf("base"), "unit$it") }
        var stack = StackManifest(listOf(LayerRoot.buildNamed(base)))
        val recorded = base.associateBy { it.symbol }.toMutableMap()
        val frozen = stack
        repeat(45) { edit ->
            val path = "unit${edit % 11}"
            val replacements = if (edit % 3 == 0) emptyList() else {
                listOf(SymbolRow("k${edit % 7}", listOf("v$edit", "v$edit"), path))
            }
            recorded.keys.removeAll { recorded.getValue(it).path == path }
            for (row in replacements) recorded[row.symbol] = row
            val delta = LayerRoot.buildNamed(replacements, coveredPaths = setOf(path))
            assertTrue(delta.image.imageLength < 1_000_000)
            stack = stack.append(assertNotNull(LayerRoot.admit(delta.bytes)))
            assertTrue(stack.depth <= 8)
            for (row in base) assertEquals(recorded[row.symbol]?.targets, stack.query(row.symbol))
        }
        assertEquals(listOf("base"), frozen.query("k0"))
        val flat = assertNotNull(LayerRoot.admit(stack.flatten().bytes))
        for (row in base) assertEquals(recorded[row.symbol]?.targets, flat.query(row.symbol))
    }

    @Test
    fun deletingTheWholeBaseLeavesTheRemainingNamedStackUsable() {
        val empty = LayerRoot.buildNamed(emptyList(), coveredPaths = setOf("gone"))
        val edits = List(8) { i ->
            LayerRoot.buildNamed(listOf(SymbolRow("key$i", listOf("external"), "file$i")))
        }
        val stack = StackManifest(listOf(empty, empty) + edits)
        assertTrue(stack.depth <= StackManifest.MAX_LAYERS)
        val deleted = stack.append(LayerRoot.buildNamed(emptyList(), removed = setOf("key7")))
        assertNull(deleted.query("key7"))
        assertNull(deleted.flatten().query("key7"))
        assertEquals(listOf("external"), deleted.query("key0"))
        assertEquals(listOf("external"), stack.query("key7"))
    }

    @Test
    fun numericCompactionDoesNotReviveDeletedSymbolsOrConfuseEmptyRowsWithMisses() {
        val base = LayerRoot.build(List(500) { LayerRow(it.toULong(), listOf(0uL), it) })
        val deltas = List(24) {
            LayerRoot.build(listOf(LayerRow(it.toULong(), emptyList(), 0)), if (it % 2 == 0) setOf(0) else emptySet())
        }
        val stack = StackManifest(listOf(base) + deltas)
        val flat = stack.flatten()
        assertTrue(stack.depth <= 8)
        for (i in deltas.indices) {
            val expected = if (i % 2 == 0) null else emptyList<ULong>()
            assertEquals(expected, stack.query(i.toULong()))
            assertEquals(expected, flat.query(i.toULong()))
        }
        assertEquals(listOf(0uL), stack.query(24u))
    }

    @Test
    fun resealedDictionaryCorruptionIsRejectedBeforeRead() {
        val layer = LayerRoot.buildNamed(listOf(SymbolRow("abc", listOf("xyz"), "file.kt")))
        fun corrupt(column: String, edit: (ByteArray, Int) -> Unit) {
            val bytes = layer.bytes
            val shape = BlockVerifier.parseShapes(bytes).first.single()
            val root = LittleEndianOps.getI32(bytes, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8
            val start = LittleEndianOps.getI32(bytes, root + shape.fieldOffset(column)) * 8
            edit(bytes, start)
            Sha256.blockDigest128(bytes).copyInto(bytes, StructSpec.HDR_OFF_DIGEST)
            assertTrue(BlockVerifier.verifyExternal(bytes).ok)
            assertNull(LayerRoot.admit(bytes))
        }
        corrupt("targets") { bytes, at -> LittleEndianOps.putU16(bytes, at, 2) }
        corrupt("names") { bytes, at -> bytes[at + 4] = 'X'.code.toByte() }
        corrupt("units") { bytes, at -> LittleEndianOps.putI32(bytes, at, 1) }
        corrupt("offsets") { bytes, at -> LittleEndianOps.putI32(bytes, at, 1) }
    }
}
