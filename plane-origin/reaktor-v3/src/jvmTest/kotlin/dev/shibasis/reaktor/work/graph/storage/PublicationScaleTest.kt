package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Journal
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.creator
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

class PublicationScaleTest {
    @Test
    fun tenThousandCommitmentsShareTheSameHubsAndReplayIdentically() {
        createCommitments(2_000)
        lateinit var created: Project
        lateinit var journal: MemoryJournal
        val elapsed = measureTime {
            journal = MemoryJournal()
            created = createCommitments(10_240, journal)
        }
        println("10,240 commitment creates in ${elapsed.inWholeMilliseconds} ms")
        assertTrue(elapsed < 1_800.milliseconds, "Commitment creation took $elapsed")
        assertEquals(10_240, created.snapshot.relations(Family.COMMITS).count())
        assertEquals(Store.ENGINE, created.snapshot.creator(created.scope))
        assertEquals(created.snapshot.digest(), Store.replay(journal.entries()).digest())
    }

    private fun createCommitments(count: Int, journal: Journal? = null): Project {
        val project = Project(journal = journal)
        val goal = project.proposition("shared goal", query = QueryExpr.Const(Truth.HOLDS))
        val actor = project.engine.actor
        val terms = Terms(actor, actor, goal)
        repeat(count) { project.engine.propose(terms, 1).admitted() }
        return project
    }

    @Test
    fun aSecondCommitWaitsForAllListenersOfTheFirst() {
        val journal = MemoryJournal()
        val store = Store(journal = journal)
        val engine = WorkGraph(store).engine
        val delivered = mutableListOf<Pair<Int, Long>>()
        store.listen { at, commit ->
            val sequence = commit.entry.revision
            assertEquals(sequence, at.revision)
            assertEquals(sequence, journal.entries().last().revision)
            delivered += 1 to sequence
            if (sequence == 1L) engine.add(Scope("nested", ROOT), 0).admitted()
        }
        store.listen { _, commit -> delivered += 2 to commit.entry.revision }
        engine.add(Scope("initial", ROOT), 5).admitted()
        assertEquals(listOf(1 to 1L, 2 to 1L, 1 to 2L, 2 to 2L), delivered)
        val entries = journal.entries()
        assertEquals(listOf(5L, 5L), entries.map { it.transition.at })
        assertEquals(entries.first().digest, entries.last().previous)
        assertFailsWith<IllegalStateException> {
            Store.replay(listOf(entries.first(), entries.last().copy(digest = null)))
        }
        val tampered = entries.last().copy(transition = entries.last().transition.copy(at = 6))
        assertFailsWith<IllegalStateException> { Store.replay(listOf(entries.first(), tampered)) }
    }

    @Test
    fun anAppendFailureLeavesTheHeadAndListenersAtTheOldRevision() {
        val journal = MemoryJournal()
        val store = Store(
            journal = object : Journal {
                override fun append(entry: JournalEntry) {
                    if (entry.transition.at == 200L) error("write failed")
                    journal.append(entry)
                }
            }
        )
        val engine = WorkGraph(store).engine
        val seen = mutableListOf<Long>()
        store.listen { _, commit -> seen += commit.at }
        val initial = store.snapshot()
        assertFailsWith<IllegalStateException> { engine.add(Scope("unwritten", ROOT), 200) }
        assertEquals(initial, store.snapshot())
        assertNull(store.snapshot().journalDigest)
        engine.add(Scope("written", ROOT), 1).admitted()
        assertEquals(listOf(1L), seen)
        assertEquals(store.snapshot().digest(), Store.replay(journal.entries()).digest())
        assertTrue(store.clock() <= store.clock())
    }

    @Test
    fun fiveThousandReactionsDrainInOrderOnTheSubmittingThread() {
        val project = Project()
        val engine = project.engine
        val (trigger, first) = project.flag("trigger")
        var goal = first
        val commitments = List(5_001) {
            val id = engine.propose(Terms(engine.actor, engine.actor, goal), 1).admitted()
            engine.commit(id, 1).admitted()
            goal =
                project.proposition(
                    "previous completed", query = QueryExpr.CommitmentState(id, setOf(State.DISCHARGED)),
                )
            id
        }
        val discharged = mutableListOf<WorkId>()
        project.graph.store.listen { _, commit ->
            if (commit.entry.transition.verb ==
                "discharge"
            ) {
                discharged += requireNotNull(commit.entry.transition.commitment)
            }
        }
        engine.set(trigger, true, 2).admitted()
        assertEquals(commitments, discharged)
        assertEquals(State.DISCHARGED, project.state(commitments.last()))
    }
}
