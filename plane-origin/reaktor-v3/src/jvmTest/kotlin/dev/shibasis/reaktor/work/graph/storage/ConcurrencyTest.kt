package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Journal
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.asInt
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.transact
import dev.shibasis.reaktor.work.graph.with
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrencyTest {
    @Test
    fun fiftyAgentsReserveFromOneBudgetAtOnceWithoutRetries() {
        val project = Project()
        val money = project.engine.add(Resource("compute budget", 1_000, project.scope), 0).admitted()
        val agents = List(50) { project.actor("agent $it", ActorRole.AGENT, budget = mapOf(money to 10)) }
        val tasks = agents.map { task(project, it) }
        val outcomes = arrayOfNulls<Outcome>(agents.size)
        agents.indices.map { i -> thread { outcomes[i] = agents[i].reserve(tasks[i], money, 1, 0, 100, 2).second } }.forEach { it.join() }
        assertTrue(outcomes.all { it is Outcome.Admitted })
        assertEquals(950, project.snapshot.available(money, 0, 100, 2))
    }

    @Test
    fun disjointWritersNeverConflict() {
        val project = Project()
        val writers = List(8) { project.actor("writer $it") }
        val cells = writers.map { project.element("cell of ${it.actor}", 0, Files, "Subject") }
        writers.indices.map { i ->
            thread { repeat(250) { writers[i].write(cells[i], 2, edit = ::increment).admitted() } }
        }.forEach { it.join() }
        assertTrue(cells.all { project.extent(it).asInt() == 250 })
    }

    @Test
    fun contendedReadModifyWriteLosesNoUpdate() {
        val project = Project()
        val counter = project.element("counter", 0, Files, "Subject")
        val writers = List(8) { project.actor("writer $it") }
        val refusals = AtomicInteger()
        writers.map { writer ->
            thread {
                repeat(100) {
                    while (writer.write(counter, 2, edit = ::increment) is Outcome.Refused) refusals.incrementAndGet()
                }
            }
        }.forEach { it.join() }
        assertEquals(800, project.extent(counter).asInt())
    }

    @Test
    fun aJournalWrittenUnderContentionReplaysToTheSameDigest() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val counter = project.element("counter", 0, Files, "Subject")
        val writers = List(8) { project.actor("writer $it") }
        writers.map { writer ->
            thread { repeat(50) { while (writer.write(counter, 2, edit = ::increment) is Outcome.Refused) Unit } }
        }.forEach { it.join() }
        val live = project.snapshot
        assertEquals(live.revision, journal.entries().last().revision)
        assertEquals(live.digest(), Store.replay(journal.entries()).digest())
    }

    @Test
    fun widePatchEscalatesToIrrevocableAndCompletesUnderHeavyContention() {
        val project = Project()
        val cells = List(16) { project.element("hot-$it", 0, Files, "Subject") }
        val summary = project.element("summary", 0, Files, "Subject")
        val fastWriters = List(4) { project.actor("fast-$it") }
        val wideWriter = project.actor("wide")
        val stop = AtomicBoolean(false)
        val started = CountDownLatch(fastWriters.size)

        val noise = fastWriters.mapIndexed { idx, writer ->
            thread {
                started.countDown()
                var step = 0
                while (!stop.get()) {
                    val cell = cells[(idx + step++) % cells.size]
                    writer.write(cell, 2, edit = ::increment)
                }
            }
        }
        started.await()

        val observedTotals = mutableListOf<Int>()
        repeat(8) { round ->
            val (total, outcome) = wideWriter.transact("snapshot-sum-$round", now = 3, maxFreshnessRetries = 6, irrevocableAfter = 2) {
                val sum = cells.sumOf { get<Subject>(it).extent.asInt() }
                write(summary) { (it as Subject).with(sum) }
                sum
            }
            outcome.admitted()
            observedTotals += total!!
        }
        stop.set(true)
        noise.forEach { it.join() }

        assertEquals(8, observedTotals.size)
        assertTrue(observedTotals.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(observedTotals.last(), project.extent(summary).asInt())
    }

    @Test
    fun synchronousWriterParksUntilTheCurrentJournalAppendCompletes() {
        val journalEntered = CountDownLatch(1)
        val releaseJournal = CountDownLatch(1)
        val pause = AtomicBoolean()
        val project = Project(
            journal = object : Journal {
                override fun append(entry: JournalEntry) {
                    if (pause.compareAndSet(true, false)) {
                        journalEntered.countDown()
                        check(releaseJournal.await(10, TimeUnit.SECONDS))
                    }
                }
            },
        )
        val counter = project.element("counter", 0, Files, "Subject")
        val writer = project.actor("writer")
        val outcomes = arrayOfNulls<Outcome>(2)
        fun submit(index: Int) = thread(isDaemon = true) {
            outcomes[index] = writer.transact("park-$index", now = 2, irrevocableAfter = 0) {
                write(counter, edit = ::increment)
            }.second
        }

        pause.set(true)
        val holder = submit(0)
        var queued: Thread? = null
        try {
            assertTrue(journalEntered.await(5, TimeUnit.SECONDS))
            val waiter = submit(1).also { queued = it }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (waiter.state != Thread.State.WAITING && System.nanoTime() < deadline) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            }
            assertEquals(Thread.State.WAITING, waiter.state)
        } finally {
            releaseJournal.countDown()
            holder.join(5_000)
            queued?.join(5_000)
        }
        assertTrue(outcomes.all { it is Outcome.Admitted })
        assertEquals(2, project.extent(counter).asInt())
    }

    @Test
    fun concurrentIrrevocableCommitsWithReactorListenersDoNotDeadlock() {
        val project = Project()
        val flags = List(12) { project.flag("done-$it") }
        val actors = List(12) { project.actor("agent-$it", ActorRole.AGENT) }
        val commitments = flags.indices.map { i ->
            actors[i].agree(Terms(debtor = actors[i].actor, creditor = actors[i].actor, consequent = flags[i].second), actors[i])
        }

        val outcomes = arrayOfNulls<Outcome>(flags.size)
        flags.indices.map { i ->
            thread {
                outcomes[i] = actors[i].transact("finish-$i", now = 5, irrevocableAfter = 0) {
                    write(flags[i].first) { (it as Subject).with(true) }
                }.second
            }
        }.forEach { it.join() }

        assertTrue(outcomes.all { it is Outcome.Admitted })
        assertTrue(commitments.all { project.state(it) == State.DISCHARGED })
    }
}
