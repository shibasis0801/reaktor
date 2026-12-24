package dev.shibasis.reaktor.work.graph.resources

import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.available
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.received
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SettlementRaceTest {
    @Test
    fun competingTransfersHaveExactlyOneDurableWinner() {
        val journal = MemoryJournal()
        val project = Project(journal = journal)
        val stock = project.engine.add(Resource("stock", 10, project.scope), 0).admitted()
        val holder = project.actor("holder", budget = mapOf(stock to 10))
        val recipients = listOf(project.actor("one"), project.actor("two"))
        val job = holder.agree(Terms(holder.actor, holder.actor, project.flag("ready").second), holder)
        val hold = holder.reserve(job, stock, 10, 1, 10, 1).admitted()
        val start = CountDownLatch(1)
        val results = arrayOfNulls<Outcome>(2)
        val workers = recipients.mapIndexed { index, recipient ->
            thread {
                check(start.await(5, TimeUnit.SECONDS))
                results[index] = holder.transfer(hold, recipient.actor, 2)
            }
        }
        start.countDown()
        for (worker in workers) {
            worker.join(5_000)
            assertFalse(worker.isAlive)
        }
        assertEquals(1, results.count { it is Outcome.Admitted })
        assertEquals(1, results.count { it is Outcome.Refused })
        val replayed = Store.replay(journal.entries())
        assertEquals(project.snapshot.digest(), replayed.digest())
        assertEquals(0L, replayed.available(stock, 10, 20, 10))
        assertEquals(listOf(0L, 10L), recipients.map { replayed.received(it.actor, stock) }.sorted())
    }
}
