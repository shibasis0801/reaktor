package dev.shibasis.reaktor.google

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asPromise
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServiceAccountAccessTokenProviderTest {
    @Test
    fun eightColdCallersShareOneTokenRequest() = runTest {
        withContext(Dispatchers.Default) {
            val provider = ServiceAccountAccessTokenProvider(credentials())
            val response = CompletableDeferred<String>()
            val started = CompletableDeferred<Unit>()
            val global = js("globalThis")
            val previousFetch = global.fetch
            val previousTimeout = global.AbortSignal.timeout
            val signal = js("new AbortController().signal")
            var calls = 0
            var timeoutMillis = 0
            global.AbortSignal.timeout = { milliseconds: Int ->
                timeoutMillis = milliseconds
                signal
            }
            global.fetch = { url: String, init: dynamic ->
                assertEquals("https://oauth2.googleapis.com/token", url)
                assertEquals("POST", init.method as String)
                assertEquals("application/x-www-form-urlencoded", init.headers["Content-Type"] as String)
                assertEquals(8_000, timeoutMillis)
                assertTrue(init.signal === signal)
                calls++
                started.complete(Unit)
                response.asPromise().then { value -> reply(value) }
            }
            try {
                val waiters = List(8) { async(start = CoroutineStart.UNDISPATCHED) { provider.token() } }
                started.await()
                response.complete("synthetic-value")
                assertEquals(List(8) { "synthetic-value" }, waiters.awaitAll())
                assertEquals("synthetic-value", provider.token())
                assertEquals(1, calls)
            } finally {
                global.fetch = previousFetch
                global.AbortSignal.timeout = previousTimeout
            }
        }
    }

    @Test
    fun cancellingARefreshLetsTheNextWaiterMint() = runTest {
        withContext(Dispatchers.Default) {
            val provider = ServiceAccountAccessTokenProvider(credentials())
            val global = js("globalThis")
            val previousFetch = global.fetch
            val started = CompletableDeferred<Unit>()
            var calls = 0
            global.fetch = { _: String, _: dynamic ->
                calls++
                if (calls == 1) {
                    started.complete(Unit)
                    Promise<dynamic> { _, _ -> }
                } else {
                    Promise.resolve<dynamic>(reply("replacement-value"))
                }
            }
            try {
                val first = async { provider.token() }
                started.await()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { provider.token() }
                first.cancelAndJoin()
                assertTrue(first.isCancelled)
                assertEquals("replacement-value", waiter.await())
                assertEquals(2, calls)
            } finally {
                global.fetch = previousFetch
            }
        }
    }

    private suspend fun credentials(): String {
        val crypto = js("globalThis.crypto")
        val algorithm = js("({ name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' })")
        val keys = crypto.subtle.generateKey(algorithm, true, arrayOf("sign", "verify")).unsafeCast<Promise<dynamic>>().await()
        val encoded = crypto.subtle.exportKey("pkcs8", keys.privateKey).unsafeCast<Promise<dynamic>>().await()
        val buffer = js("globalThis.Buffer")
        val base64 = buffer.from(encoded).toString("base64").unsafeCast<String>()
        return buildJsonObject {
            put("client_email", "sender@example.invalid")
            put("private_key", base64)
        }.toString()
    }

    private fun reply(value: String): dynamic {
        val response = js("({ ok: true, status: 200 })")
        response.text = { Promise.resolve("""{"access_token":"$value","expires_in":3600}""") }
        return response
    }
}
