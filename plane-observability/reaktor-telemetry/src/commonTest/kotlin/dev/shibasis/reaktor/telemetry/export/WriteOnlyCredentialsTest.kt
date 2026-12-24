package dev.shibasis.reaktor.telemetry.export

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WriteOnlyCredentialsTest {

    @Test
    fun writeOnlyCredentialsNeverExposeSecretMaterialInMetadataOrStringForm() {
        val secret = "super-secret-otlp-token-9942"
        val creds = WriteOnlyOtlpCredentials.bearer(secret)
        assertTrue(creds.configured)
        assertEquals(AuthScheme.Bearer, creds.scheme)
        assertEquals(setOf(HttpHeaders.Authorization), creds.headerNames)
        val fp1 = assertNotNull(creds.fingerprint)
        assertEquals(12, fp1.length)
        assertFalse(secret in creds.toString())
        assertFalse(secret in fp1)

        creds.setHeader("X-Tenant-Key", "tenant-secret-77")
        assertTrue("X-Tenant-Key" in creds.headerNames)
        assertFalse("tenant-secret-77" in creds.toString())
        val fp2 = assertNotNull(creds.fingerprint)
        assertNotEquals(fp1, fp2)

        creds.clear()
        assertFalse(creds.configured)
        assertEquals(AuthScheme.None, creds.scheme)
        assertTrue(creds.headerNames.isEmpty())
        assertNull(creds.fingerprint)
    }

    @Test
    fun writeOnlyCredentialsTransitionTransportReadinessAndScrubFailureErrors() = runTest {
        val creds = WriteOnlyOtlpCredentials.empty()
        val seenHeaders = mutableListOf<String?>()
        var shouldThrow = false
        val client = mockClient { request ->
            seenHeaders += request.headers[HttpHeaders.Authorization]
            if (shouldThrow) {
                throw IllegalStateException("upstream failed for Bearer tok-alpha-12345 and ?api_key=leak99")
            }
            respondOk()
        }
        val transport = HttpOtlpTransport(
            tracesUrl = "https://collector.example.com/v1/traces",
            credentials = creds,
            client = client,
            requireCredentials = true,
            maxAttempts = 1,
        )

        assertTrue(transport.readiness is ExportReadiness.NotConfigured)
        assertFalse(transport.send("""{"spans":[]}"""))
        assertEquals(0, seenHeaders.size, "Must not send HTTP request before credentials are configured")
        assertEquals(0L, transport.status.batchesRejected)

        creds.setBearer("tok-alpha-12345")
        assertEquals(ExportReadiness.Ready, transport.readiness)
        assertTrue(transport.send("""{"spans":[1]}"""))
        assertEquals<List<String?>>(listOf("Bearer tok-alpha-12345"), seenHeaders)

        shouldThrow = true
        assertFalse(transport.send("""{"spans":[2]}"""))
        val error = assertNotNull(transport.status.lastError)
        assertFalse("tok-alpha-12345" in error, "Secret token must be redacted from error: $error")
        assertFalse("leak99" in error, "Query credential must be redacted from error: $error")
        assertTrue("[REDACTED]" in error)

        creds.clear()
        assertTrue(transport.readiness is ExportReadiness.NotConfigured)
        client.close()
    }

    @Test
    fun writeOnlyCredentialsSupportBasicAuthRotationAndRejectControlChars() = runTest {
        val creds = WriteOnlyOtlpCredentials.basic("inst-42", "first-secret")
        val seen = mutableListOf<String?>()
        val client = mockClient { request ->
            seen += request.headers[HttpHeaders.Authorization]
            respondOk()
        }
        val transport = HttpOtlpTransport("https://collector.example.com/v1/traces", creds, client)

        assertTrue(transport.send("{}"))
        creds.setBearer("rotated-bearer-99")
        assertTrue(transport.send("{}"))
        assertEquals(2, seen.size)
        assertTrue(seen[0].orEmpty().startsWith("Basic "))
        assertEquals("Bearer rotated-bearer-99", seen[1])

        assertFailsWith<IllegalArgumentException> { creds.setBearer("bad\r\nX-Injected: 1") }
        assertFailsWith<IllegalArgumentException> { creds.setHeader("X-Ok", "bad\nval") }
        client.close()
    }

    @Test
    fun otlpEndpointRejectsCredentialQueryParameters() {
        val badUrls = listOf(
            "https://collector.example.com/v1/traces?token=abc123",
            "https://collector.example.com/v1/traces?api_key=xyz",
            "https://collector.example.com/v1/traces?secret=s1",
            "http://localhost:4318/v1/traces?password=pw",
        )
        for (url in badUrls) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for $url") {
                OtlpEndpoint(url)
            }
        }
    }

    private fun TestScope.mockClient(handler: MockRequestHandler): HttpClient = HttpClient(MockEngine) {
        engine {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler(handler)
        }
    }
}
