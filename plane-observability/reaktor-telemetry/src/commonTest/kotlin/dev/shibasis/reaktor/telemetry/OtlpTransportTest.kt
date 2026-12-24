package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.export.HttpOtlpTransport
import dev.shibasis.reaktor.telemetry.export.OtlpEndpoint
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class OtlpTransportTest {
    private val endpoint = OtlpEndpoint(
        tracesUrl = "https://collector.example.com/v1/traces",
        instanceId = "123456",
        token = "glc_secret",
    )

    @Test
    fun aBatchIsPostedAsJsonWithBasicAuth() = runTest {
        var seenAuth: String? = null
        var seenType: String? = null
        var seenBody: String? = null
        val client = mockClient { request ->
            seenAuth = request.headers[HttpHeaders.Authorization]
            seenType = request.headers[HttpHeaders.ContentType] ?: request.body.contentType?.toString()
            seenBody = request.body.toString()
            respondOk()
        }

        assertTrue(HttpOtlpTransport(endpoint, client).send("""{"resourceSpans":[]}"""))
        // base64("123456:glc_secret")
        assertEquals("Basic MTIzNDU2OmdsY19zZWNyZXQ=", seenAuth)
        assertTrue(seenType.orEmpty().contains("application/json"), "got $seenType")
    }

    @Test
    fun ownedCollectorUsesOneBearerHeader() = runTest {
        val collector = OtlpEndpoint("https://telemetry.reaktor.build/v1/traces", token = "collector-secret")
        val client = mockClient { request ->
            assertEquals(listOf("Bearer collector-secret"), request.headers.getAll(HttpHeaders.Authorization))
            respondOk()
        }
        assertTrue(HttpOtlpTransport(collector, client).send("{}"))
    }

    @Test
    fun privateCollectorHasNoAuthorizationHeader() = runTest {
        val client = mockClient { request ->
            assertEquals(null, request.headers[HttpHeaders.Authorization])
            respondOk()
        }
        assertTrue(HttpOtlpTransport(OtlpEndpoint("http://localhost:4318/v1/traces"), client).send("{}"))
    }

    @Test
    fun explicitAuthorizationReplacesGeneratedCredentials() = runTest {
        val collector = endpoint.copy(headers = mapOf("authorization" to "Bearer explicit-secret"))
        val client = mockClient { request ->
            assertEquals(listOf("Bearer explicit-secret"), request.headers.getAll(HttpHeaders.Authorization))
            respondOk()
        }
        assertTrue(HttpOtlpTransport(collector, client).send("{}"))
        assertFalse(collector.toString().contains("explicit-secret"))
    }

    @Test
    fun theTokenIsNeverInTheStringForm() {
        assertFalse(endpoint.toString().contains("glc_secret"))
        assertTrue(endpoint.toString().contains("redacted"))
    }

    @Test
    fun aRateLimitIsRetriedAndThenSucceeds() = runTest {
        var calls = 0
        val waits = mutableListOf<Long>()
        val client = mockClient {
            calls++
            if (calls < 3) respondError(HttpStatusCode.TooManyRequests) else respondOk()
        }

        assertTrue(HttpOtlpTransport(endpoint, client, delayMs = { waits += it }).send("{}"))
        assertEquals(3, calls)
        assertEquals(listOf(250L, 500L), waits)
    }

    @Test
    fun numericRetryAfterOverridesBackoffAndIsCapped() = runTest {
        var calls = 0
        val waits = mutableListOf<Long>()
        val client = mockClient {
            when (++calls) {
                1 -> respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "2"))
                2 -> respond("", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.RetryAfter, "99999999999999999999"))
                else -> respondOk()
            }
        }

        assertTrue(HttpOtlpTransport(endpoint, client, delayMs = { waits += it }).send("{}"))
        assertEquals(listOf(2_000L, 5_000L), waits)
    }

    @Test
    fun aServerFaultIsRetriedUpToTheAttemptLimitThenCounted() = runTest {
        var calls = 0
        val waits = mutableListOf<Long>()
        val client = mockClient {
            calls++
            respondError(HttpStatusCode.BadGateway)
        }
        val transport = HttpOtlpTransport(endpoint, client, maxAttempts = 6, delayMs = { waits += it })

        assertFalse(transport.send("{}"))
        assertEquals(6, calls)
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L, 2_000L), waits)
        assertEquals(1, transport.status.batchesRejected)
        assertEquals(502, transport.status.lastHttpStatus)
        assertFalse(transport.status.healthy)
    }

    @Test
    fun aRefusedPayloadIsNotRetried() = runTest {
        var calls = 0
        val client = mockClient(expectSuccess = true) {
            calls++
            respondError(HttpStatusCode.BadRequest)
        }
        val transport = HttpOtlpTransport(endpoint, client, delayMs = { error("400 must not back off") })

        assertFalse(transport.send("{}"))
        assertEquals(1, calls, "a 400 is permanent for this payload and must not be resent")
        assertTrue(transport.status.lastError.orEmpty().contains("not retried"))
    }

    @Test
    fun aNetworkFailureIsCountedRatherThanThrown() = runTest {
        val waits = mutableListOf<Long>()
        val client = mockClient { throw RuntimeException("dns failure") }
        val transport = HttpOtlpTransport(endpoint, client, maxAttempts = 2, delayMs = { waits += it })

        assertFalse(transport.send("{}"))
        assertEquals(listOf(250L), waits)
        assertEquals("dns failure", transport.status.lastError)
        assertEquals(1, transport.status.batchesRejected)
    }

    @Test
    fun aTimedOutRequestCanSucceedOnTheNextAttempt() = runTest {
        var calls = 0
        val waits = mutableListOf<Long>()
        val client = mockClient { if (++calls == 1) awaitCancellation() else respondOk() }
        val transport = HttpOtlpTransport(endpoint, client, requestTimeout = 50.milliseconds, delayMs = { waits += it })

        assertTrue(transport.send("{}"))
        assertEquals(50L, currentTime)
        assertEquals(2, calls)
        assertEquals(listOf(250L), waits)
        assertEquals(1, transport.status.batchesSent)
        assertTrue(transport.status.healthy)
        client.close()
    }

    @Test
    fun aCallerTimeoutPropagatesWithoutRetryingOrRejectingTheBatch() = runTest {
        var calls = 0
        val client = mockClient {
            calls++
            awaitCancellation()
        }
        val transport = HttpOtlpTransport(endpoint, client, requestTimeout = 50.milliseconds, delayMs = { error("Cancellation must not retry") })

        assertFailsWith<TimeoutCancellationException> { withTimeout(20.milliseconds) { transport.send("{}") } }
        assertEquals(1, calls)
        assertEquals(0, transport.status.batchesRejected)
        client.close()
    }

    @Test
    fun statusReportsWhatActuallyLeft() = runTest {
        val client = mockClient { respondOk() }
        val transport = HttpOtlpTransport(endpoint, client)

        repeat(4) { transport.send("{}") }

        assertEquals(4, transport.status.batchesSent)
        assertEquals(200, transport.status.lastHttpStatus)
        assertTrue(transport.status.healthy)
    }

    @Test
    fun anInsecureEndpointIsRefusedAtConstruction() {
        assertFailsWith<IllegalArgumentException> {
            OtlpEndpoint("http://otlp.example.com/v1/traces", "1", "t")
        }
        // A local collector over plain http stays allowed.
        OtlpEndpoint("http://localhost:4318/v1/traces", "1", "t")
    }

    private fun TestScope.mockClient(
        expectSuccess: Boolean = false,
        handler: MockRequestHandler,
    ): HttpClient = HttpClient(MockEngine) {
        this.expectSuccess = expectSuccess
        engine {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler(handler)
        }
    }
}
