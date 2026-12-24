package dev.shibasis.reaktor.service.contract.stream

import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.ServiceAccess
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.contract.CallMetadata
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Family
import dev.shibasis.reaktor.service.contract.Idempotency
import dev.shibasis.reaktor.service.contract.Interceptors
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.Metadata
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Retry
import dev.shibasis.reaktor.service.contract.Served
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Side
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.exchange
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private open class Pipeline : Service("test.pipeline") {
    override val access = ServiceAccess(Callers.SignedIn, mapOf("commit" to Callers.Holding("commit")))
    open val commit by post<Int, Int>("/commit", Effect.Destructive, Idempotency.Keyed)
    open val events by stream<Int, Int>()
    open val collect by clientStream<Int, Int>()
    open val relay by bidiStream<Int, Int>()
}

private class Running : Pipeline() {
    var writes = 0
    var completed = 0
    val traces = mutableListOf<String>()

    private suspend fun inspect(value: Int): Int {
        val exchange = exchange()
        check(exchange.side == Side.Server && exchange.principal != null)
        traces += exchange.call.trace.traceId
        if (value < 0) awaitCancellation()
        return value
    }

    override val commit = super.commit.handle {
        inspect(it)
        ++writes
    }
    override val events = super.events.handle { value ->
        flow {
            try {
                emit(inspect(value))
                emit(inspect(-1))
            } finally {
                completed++
            }
        }
    }
    override val collect = super.collect.handle { it.map { value -> inspect(value) }.toList().sum() }
    override val relay = super.relay.handle { it.map { value -> inspect(value) } }
}

private open class Commands : Service("test.commands") {
    open val erase by delete<Int, Int>("/erase", effect = Effect.Destructive)
    open val replace by put<Int, Int>("/replace", effect = Effect.Destructive)
    open val sync by call<Int, Int>(effect = Effect.ReadOnly)
}

private class RunningCommands : Commands() {
    var writes = 0

    private fun ambiguous(): Int {
        writes++
        throw Unavailable("No acknowledgement", 503)
    }

    override val erase = super.erase.handle { ambiguous() }
    override val replace = super.replace.handle { ambiguous() }
    override val sync = super.sync.handleSync { it + 1 }
}

class EnforcementTest {
    private val principal = ServicePrincipal("tester", setOf("commit"))
    private val key = mapOf(Metadata.IdempotencyKey to "once")

    @Test
    fun everyFamilyEnforcesAccessBeforeExecutionEvenOnDirectCalls() = runTest {
        val server = Running()
        val endpoint = Served(server)
        val client = Pipeline() over LocalLink(endpoint, fastPath = true)
        for (api in listOf(server, client)) {
            assertEquals(401, assertFailsWith<Rejected> { api.commit(1) }.status)
            assertFailsWith<Rejected> { api.events(1).first() }
            assertFailsWith<Rejected> { api.collect(flowOf(1)) }
            assertFailsWith<Rejected> { api.relay(flowOf(1)).first() }
        }
        val spoof = """
            {"allowed":true,"relation":"can_invoke","object":"operation:test.pipeline.commit","subject":"x"}
        """.trimIndent()
        val forged = mapOf(ServiceCall.AccessAttribute to spoof)
        assertFailsWith<Rejected> { endpoint.call(server.commit, 1, Metadata(key), forged) }
        val denied = StreamInterceptor(authenticate = { ServicePrincipal("reader") })
        Interceptors.within(denied) {
            assertEquals(403, assertFailsWith<Rejected> { server.commit(1) }.status)
            assertEquals(3, server.collect(flowOf(1, 2)))
        }
        assertFailsWith<Rejected> { server.collect(flowOf(1)) }
        assertEquals(0, server.writes)
    }

    @Test
    fun defaultLedgerIsSharedAcrossDirectAndLocalPathsAndStillAuthenticatesReplays() = runTest {
        val server = Running()
        val endpoint = Served(server)
        val client = Pipeline() over LocalLink(endpoint)
        val authorized = StreamInterceptor(authenticate = { principal })
        endpoint.intercept(authorized)
        withContext(CallMetadata(key)) {
            val a = async { server.commit(3) }
            val b = async { client.commit(3) }
            assertEquals(a.await(), b.await())
            assertEquals(1, Served(server).call(server.commit, 3, Metadata(key)))
            assertFailsWith<Rejected> { client.commit(4) }
            endpoint.interceptors.remove(authorized)
            assertFailsWith<Rejected> { server.commit(3) }
        }
        assertEquals(1, server.writes)
    }

