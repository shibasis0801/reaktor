package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.work.graph.journal.SnapshotColumns
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

class JournalTest {
    @Test
    fun aDatabaseJournalSurvivesARestart() = runTest {
        val database = MemoryObjectDatabase()
        val first = DatabaseJournal(database, "site", backgroundScope)
        val graph = WorkGraph(first.open(rules = TestRules))
        val note = graph.engine.add(Subject(Kind.STATE, "note", Files, "Subject", json("draft"), ROOT), 1).admitted()
        graph.engine.set(note, "first", 2).admitted()
        first.flush()
        first.checkpoint(graph.store.snapshot())
        graph.engine.set(note, "second", 3).admitted()
        graph.engine.add(Record("r", Store.ENGINE, 4, "after the checkpoint", ROOT), 4).admitted()
        first.flush()

        val second = DatabaseJournal(database, "site", backgroundScope)
        val restored = second.open(rules = TestRules)
        assertEquals(graph.store.snapshot().digest(), restored.snapshot().digest())
        assertEquals(graph.store.snapshot().revision, second.read().last().revision)
        val reopened = WorkGraph(restored)
        reopened.engine.set(note, "third", 5).admitted()
        second.flush()
        assertEquals(restored.snapshot().revision, second.read().last().revision)
    }

    @Test
    fun snapshotColumnsHashDirtyTrackingMatchesFullEqualityAndReusesCleanPages() = runTest {
        val journalDb = MemoryObjectDatabase()
        val journal = DatabaseJournal(journalDb, "columns-gen", backgroundScope)
        val graph = WorkGraph(journal.open(rules = TestRules))
        val ids = (1..550).map { index ->
            graph.engine.add(
                Subject(Kind.STATE, "item-$index", Files, "Subject", json("v0-$index"), ROOT),
                index.toLong(),
            ).admitted()
        }
        val pageOneTarget = ids.last { it.slot >= 512 }
        val columns = SnapshotColumns(MemoryObjectDatabase(), "site/hash-track", "site/legacy")

        val snap1 = graph.store.snapshot()
        columns.checkpoint(snap1)
        val digests1 = columns.cachedPageDigests()
        assertNotNull(digests1["elements"]?.get(0L))
        assertNotNull(digests1["elements"]?.get(1L))
        assertEquals(snap1.digest(), Snapshot.of(checkNotNull(columns.latest())).digest())

        graph.engine.set(pageOneTarget, "v1-updated", 600L).admitted()
        val snap2 = graph.store.snapshot()
        columns.checkpoint(snap2)
        val digests2 = columns.cachedPageDigests()
        assertEquals(
            digests1["elements"]?.get(0L),
            digests2["elements"]?.get(0L),
            "Unchanged page 0 must reuse its chunk key",
        )
        assertNotEquals(
            digests1["elements"]?.get(1L),
            digests2["elements"]?.get(1L),
            "Mutated page 1 must produce a new chunk key",
        )
        assertEquals(snap2.digest(), Snapshot.of(checkNotNull(columns.latest())).digest())
    }
}
