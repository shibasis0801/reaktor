package dev.shibasis.reaktor.auth

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import dev.shibasis.reaktor.auth.api.LoginRequest
import dev.shibasis.reaktor.auth.api.LoginResponse
import dev.shibasis.reaktor.auth.api.LogoutRequest
import dev.shibasis.reaktor.auth.api.MintPatRequest
import dev.shibasis.reaktor.auth.api.MintPatResponse
import dev.shibasis.reaktor.auth.api.RefreshRequest
import dev.shibasis.reaktor.auth.api.RefreshResponse
import dev.shibasis.reaktor.auth.api.TokenRequest
import dev.shibasis.reaktor.auth.api.TokenResponse
import dev.shibasis.reaktor.auth.api.TokenSet
import dev.shibasis.reaktor.auth.api.VerifyPatRequest
import dev.shibasis.reaktor.auth.db.AppRepository
import dev.shibasis.reaktor.auth.db.AuthRepository
import dev.shibasis.reaktor.auth.jwt.AuthenticatedUser
import dev.shibasis.reaktor.auth.jwt.JwtMinter
import dev.shibasis.reaktor.auth.jwt.JwtVerifier
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeGraph
import dev.shibasis.reaktor.auth.services.LoginInteractor
import dev.shibasis.reaktor.auth.services.SessionRefreshService
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.service.Environment
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Inbound
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Next
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthCredentialRedactionTest {
    @Test
    fun credentialDtosAndLegacyLoginNeverPrintFixtureCredentials() = runBlocking {
        val fixtures = Credentials()
        val response = RefreshResponse(TokenSet(fixtures.access, fixtures.refresh))
        val strings = listOf(
            fixtures.login("fixture-app"), fixtures.token, fixtures.refreshRequest, fixtures.logout,
            fixtures.verifyPat, fixtures.mintPat, MintPatResponse(fixtures.pat), TokenResponse(fixtures.access), response,
        ).map { it.toString() }
        assertRedacted(strings, fixtures.markers)
        assertTrue(fixtures.refresh in json.encodeToString(fixtures.refreshRequest))
        assertTrue(fixtures.access in json.encodeToString(response))

        val adapter = AuthDbFixture.adapter()
        val appId = AuthDbFixture.seedApp()
        val signingKeys = SigningKeys.ephemeralForTesting()
        val verifier = object : JwtVerifier(emptyList(), signingKeys) {
            override suspend fun invoke(loginRequest: LoginRequest): Result<AuthenticatedUser> =
                Result.failure(IllegalArgumentException(loginRequest.idToken))
        }
        val interactor = LoginInteractor(
            AuthRepository(adapter), AppRepository(adapter), verifier, JwtMinter(signingKeys), SessionRefreshService(),
        )
        val logs = captureLogs {
            assertEquals(LoginResponse.Failure.InvalidIdToken, interactor.login(fixtures.login(appId)))
        }
        assertRedacted(logs, fixtures.markers)
    }

    @Test
    fun authTransportHidesCredentialsFromErrorRepliesAndExceptionLogs() = runBlocking {
        val fixtures = Credentials()
        val served = AuthRuntimeGraph.create(AuthDbFixture.adapter()).service
        val service = served.service
        val requests = listOf(
            service.login to json.encodeToString(fixtures.login(AuthDbFixture.seedApp())),
            service.token to json.encodeToString(fixtures.token),
            service.sessionRefresh to json.encodeToString(fixtures.refreshRequest),
            service.sessionLogout to json.encodeToString(fixtures.logout),
            service.verifyPat to json.encodeToString(fixtures.verifyPat),
            service.mintPat to json.encodeToString(fixtures.mintPat),
        )
        val headers = mapOf("Authorization" to "Bearer ${fixtures.header}")
        val logs = captureLogs {
            for ((operation, payload) in requests) {
                val reply = served.handle(operation, Inbound(headers = headers, body = payload))
                assertTrue(reply.status < 500)
                assertRedacted(listOf(reply.body, reply.headers.toString()), fixtures.markers)

                val malformed = served.handle(operation, Inbound(body = """{"fixture":"${fixtures.body}"?}"""))
                assertEquals(400, malformed.status)
                assertRedacted(listOf(malformed.body), fixtures.markers)
            }
            served.intercept(object : Interceptor {
                override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R =
                    throw IllegalArgumentException(fixtures.markers.joinToString())
            })
            for ((operation, payload) in requests) {
                val reply = served.handle(operation, Inbound(headers = headers, body = payload))
                assertEquals(500, reply.status)
                assertRedacted(listOf(reply.body, reply.headers.toString()), fixtures.markers)
            }
        }
        assertTrue(logs.any { "Unhandled failure" in it })
        assertRedacted(logs, fixtures.markers)
    }

    private suspend fun captureLogs(block: suspend () -> Unit): List<String> {
        val entries = ConcurrentLinkedQueue<String>()
        val writers = Logger.config.logWriterList
        val severity = Logger.config.minSeverity
        Logger.setMinSeverity(Severity.Verbose)
        Logger.setLogWriters(object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                entries += message + tag + throwable?.stackTraceToString().orEmpty()
            }
        })
        try {
            block()
        } finally {
            Logger.setLogWriters(writers)
            Logger.setMinSeverity(severity)
        }
        return entries.toList()
    }

    private fun assertRedacted(outputs: List<String>, markers: List<String>) {
        assertTrue(outputs.none { output -> markers.any { it in output } }, "An auth diagnostic contained a credential")
    }

    private class Credentials {
        val markers = mutableListOf<String>()
        val id = marker("id")
        val pat = marker("pat")
        val refresh = marker("refresh")
        val access = marker("access")
        val header = marker("header")
        val body = marker("body")
        val token = TokenRequest(
            grantType = "client_credentials",
            rawToken = pat,
            clientId = "fixture",
            clientSecret = marker("secret"),
            subjectToken = marker("subject"),
            actorToken = marker("actor"),
            clientAssertion = marker("assertion"),
            headers = mutableMapOf("Authorization" to header),
            queryParams = mutableMapOf("credential" to marker("query")),
            pathParams = mutableMapOf("credential" to marker("path")),
            environment = Environment.STAGE,
        )
        val refreshRequest = RefreshRequest(refresh, environment = Environment.STAGE)
        val logout = LogoutRequest(marker("logout"), environment = Environment.STAGE)
        val mintPat = MintPatRequest("fixture", headers = mutableMapOf("Authorization" to header), environment = Environment.STAGE)
        val verifyPat = VerifyPatRequest(pat, environment = Environment.STAGE)

        fun login(appId: String) = LoginRequest(id, appId, environment = Environment.STAGE)

        private fun marker(kind: String) = "fixture-$kind-${UUID.randomUUID()}".also(markers::add)
    }
}
