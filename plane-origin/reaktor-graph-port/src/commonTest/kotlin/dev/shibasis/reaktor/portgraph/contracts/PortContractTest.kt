package dev.shibasis.reaktor.portgraph.contracts

import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.portgraph.graph.connectRanked
import dev.shibasis.reaktor.portgraph.graph.connectStrict
import dev.shibasis.reaktor.portgraph.graph.disconnect
import dev.shibasis.reaktor.portgraph.graph.rebind
import dev.shibasis.reaktor.portgraph.port.Cardinality
import dev.shibasis.reaktor.portgraph.port.ConsumerPort
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.portgraph.port.PortCapabilityImpl
import dev.shibasis.reaktor.portgraph.port.ProviderPort
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.Type.Companion.Type
import dev.shibasis.reaktor.portgraph.port.offered
import dev.shibasis.reaktor.portgraph.port.registerConsumer
import dev.shibasis.reaktor.portgraph.port.registerProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PortContractTest {
    private interface Box<T> {
        fun value(): T
    }

    private class StringBox(private val item: String) : Box<String> {
        override fun value(): String = item
    }

    private class IntBox(private val item: Int) : Box<Int> {
        override fun value(): Int = item
    }

    private interface Handler {
        val tag: String
    }

    private class TaggedHandler(override val tag: String) : Handler

    @Test
    fun genericTypesProduceDistinctCanonicalContractIds() {
        val stringList = Type<List<String>>()
        val intList = Type<List<Int>>()
        val nullableStringList = Type<List<String?>>()
        val nestedA = Type<Map<String, List<Int>>>()
        val nestedB = Type<Map<String, List<String>>>()
        val starBox = Type<Box<*>>()
        val outBox = Type<Box<out Number>>()

        assertNotEquals(stringList, intList)
        assertNotEquals(stringList, nullableStringList)
        assertNotEquals(nestedA, nestedB)
        assertNotEquals(starBox, outBox)
        assertEquals(Type<List<String>>(), stringList)

        val owner = PortCapabilityImpl()
        val stringProvider = owner.registerProvider<Box<String>>("box", StringBox("hello"))
        val intProvider = owner.registerProvider<Box<Int>>("box", IntBox(42))
        val stringConsumer = owner.registerConsumer<Box<String>>("box")
        val intConsumer = owner.registerConsumer<Box<Int>>("box")

        assertTrue(connect(stringConsumer, stringProvider).isSuccess)
        assertTrue(connect(intConsumer, intProvider).isSuccess)
        assertEquals("hello", stringConsumer().value())
        assertEquals(42, intConsumer().value())

        val mismatchedConsumer = owner.registerConsumer<Box<String>>("mismatch")
        @Suppress("UNCHECKED_CAST")
        val wrong = connect(
            mismatchedConsumer as ConsumerPort<Any>,
            intProvider as ProviderPort<Any>,
        )
        assertTrue(wrong.isFailure)
    }

    @Test
    fun strictKeysRejectMismatchedOrBlankProviders() {
        val providerOwner = PortCapabilityImpl()
        val consumerOwner = PortCapabilityImpl()
        val blankProvider = providerOwner.registerProvider<Handler>("", TaggedHandler("default"))
        val secondaryProvider = providerOwner.registerProvider<Handler>("secondary", TaggedHandler("secondary"))
        val primaryProvider = providerOwner.registerProvider<Handler>("primary", TaggedHandler("primary"))

        val strictConsumer = consumerOwner.registerConsumer<Handler>(
            key = Key("primary"),
            type = Type<Handler>(),
            cardinality = Cardinality.One,
            strictKey = true,
        )
        assertFalse(strictConsumer.admitsKey(blankProvider))
        assertFalse(strictConsumer.admitsKey(secondaryProvider))
        assertTrue(strictConsumer.admitsKey(primaryProvider))
        assertTrue(connect(strictConsumer, blankProvider).isFailure)
        assertTrue(connectStrict(strictConsumer, secondaryProvider).isFailure)
        assertTrue(connectStrict(strictConsumer, primaryProvider).isSuccess)
        assertEquals("primary", strictConsumer().tag)
    }

    @Test
    fun deterministicTiesOrderEqualOffersIdenticallyRegardlessOfConnectOrder() {
        val providerA = PortCapabilityImpl().registerProvider<Handler>("alpha", TaggedHandler("alpha"))
            .offered(Offer(priority = 10, ordinal = 1))
        val providerB = PortCapabilityImpl().registerProvider<Handler>("beta", TaggedHandler("beta"))
            .offered(Offer(priority = 10, ordinal = 1))
        val providerC = PortCapabilityImpl().registerProvider<Handler>("gamma", TaggedHandler("gamma"))
            .offered(Offer(priority = 10, ordinal = 1))

        val forward = PortCapabilityImpl().registerConsumer<Handler>(Key("all"), Type<Handler>(), Cardinality.Many)
        listOf(providerA, providerB, providerC).forEach { connectRanked(forward, it).getOrThrow() }

        val reversed = PortCapabilityImpl().registerConsumer<Handler>(Key("all"), Type<Handler>(), Cardinality.Many)
        listOf(providerC, providerA, providerB).forEach { connectRanked(reversed, it).getOrThrow() }

        assertEquals(listOf("alpha", "beta", "gamma"), forward.all().map { it.tag })
        assertEquals(forward.all().map { it.tag }, reversed.all().map { it.tag })
    }

    @Test
    fun atomicProviderMutationAndZeroGapRebindKeepConsumerLive() {
        val providerA = PortCapabilityImpl().registerProvider<Handler>("svc", TaggedHandler("v0"))
        val providerB = PortCapabilityImpl().registerProvider<Handler>("svc", TaggedHandler("b0"))
        val consumer = PortCapabilityImpl().registerConsumer<Handler>("svc")
        connect(consumer, providerA).getOrThrow()

        val v1 = TaggedHandler("v1")
        val v2 = TaggedHandler("v2")
        assertEquals("v0", providerA.update(v1).tag)
        assertEquals("v1", consumer().tag)
        assertFalse(providerA.compareAndSet(TaggedHandler("stale"), v2))
        assertTrue(providerA.compareAndSet(v1, v2))
        assertEquals("v2", consumer().tag)

        rebind(consumer, providerB).getOrThrow()
        assertEquals("b0", consumer().tag)
        assertEquals(1, consumer.edges.size)
        assertTrue(providerA.edges.isEmpty())

        providerB.close()
        assertFailsWith<IllegalStateException> { providerB.update(TaggedHandler("closed")) }
        disconnect(consumer, providerB)
    }
}
