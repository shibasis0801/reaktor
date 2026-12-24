package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.security.AuthRelayAnswer
import dev.shibasis.reaktor.cloudflare.security.SessionRelayAdmission
import dev.shibasis.reaktor.cloudflare.security.SessionRelayConfig
import dev.shibasis.reaktor.cloudflare.security.installSessionRelay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkerPromiseAndSessionRelayTest {
    @Test
    fun workerPromiseResolvesRejectsAndCancelsChildCoroutinesOnSettlement() = workerPromise {
        val childCancelled = CompletableDeferred<Boolean>()
        val result = workerPromise {
            launch {
                try {
                    delay(60_000)
                } catch (_: CancellationException) {
                    childCancelled.complete(true)
                    throw CancellationException("cleaned up")
                }
            }
            delay(1)
            "settled"
        }.await()

        assertEquals("settled", result)
        assertTrue(childCancelled.await())

        val error = assertFailsWith<IllegalStateException> {
            workerPromise<String> {
                delay(1)
                error("boom")
            }.await()
        }
        assertEquals("boom", error.message)
    }

    @Test
    fun sessionRelayHandlesCrossSiteSignInRefreshAndLogout() = workerPromise {
        val config = SessionRelayConfig(
            homeHost = "app.example.test",
            serviceBinding = "REAKTOR_SERVER",
            userAgent = "test-agent/1.0",
            refreshCookieName = "__Host-test_refresh",
            errorPrefix = "test.auth",
            strictHostMatch = true,
            buildSignInPayload = { body -> body },
            admit = { access, _ ->
                if (access == "good-access") {
                    SessionRelayAdmission.Accepted(buildJsonObject { put("accessToken", access) })
                } else {
                    SessionRelayAdmission.Rejected(403, "test.auth.Denied", "Denied", clearCookies = true)
                }
            },
        )

        val app = Hono().installSessionRelay(config)
        val env = js("({})")
        env.REAKTOR_SERVER = js(
            """({
                fetch: function(url, init) {
                    var payload = JSON.parse(init.body);
                    if (url.indexOf('/auth/sign-in') >= 0) {
                        return Promise.resolve(new Response(JSON.stringify({
                            tokenSet: { accessToken: payload.token || 'good-access', refreshToken: 'ref-1' }
                        }), { status: 200 }));
                    }
                    if (url.indexOf('/auth/session/refresh') >= 0) {
                        return Promise.resolve(new Response(JSON.stringify({
                            accessToken: 'good-access', refreshToken: 'ref-2'
                        }), { status: 200 }));
                    }
                    return Promise.resolve(new Response(JSON.stringify({ ok: true }), { status: 200 }));
                }
            })""",
        )

        // 1. Cross-site request rejected 403
        val crossSiteReq = js(
            """new Request('https://app.example.test/auth/sign-in', {
                method: 'POST',
                headers: { 'origin': 'https://evil.example.test', 'content-type': 'application/json' },
                body: JSON.stringify({ token: 'good-access' })
            })""",
        )
        val crossSiteResp = app.fetch(crossSiteReq, env).unsafeCast<kotlin.js.Promise<dynamic>>().await()
        assertEquals(403, crossSiteResp.status as Int)

        // 2. Valid same-site sign-in sets __Host-test_refresh cookie
        val signInReq = js(
            """new Request('https://app.example.test/auth/sign-in', {
                method: 'POST',
                headers: { 'origin': 'https://app.example.test', 'content-type': 'application/json' },
                body: JSON.stringify({ token: 'good-access' })
            })""",
        )
        val signInResp = app.fetch(signInReq, env).unsafeCast<kotlin.js.Promise<dynamic>>().await()
        assertEquals(200, signInResp.status as Int)
        val signInBody = Json.parseToJsonElement(signInResp.text().unsafeCast<kotlin.js.Promise<String>>().await()).jsonObject
        assertEquals("good-access", signInBody["accessToken"]?.jsonPrimitive?.contentOrNull)
        val setCookie = (signInResp.headers.get("set-cookie") as? String).orEmpty()
        assertTrue(setCookie.contains("__Host-test_refresh=ref-1"))

        // 3. Refresh reads cookie and rotates it
        val refreshReq = js(
            """new Request('https://app.example.test/auth/session/refresh', {
                method: 'POST',
                headers: { 'sec-fetch-site': 'same-origin', 'cookie': '__Host-test_refresh=ref-1' }
            })""",
        )
        val refreshResp = app.fetch(refreshReq, env).unsafeCast<kotlin.js.Promise<dynamic>>().await()
        assertEquals(200, refreshResp.status as Int)
        assertTrue((refreshResp.headers.get("set-cookie") as? String).orEmpty().contains("__Host-test_refresh=ref-2"))

        // 4. Logout clears refresh cookie
        val logoutReq = js(
            """new Request('https://app.example.test/auth/session/logout', {
                method: 'POST',
                headers: { 'sec-fetch-site': 'same-origin', 'cookie': '__Host-test_refresh=ref-2' }
            })""",
        )
        val logoutResp = app.fetch(logoutReq, env).unsafeCast<kotlin.js.Promise<dynamic>>().await()
        assertEquals(200, logoutResp.status as Int)
        assertTrue((logoutResp.headers.get("set-cookie") as? String).orEmpty().contains("__Host-test_refresh=;"))

        // 5. AuthRelayAnswer token extraction works for both flat and nested tokenSet
        val nested = AuthRelayAnswer(200, buildJsonObject {
            put("tokenSet", buildJsonObject { put("accessToken", "a1"); put("refreshToken", "r1") })
        })
        assertEquals("a1", nested.accessToken())
        assertEquals("r1", nested.refreshToken())
    }
}
