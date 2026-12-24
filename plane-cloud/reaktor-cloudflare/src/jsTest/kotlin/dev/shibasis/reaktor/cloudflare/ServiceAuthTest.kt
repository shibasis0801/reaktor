package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.security.ServiceTokenTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ServiceAuthTest {
    private val context = cloudflareContext(js("({SERVICE_CLIENT_ID:'worker', SERVICE_CLIENT_SECRET:'shh'})"))

    private fun binding(audience: String) = serviceAccountAuth(secret("SERVICE_CLIENT_ID"), secret("SERVICE_CLIENT_SECRET"), audience,
        listOf("bestbuds.worker"), "https://auth.invalid/token")

    @Test fun cachedTokenIsReusedWithoutCrossRequestPromiseSharing() = runTest {
        var requests = 0
        val authority = ServiceTokenTransport { _, _, _ ->
            requests++
            """{"accessToken":"one","expiresInSeconds":300}"""
        }
        assertEquals("Bearer one", withContext(authority) { context.serviceAccountBearer(binding("parallel")) })
        assertEquals(1, requests)
        val callers = List(5) { async(authority) { context.serviceAccountBearer(binding("parallel")) } }
        assertEquals(List(5) { "Bearer one" }, callers.awaitAll())
        assertEquals(1, requests)
    }

    @Test fun aFailedRequestDoesNotCacheFailureAndTheNextCallAsksAgain() = runTest {
        var requests = 0
        val authority = ServiceTokenTransport { _, _, _ ->
            requests++
            if (requests == 1) error("authority unavailable") else """{"accessToken":"two","expiresInSeconds":300}"""
        }
        withContext(authority) {
            assertTrue(runCatching { context.serviceAccountBearer(binding("failure")) }.isFailure)
            assertEquals(1, requests)
            assertEquals("Bearer two", context.serviceAccountBearer(binding("failure")))
            assertEquals(2, requests)
        }
    }

    @Test fun aStuckRequestNeverBlocksOtherRequests() = runTest {
        val stuck = CompletableDeferred<String>()
        var requests = 0
        val authority = ServiceTokenTransport { _, _, _ ->
            requests++
            if (requests == 1) stuck.await() else """{"accessToken":"three","expiresInSeconds":300}"""
        }
        withContext(authority) {
            val first = async { runCatching { context.serviceAccountBearer(binding("stuck")) } }
            testScheduler.runCurrent()
            assertEquals("Bearer three", context.serviceAccountBearer(binding("stuck")))
            assertEquals(2, requests)
            stuck.completeExceptionally(IllegalStateException("never answered"))
            assertIs<IllegalStateException>(first.await().exceptionOrNull())
        }
    }
}
