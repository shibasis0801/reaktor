package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.api.*
import dev.shibasis.reaktor.auth.kernel.*
import dev.shibasis.reaktor.service.Environment
import dev.shibasis.reaktor.service.contract.HttpLink
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class AuthAdapterSessionTest {
    private fun client(onLogin: suspend (LoginRequest) -> LoginResponse, onLogout: suspend (LogoutRequest) -> LogoutResponse = { LogoutResponse(success = true) }): AuthService =
        object : AuthService() {
            override val login = super.login.handle { request -> onLogin(request) }
            override val sessionLogout = super.sessionLogout.handle { request -> onLogout(request) }
            override val sessionRefresh = super.sessionRefresh.handle { RefreshResponse(TokenSet("refreshed", "refresh", expiresInSeconds = 3600)) }
        } over HttpLink("https://unused.example.test")
    private fun DesktopAuthAdapter.provider(block: suspend () -> Result<GoogleUser>) {
        register(UserProvider.GOOGLE, object : GoogleAuthProvider<DesktopAuthAdapter>(this) {
            override suspend fun login() = block()
            override suspend fun getUser() = block()
        })
    }
    private val user = GoogleUser("fixture-id-token", "Ada", "Lovelace", "ada@example.test", "")

    @Test fun providerProofIsAvailableOnceAfterSuccessfulInteractiveLogin() = runBlocking {
        val context = AuthContext(principal = PrincipalRef("fixture-user", PrincipalKind.USER), appId = "app", audience = "app", method = AuthMethod.ACCESS_TOKEN)
        val profile = kotlinx.serialization.json.buildJsonObject { put("imageUrl", kotlinx.serialization.json.JsonPrimitive("https://lh3.googleusercontent.com/ada")) }
        val response = LoginResponse.Success(context.toSnapshot(), profile, TokenSet("access", "refresh", expiresInSeconds = 60))
        var stored: StoredAuthSession? = null
        val store = object : AuthSessionStore {
            override suspend fun read(environment: Environment) = stored
            override suspend fun write(environment: Environment, session: StoredAuthSession) { stored = session }
            override suspend fun clear(environment: Environment) { stored = null }
        }
        val adapter = DesktopAuthAdapter(client({ response }), store)
        adapter.provider { Result.success(user) }
        assertIs<LoginResponse.Success>(adapter.login("app", userProvider = UserProvider.GOOGLE))
        assertEquals(profile, stored?.profile)
        assertEquals(profile, adapter.accountProfile())
        val resumed = DesktopAuthAdapter(client({ response }), store)
        assertTrue(resumed.resumeSession())
        assertEquals(profile, resumed.accountProfile())
        assertEquals("fixture-id-token", adapter.takeProviderIdentityToken())
        assertNull(adapter.takeProviderIdentityToken())
        adapter.logout()
        assertNull(adapter.accountProfile())
        assertNull(adapter.takeProviderIdentityToken())
    }

    @Test fun providerAndServerCancellationPropagateAndRestoreIdleState() = runBlocking<Unit> {
        val adapter = DesktopAuthAdapter(client({ throw CancellationException("server cancelled") }))
        adapter.provider { Result.failure(CancellationException("provider cancelled")) }
        assertFailsWith<CancellationException> { adapter.login("app", userProvider = UserProvider.GOOGLE) }
        assertIs<AuthLoginState.Idle>(adapter.currentLoginState)
        adapter.provider { Result.success(user) }
        assertFailsWith<CancellationException> { adapter.login("app", userProvider = UserProvider.GOOGLE) }
        assertIs<AuthLoginState.Idle>(adapter.currentLoginState)
    }

    @Test fun concurrentLoginsCannotMixProviderOrEnvironmentState() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val environments = mutableListOf<Environment>()
        var providerCalls = 0
        val adapter = DesktopAuthAdapter(client({ environments += it.environment; LoginResponse.Failure.InvalidAppId }))
        adapter.provider { providerCalls++; release.await(); Result.success(user) }
        val first = async(start = CoroutineStart.UNDISPATCHED) { adapter.login("app", Environment.PROD, UserProvider.GOOGLE) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { adapter.login("app", Environment.STAGE, UserProvider.GOOGLE) }
        assertEquals(1, providerCalls)
        release.complete(Unit); first.await(); second.await()
        assertEquals(listOf(Environment.PROD, Environment.STAGE), environments)
        assertEquals(2, providerCalls)
    }

    @Test fun aRefusedRefreshEndsTheSessionOnceEvenWhenStorageCannotForgetIt() = runBlocking {
        val context = AuthContext(principal = PrincipalRef("fixture-user", PrincipalKind.USER), appId = "app", audience = "app", method = AuthMethod.ACCESS_TOKEN)
        val expired = StoredAuthSession(context, TokenSet("access", "refused", expiresInSeconds = 60), expiresAtEpochMillis = 0, profile = null)
        var refreshes = 0
        val store = object : AuthSessionStore {
            override suspend fun read(environment: Environment) = expired
            override suspend fun write(environment: Environment, session: StoredAuthSession) = error("no write expected")
            override suspend fun clear(environment: Environment) = error("storage unavailable")
        }
        val refusing = object : AuthService() {
            override val sessionRefresh = super.sessionRefresh.handle { refreshes++; RefreshResponse(statusCode = dev.shibasis.reaktor.core.network.StatusCode.UNAUTHORIZED) }
        } over HttpLink("https://unused.example.test")
        val adapter = DesktopAuthAdapter(refusing, store)
        assertNull(adapter.refreshSession())
        assertTrue(adapter.sessionEndedAt.value > 0)
        assertIs<AuthLoginState.Idle>(adapter.currentLoginState)
        assertNull(adapter.refreshSession())
        assertTrue(adapter.sessionHeaders().isEmpty())
        assertEquals(1, refreshes)
    }

    @Test fun failedOrCancelledSecureStorageRevokesTheNewSessionAndClearsPartialCredentials() = runBlocking {
        for (cancelled in listOf(false, true)) {
            val context = AuthContext(principal = PrincipalRef("fixture-user", PrincipalKind.USER), appId = "app", audience = "app", method = AuthMethod.ACCESS_TOKEN)
            val response = LoginResponse.Success(context.toSnapshot(), JsonObject(emptyMap()), TokenSet("access", "refresh", expiresInSeconds = 60))
            var stored: StoredAuthSession? = null
            var revoked: String? = null
            val store = object : AuthSessionStore {
                override suspend fun read(environment: Environment) = stored
                override suspend fun write(environment: Environment, session: StoredAuthSession) {
                    stored = session
                    if (cancelled) throw CancellationException("storage cancelled") else error("storage failed after partial write")
                }
                override suspend fun clear(environment: Environment) { stored = null }
            }
            val adapter = DesktopAuthAdapter(client({ response }, { revoked = it.refreshToken; LogoutResponse(success = true) }), store)
            adapter.provider { Result.success(user) }
            if (cancelled) assertFailsWith<CancellationException> { adapter.login("app", userProvider = UserProvider.GOOGLE) }
            else assertIs<LoginResponse.Failure>(adapter.login("app", userProvider = UserProvider.GOOGLE))
            assertEquals("refresh", revoked)
            assertNull(stored)
            assertFalse(adapter.currentLoginState is AuthLoginState.Authenticated)
        }
    }
}
