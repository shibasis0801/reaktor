package dev.shibasis.reaktor.core

import dev.shibasis.reaktor.core.command.TypedCommand
import dev.shibasis.reaktor.core.command.dispatch
import dev.shibasis.reaktor.core.config.parseEnvConfig
import dev.shibasis.reaktor.core.state.FieldUpdate
import dev.shibasis.reaktor.core.state.Loadable
import dev.shibasis.reaktor.core.state.applyTo
import dev.shibasis.reaktor.core.state.map
import dev.shibasis.reaktor.core.structs.TtlLruCache
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CoreAbstractionsTest {
    @Test
    fun loadableAndFieldUpdatePreserveExhaustiveTransitions() {
        val loading: Loadable<Int> = Loadable.Loading
        assertTrue(loading.isLoading)
        assertNull(loading.getOrNull())

        val ready = Loadable.Ready(21).map { it * 2 }
        assertTrue(ready.isReady)
        assertEquals(42, ready.getOrNull())

        val initialFailed: Loadable<Int> = Loadable.Failed("offline")
        val failed = initialFailed.map { it * 2 }
        assertTrue(failed.isFailed)
        assertNull(failed.getOrNull())

        assertEquals("keep", FieldUpdate.Unchanged.applyTo("keep"))
        assertEquals("next", FieldUpdate.Set("next").applyTo("keep"))
        assertNull(FieldUpdate.Clear.applyTo("keep"))
    }

    @Test
    fun ttlLruCacheEvictsLeastRecentlyUsedAndExpiredEntries() {
        var now = 1_000L
        val cache = TtlLruCache<String, Int>(maxEntries = 2, ttl = 5.seconds) { now }

        cache.put("a", 1)
        cache.put("b", 2)
        assertEquals(1, cache.get("a"))

        cache.put("c", 3)
        assertNull(cache.get("b"))
        assertEquals(1, cache.get("a"))
        assertEquals(3, cache.get("c"))

        now += 6_000L
        assertNull(cache.get("a"))
        assertEquals(0, cache.size)
    }

    @Test
    fun parseEnvConfigValidatesTypesAndAggregatesErrors() {
        data class SampleConfig(val host: String, val port: Int, val tls: Boolean)

        val valid = parseEnvConfig(mapOf("HOST" to "api.example.com", "PORT" to "8443", "TLS" to "true")) {
            SampleConfig(
                host = requiredString("HOST"),
                port = optionalInt("PORT", 8080),
                tls = optionalBoolean("TLS", false),
            )
        }
        assertEquals(SampleConfig("api.example.com", 8443, true), valid)

        val error = assertFailsWith<IllegalArgumentException> {
            parseEnvConfig(mapOf("PORT" to "not-a-number", "TLS" to "maybe")) {
                SampleConfig(
                    host = requiredString("HOST"),
                    port = optionalInt("PORT", 8080),
                    tls = optionalBoolean("TLS", false),
                )
            }
        }
        val message = error.message.orEmpty()
        assertTrue("HOST" in message)
        assertTrue("PORT" in message)
        assertTrue("TLS" in message)
    }

    @Test
    fun typedCommandDispatchesWithoutStringRouting() {
        val counter = mutableListOf(10)
        val addFive = object : TypedCommand<MutableList<Int>, Int> {
            override fun execute(context: MutableList<Int>): Int {
                context[0] += 5
                return context[0]
            }
        }
        assertEquals(15, counter.dispatch(addFive))
    }
}