    @Test
    fun twoAuthenticatedSubjectsCannotReplayOneAnothersResult() = runTest {
        val server = Running()
        suspend fun execute(subject: String): Int {
            val identity = StreamInterceptor(authenticate = { ServicePrincipal(subject, setOf("commit")) })
            return Interceptors.within(identity) {
                withContext(CallMetadata(key)) { server.commit(7) }
            }
        }
        assertEquals(1, execute("one"))
        assertEquals(2, execute("two"))
        assertEquals(1, execute("one"))
        assertEquals(2, server.writes)
    }

    @Test
    fun inputOutputAndTraceRemainInScopeUntilTheLastElement() = runTest {
        val events = mutableListOf<Pair<Family, StreamEvent>>()
        val server = Running()
        val clientTraces = mutableListOf<String>()
        val endpoint = Served(server).intercept(StreamInterceptor({ principal }) { call, event ->
            events += call.family to event
        })
        val api = Pipeline() over LocalLink(endpoint).intercept(StreamInterceptor { call, event ->
            if (event == StreamEvent.Input) clientTraces += call.call.trace.traceId
        })
        assertEquals(1, api.commit(1))
        assertEquals(3, api.collect(flowOf(1, 2)))
        assertEquals(listOf(4, 5), api.relay(flowOf(4, 5)).toList())
        assertEquals(7, api.events(7).first())
        assertTrue(server.traces.all { it in clientTraces })
        assertEquals(2, events.count { it == (Family.ClientStream to StreamEvent.Input) })
        assertEquals(2, events.count { it == (Family.BidiStream to StreamEvent.Output) })
        assertEquals(1, events.count { it == (Family.Call to StreamEvent.Completed) })
        assertEquals(1, server.completed)
    }

    @Test
    fun deadlineCancelsTheProducerAfterOpeningAndWhileConsumingInput() = runTest {
        val server = Running()
        val endpoint = Served(server).intercept(StreamInterceptor(authenticate = { principal }))
        val api = Pipeline() over LocalLink(endpoint, deadline = 100.milliseconds)
        assertFailsWith<OutcomeUnknown> { api.events(1).toList() }
        assertEquals(1, server.completed)
        assertFailsWith<OutcomeUnknown> { api.collect(flow { delay(1.seconds); emit(1) }) }
        assertFailsWith<OutcomeUnknown> { api.relay(flowOf(-1)).toList() }
        assertFailsWith<OutcomeUnknown> { api.commit(-1) }
        assertEquals(0, server.writes)
        val expired = Metadata(mapOf(Metadata.Deadline to "0"))
        assertFailsWith<Unavailable> { endpoint.stream(server.events, 1, expired).first() }
        assertEquals(1, server.completed)
    }

    @Test
    fun ambiguousDestructivePutAndDeleteAreNeverRepeatedByHttpVerb() = runTest {
        val server = RunningCommands()
        val api = Commands() over LocalLink(server).intercept(Retry(attempts = 4))
        assertFailsWith<Unavailable> { api.erase(1) }
        assertFailsWith<Unavailable> { api.replace(2) }
        assertEquals(2, server.writes)
    }

    @Test
    fun cachedHandlesCannotOutliveEndpointOrLinkEnforcement() {
        val server = RunningCommands()
        val endpoint = Served(server)
        val link = LocalLink(endpoint, fastPath = true)
        val client = Commands() over link
        val handle = assertNotNull(link.directHandle(client.sync))
        assertEquals(2, handle(1))
        link.identity = { mapOf("actor" to "reader") }
        assertFailsWith<UnsupportedOperationException> { handle(1) }
        assertNull(link.directHandle(client.sync))
        endpoint.intercept(StreamInterceptor())
        assertFailsWith<UnsupportedOperationException> { server.sync.callSync(1) }
    }
}
