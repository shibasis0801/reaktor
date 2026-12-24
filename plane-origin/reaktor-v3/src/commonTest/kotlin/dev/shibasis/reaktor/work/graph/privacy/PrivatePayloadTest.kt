package dev.shibasis.reaktor.work.graph.privacy

import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.hash.Divergence
import dev.shibasis.reaktor.work.graph.hash.seal
import dev.shibasis.reaktor.work.graph.refusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class PrivatePayloadTest {
    private val digest = "a".repeat(64)

    @Test
    fun inlineRecordsKeepTheirHistoricalWireShapeAndCannotMasqueradeAsSealed() {
        val project = Project()
        val inline = Record(digest, Store.ENGINE, 0, "text", project.scope)
        assertFalse("payload" in WorkGraphJson.encodeToString(Record.serializer(), inline))
        assertFailsWith<IllegalArgumentException> { inline.copy(payload = SealedPayload) }
        assertFailsWith<IllegalArgumentException> { inline.copy(payload = SealedPayload, content = "", digest = "bad") }
        val original = project.engine.add(inline, 0).admitted()
        project.engine.add(inline.copy(content = "", payload = DigestTombstone(original)), 0).refusal()
    }

    @Test
    fun onlyTheOwnerCanAppendOneMatchingTombstoneAndReplayChecksEvenResealedRows() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val writer = project.actor("writer")
        val record = Record(digest, Store.ENGINE, 0, "", project.scope, SealedPayload)
        val target = project.engine.add(record, 0).admitted()
        val tombstone = record.copy(payload = DigestTombstone(target))
        writer.add(tombstone.copy(source = writer.actor), 0).refusal()
        val forged = tombstone.copy(digest = "b".repeat(64))
        project.engine.add(forged, 0).refusal()
        val id = project.engine.add(tombstone, 0).admitted()
        project.engine.add(tombstone, 0).refusal()
        project.engine.retire(setOf(id, target), 0).refusal()
        val receipt = assertNotNull(project.snapshot.deletionReceipt(target))
        val entries = journal.entries()
        val last = entries.last()
        val head = assertNotNull(last.digest)
        receipt.verify(entries, head)
        assertEquals(id, receipt.id)
        assertFailsWith<IllegalStateException> { receipt.copy(at = 1).verify(entries, head) }
        assertFailsWith<IllegalStateException> { receipt.verify(entries.dropLast(1), head) }
        val fork = last.copy(writes = listOf(Write(id, forged))).seal(last.previous)
        assertFailsWith<Divergence> { Store.replay(entries.dropLast(1) + fork) }
    }
}
