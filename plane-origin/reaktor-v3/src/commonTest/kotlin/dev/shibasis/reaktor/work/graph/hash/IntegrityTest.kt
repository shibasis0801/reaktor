@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Migration
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.hostLog
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class IntegrityTest {
    @Test
    fun unorderedSetsAndObjectsAreCanonicalButOpaqueArrayOrderIsSignificant() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val item = project.element("part", 0)
        val original = journal.entries().last()
        val part = project.snapshot[item] as Subject
        fun seal(fields: String, factors: Set<String>): JournalEntry {
            val actor = Actor("verifier", ActorRole.AGENT, project.scope, factors)
            val extent = part.copy(extent = Json.parseToJsonElement(fields))
            return original.copy(writes = listOf(Write(item, extent), Write(WorkId(20), actor))).seal(original.previous)
        }
        val a = seal("""{"z":2,"rights":[1,2]}""", setOf("a", "b"))
        val b = seal("""{"rights":[1,2],"z":2}""", setOf("b", "a"))
        val c = seal("""{"rights":[2,1],"z":2}""", setOf("a", "b"))
        assertEquals(a.digest, b.digest)
        assertEquals(a.digest, a.copy(writes = a.writes.reversed()).seal(a.previous).digest)
        assertNotEquals(a.digest, c.digest)
        assertFailsWith<Divergence> { a.copy(writes = a.writes + a.writes.first()).seal(a.previous) }
    }

    @Test
    fun recordLogAndSnapshotUseSha256() {
        val project = Project()
        val worker = project.actor("worker")
        val task = worker.agree(Terms(worker.actor, worker.actor, project.flag("done").second), worker)
        worker.report(task, "abc", 2).admitted()
        val record = project.snapshot.all<Record>().single().second
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", record.digest)
        assertEquals(64, project.snapshot.digest().length)
        project.snapshot.hostLog(task).forEach { assertEquals(64, it.digest.length) }
    }

    @Test
    fun replayNamesTheFirstForkGapDuplicateAndTruncation() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        project.actor("one")
        val rows = journal.entries()
        val branch = rows[1].copy(writes = listOf(Write(WorkId(4), Scope("other", ROOT))))
        val fork = listOf(rows.first(), branch.seal(rows.first().digest), rows.last())
        assertEquals(2L, assertFailsWith<Divergence> { auditHistory(rows, fork) }.sequence)
        assertEquals(2L, assertFailsWith<Divergence> { Store.replay(listOf(rows.first(), rows.last())) }.sequence)
        assertEquals(2L, assertFailsWith<Divergence> { Store.replay(listOf(rows.first(), rows.first())) }.sequence)
        assertEquals(3L, assertFailsWith<Divergence> { auditHistory(rows, rows.take(2)) }.sequence)
        assertFailsWith<Divergence> { Store.replay(listOf(rows.first().copy(digest = null))) }
        assertFailsWith<Divergence> { Store.replay(fork, Store.replay(rows.take(2))) }
        assertEquals(project.snapshot.digest(), auditHistory(rows, rows).digest())
    }

    @Test
    fun migrationPreservesPriorIdentityAndIsReplayableFromTheActualHead() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val item = project.element("item", 0)
        val prior = project.snapshot
        val migrated = Migration(emptyMap()).migrate(prior, mapOf(item to prior[item]!!), emptyList(), 2)
        val replay = Store.replay(journal.entries() + migrated.entries)
        assertEquals(migrated.store.snapshot().digest(), replay.digest())
        assertEquals(prior.createdBy(item), replay.createdBy(item))
        assertEquals(prior.createdAt(item), replay.createdAt(item))
        assertEquals(prior.journalDigest, migrated.entries.first().previous)
    }

    @Test
    fun legacyRenewalsSurviveResealingWithoutTrustingModernVerbLabels() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val worker = project.actor("worker")
        val terms = Terms(worker.actor, worker.actor, project.flag("done").second, heartbeat = 3)
        val id = worker.agree(terms, worker)
        worker.report(id, "progress", 3).admitted()
        val imported = journal.entries().map { it.copy(format = 0, previous = null, digest = null, renewed = emptyList()) }
        val sink = StagedJournal(1)
        val store = Store(journal = sink)
        store.loadHistory(imported)
        val replay = sink.frame(Store.genesis()).replay(Store.genesis())
        val restored = WorkGraph(Store(initial = replay))
        assertEquals(State.ACTIVE, project.state(id))
        assertEquals(3L, restored.liveness.lastReport(id))
        assertEquals(7L, restored.nextDue(3))
        assertEquals(store.snapshot().digest(), replay.digest())
    }

    @Test
    fun legacyHashesAreVerifiedBeforeResealingAndUnsignedImportsRemainExplicit() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val row = journal.entries().single().copy(format = 0, digest = null)
        val bytes = WorkGraphJson.encodeToString(JournalEntry.serializer(), row).encodeToByteArray()
        val legacy = row.copy(digest = Hasher.SHA256.digest(bytes))
        assertFailsWith<Divergence> { Store.replay(listOf(row)) }
        val sink = StagedJournal(1)
        val store = Store(journal = sink)
        val mixed = listOf(row, row.copy(transition = row.transition.copy(revision = 2)).seal(null))
        assertEquals(1L, assertFailsWith<Divergence> { store.loadHistory(mixed) }.sequence)
        assertFailsWith<Divergence> { store.loadHistory(listOf(legacy.copy(key = null))) }
        assertFailsWith<Divergence> { store.loadHistory(listOf(row.seal("unrelated"))) }
        assertNull(store.snapshot().journalDigest)
        store.loadHistory(listOf(legacy))
        assertEquals(1, sink.entries.single().format)
        assertEquals(project.snapshot[project.scope], store.snapshot()[project.scope])
        val imported = Store(journal = StagedJournal(1))
        imported.loadHistory(listOf(row))
        assertEquals(store.snapshot().digest(), imported.snapshot().digest())
    }
}
