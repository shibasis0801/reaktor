package dev.shibasis.reaktor.graph

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.WiringOutcome
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.graph.core.wiringReport
import dev.shibasis.reaktor.portgraph.port.Offer
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfferWiringTest {
    private fun application(label: String = "application"): Graph {
        Reaktor.web()
        return Graph(dispatcher = Dispatchers.Unconfined, label = label)
    }

    @Test
    fun priorityOneHundredWinsAndClosingItFallsBackToPriorityZero() {
        val app = application()
        val base = app.Node { StorageNode(it, "base", Offer(priority = 0)) }
        val override = app.Node { StorageNode(it, "override", Offer(priority = 100)) }
        val user = app.Node { StorageUser(it) }
        app.wire()
        assertEquals("override", user.storage().name)

        app.detach(override)
        assertEquals("base", user.storage().name)
        assertTrue(base.storage.edges.isNotEmpty())
        app.close()
    }

    @Test
    fun twoProvidersThatRankLevelAreStillAnAmbiguity() {
        val app = application()
        app.Node { StorageNode(it, "left", Offer(priority = 7)) }
        app.Node { StorageNode(it, "right", Offer(priority = 7)) }
        app.Node { StorageUser(it) }
        val failure = assertFailsWith<IllegalArgumentException> { app.wire() }
        assertTrue("can take" in failure.message.orEmpty())
        app.close()
    }

    @Test
    fun aFanInPortGathersEveryScopeInRankOrder() {
        val app = application()
        app.Node { StorageNode(it, "app-store", Offer(priority = 1)) }
        val session = app.Graph { Graph(it, label = "session") }
        session.Node { StorageNode(it, "session-store", Offer(priority = 5)) }
        val audit = session.Node { StorageAudit(it) }
        app.wire()
        assertEquals(listOf("session-store", "app-store"), audit.stores.all().map { it.name })
        app.close()
    }

    @Test
    fun anOptionalPortMayStayEmptyAndTheReportCallsItVacant() {
        val app = application()
        val optional = app.Node { OptionalStorageUser(it) }
        val audit = app.Node { StorageAudit(it) }
        app.wire()

        assertNull(optional.storage.impl)
        assertTrue(audit.stores.all().isEmpty())
        val report = app.wiringReport()
        assertTrue(report.isFullyWired)
        assertEquals(setOf(WiringOutcome.Vacant), report.entries.map { it.outcome }.toSet())
        app.close()
    }

    @Test
    fun aPartitionOnlyWiresToProvidersOfferedInIt() {
        val app = application()
        app.Node { StorageNode(it, "us-store", Offer(partition = "us", priority = 50)) }
        app.Node { StorageNode(it, "eu-store", Offer(partition = "eu")) }
        val european = app.Node { StorageUser(it, region = "eu") }
        val audit = app.Node { StorageAudit(it, region = "us") }
        app.wire()

        assertEquals("eu-store", european.storage().name)
        assertEquals(listOf("us-store"), audit.stores.all().map { it.name })
        app.close()
    }

    @Test
    fun aRequiredPortInAnEmptyPartitionFailsTheWiring() {
        val app = application()
        app.Node { StorageNode(it, "us-store", Offer(partition = "us")) }
        app.Node { StorageUser(it, region = "eu") }
        assertFailsWith<IllegalArgumentException> { app.wire() }
        app.close()
    }

    @Test
    fun plainPortsKeepTheirLegacyFirstMatchWiring() {
        val app = application()
        app.Node { StorageNode(it, "only") }
        val user = app.Node { StorageUser(it) }
        app.wire()
        assertEquals("only", user.storage().name)
        assertEquals(1, user.storage.edges.size)
        app.close()
    }
}
