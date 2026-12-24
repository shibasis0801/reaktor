package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.SnapshotImage
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.json
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JournalTest {
    @Test
    fun throwingObserversCannotFailOrReorderDurableWrites() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val store = project.graph.store
        val id = project.element("progress", 0)
        val first = project.snapshot.revision + 1
        val failures = mutableListOf<Pair<Long, String>>()
        val delivered = mutableListOf<String>()
        store.onObserverFailure { commit, cause ->
            failures += commit.entry.revision to cause.message.orEmpty()
            error("sink")
        }
        store.watchPredicates(setOf(id.predicate)) { _, _ -> error("watch") }
        store.watchPredicates(setOf(id.predicate)) { snapshot, _ -> delivered += "watch ${snapshot.revision}" }
        store.listen { _, _ -> error("listener") }
        store.listen { _, commit ->
            if (commit.entry.revision == first) project.engine.set(id, 2, 2).admitted()
        }
        store.listen { snapshot, _ -> delivered += "value ${(snapshot[id] as Subject).extent}" }

        assertEquals(Outcome.Admitted(first), project.engine.set(id, 1, 1))
        assertEquals(listOf("watch $first", "value 1", "watch ${first + 1}", "value 2"), delivered)
        assertEquals(listOf(first, first + 1).flatMap { listOf(it to "watch", it to "listener") }, failures)
        assertEquals(4L, store.observerFailureCount)
        assertEquals(json(2), project.extent(id))
        assertEquals(project.snapshot.digest(), Store.replay(journal.entries()).digest())
    }

    private fun scenario(project: Project): Project {
        val money = project.engine.add(Resource("budget", 100, project.scope), 0).admitted()
        val client = project.actor("client")
        val builder = project.actor("builder", budget = mapOf(money to 50))
        val (flag, done) = project.flag("done")
        val c = client.agree(Terms(builder.actor, client.actor, done, deadline = 50, heartbeat = 10), builder)
        builder.reserve(c, money, 5, 0, 40, 2).admitted()
        builder.report(c, "halfway", 3).admitted()
        project.graph.reactor.tick(15)
        builder.set(flag, true, 20).admitted()
        val vote = project.proposition("ship it", query = QueryExpr.Const(Truth.UNKNOWN))
        client.decide(vote, Stance.ADOPT, 21).admitted()
        return project
    }

    @Test
    fun replayReproducesTheLiveSnapshot() {
        val journal = MemoryJournal()
        val live = scenario(Project(journal = journal)).snapshot
        val replayed = Store.replay(journal.entries())
        assertEquals(live.revision, replayed.revision)
        assertEquals(live.image(), replayed.image())
        assertEquals(live.digest(), replayed.digest())
    }

    @Test
    fun aCheckpointPlusTheTailRestoresTheSameStore() {
        val journal = MemoryJournal()
        val project = scenario(Project(journal = journal))
        val entries = journal.entries()
        val middle = Store.replay(entries.take(entries.size / 2))
        val text = WorkGraphJson.encodeToString(SnapshotImage.serializer(), middle.image())
        val restored = Store.replay(entries, Snapshot.of(WorkGraphJson.decodeFromString(SnapshotImage.serializer(), text)))
        assertEquals(project.snapshot.digest(), restored.digest())
        val key = entries.mapNotNull { it.key }.last()
        assertEquals(project.snapshot.admitted(key), restored.admitted(key))
        assertTrue(Store(initial = restored).allocate().slot > project.snapshot.elements().maxOf { it.first.slot })
        assertFailsWith<IllegalStateException> { Store.replay(entries.drop(3)) }
    }

    @Test
    fun aMemoryJournalPutsLateAppendsInOrder() {
        val source = MemoryJournal().also { scenario(Project(journal = it)) }.entries()
        val shuffled = MemoryJournal()
        listOf(source[2], source[0], source[0], source[1]).forEach(shuffled::append)
        assertEquals(source.take(3), shuffled.entries())
    }
}
