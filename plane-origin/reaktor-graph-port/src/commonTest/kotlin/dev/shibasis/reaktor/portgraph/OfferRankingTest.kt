package dev.shibasis.reaktor.portgraph

import dev.shibasis.reaktor.portgraph.edge.Edge
import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.graph.connectRanked
import dev.shibasis.reaktor.portgraph.graph.disconnect
import dev.shibasis.reaktor.portgraph.port.Cardinality
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.offer
import dev.shibasis.reaktor.portgraph.port.offered
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OfferRankingTest {
    private val closes = mutableListOf<String>()
    private val graph = OfferGraph()
    private val user = CodecUser(graph)

    private fun source(label: String, offer: Offer = Offer.Default) =
        CodecSource(graph, label, closes).also { it.port.offered(offer) }

    @Test
    fun portsDeclareTheirCardinalityAndProvidersDefaultToTheDefaultOffer() {
        assertEquals(Cardinality.One, user.codec.cardinality)
        assertEquals(Cardinality.Optional, user.fallback.cardinality)
        assertEquals(Cardinality.Many, user.codecs.cardinality)
        assertEquals(Offer.Default, CodecSource(graph, "plain", closes).port.offer)
    }

    @Test
    fun aProviderThatWasNeverConnectedCannotClearTheActiveEdge() {
        val active = source("active")
        val stranger = source("stranger")
        val edge = connect(user.codec, active.port).getOrThrow()

        disconnect(user.codec, stranger.port)
        stranger.close()

        assertSame(edge, user.codec.edge)
        assertEquals("active", user.codec().label)
    }

    @Test
    fun priorityOneHundredOverridesPriorityZeroAndClosingItFallsBack() {
        val base = source("base", Offer(priority = 0))
        val override = source("override", Offer(priority = 100))
        connectRanked(user.codec, base.port).getOrThrow()
        assertEquals("base", user.codec().label)

        connectRanked(user.codec, override.port).getOrThrow()
        assertEquals("override", user.codec().label)
        assertEquals(listOf("override", "base"), user.codec.edges.map { it.provider.impl.label })

        override.close()
        assertEquals("base", user.codec().label, "the standby takes over")
        assertEquals(1, user.codec.edges.size)

        base.close()
        assertFalse(user.codec.isConnected())
        assertNull(user.codec.impl)
    }

    @Test
    fun theLowerOrdinalWinsATieInPriority() {
        val second = source("second", Offer(priority = 5, ordinal = 2))
        val first = source("first", Offer(priority = 5, ordinal = 1))
        connectRanked(user.codec, second.port).getOrThrow()
        connectRanked(user.codec, first.port).getOrThrow()
        assertEquals("first", user.codec().label)
    }

    @Test
    fun reofferingAProviderReranksEveryConsumerItServes() {
        val left = source("left", Offer(priority = 1))
        val right = source("right", Offer(priority = 2))
        connectRanked(user.codec, left.port).getOrThrow()
        connectRanked(user.codec, right.port).getOrThrow()
        assertEquals("right", user.codec().label)

        left.port.offered(Offer(priority = 3))
        assertEquals("left", user.codec().label)
    }

    @Test
    fun aFanInPortTakesEveryProviderInRankOrder() {
        val sources = listOf(source("a", Offer(priority = 1)), source("b", Offer(priority = 9)), source("c"))
        sources.forEach { connect(user.codecs, it.port).getOrThrow() }
        assertEquals(listOf("b", "a", "c"), user.codecs.all().map { it.label })

        sources[1].close()
        assertEquals(listOf("a", "c"), user.codecs.all().map { it.label })

        user.codecs.close()
        assertTrue(user.codecs.all().isEmpty())
        assertTrue(sources.all { it.port.edges.isEmpty() }, "closing the consumer drops every edge on both sides")
    }

    @Test
    fun aSingleProviderPortRefusesASecondExplicitConnection() {
        connect(user.codec, source("one").port).getOrThrow()
        assertTrue(connect(user.codec, source("two").port).isFailure)
    }

    @Test
    fun theSamePairIsConnectedOnlyOnce() {
        val only = source("only")
        val edge = connectRanked(user.codecs, only.port).getOrThrow()
        assertSame(edge, connectRanked(user.codecs, only.port).getOrThrow())
        assertFailsWith<IllegalArgumentException> { Edge(user, user.codecs, only, only.port) }
        assertEquals(1, user.codecs.edges.size)
    }

    @Test
    fun aPartitionOnlySeesProvidersOfferedInIt() {
        val europe = CodecUser(graph, region = "eu")
        val american = source("us-codec", Offer(partition = "us"))
        val european = source("eu-codec", Offer(partition = "eu"))

        assertFalse(europe.codec.admits(american.port))
        assertTrue(connect(europe.codec, american.port).isFailure)
        assertTrue(connectRanked(europe.codecs, american.port).isFailure)
        assertTrue(connect(user.codec, european.port).isFailure, "the default partition is a partition too")

        connect(europe.codec, european.port).getOrThrow()
        assertEquals("eu-codec", europe.codec().label)
    }
}
