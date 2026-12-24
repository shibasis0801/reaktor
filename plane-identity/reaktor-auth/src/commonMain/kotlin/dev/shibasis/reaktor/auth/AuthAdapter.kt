package dev.shibasis.reaktor.auth

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.auth.api.AuthService
import dev.shibasis.reaktor.auth.api.DeactivateAccountRequest
import dev.shibasis.reaktor.auth.api.DeactivateAccountResponse
import dev.shibasis.reaktor.auth.api.LoginRequest
import dev.shibasis.reaktor.auth.api.LoginResponse
import dev.shibasis.reaktor.auth.api.RefreshRequest
import dev.shibasis.reaktor.auth.api.RefreshResponse
import dev.shibasis.reaktor.auth.api.LogoutAllRequest
import dev.shibasis.reaktor.auth.api.LogoutRequest
import dev.shibasis.reaktor.auth.api.TokenSet
import dev.shibasis.reaktor.auth.transport.AUTHORIZATION_HEADER
import dev.shibasis.reaktor.auth.transport.bearerAuthorization
import dev.shibasis.reaktor.auth.db.AuthObjectStore
import dev.shibasis.reaktor.auth.toAuthContext
import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.Database
import dev.shibasis.reaktor.service.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Transient OAuth access/refresh grant obtained during an interactive provider login
 * (for example, Google Drive or Calendar scopes requested alongside sign-in).
 * Held only in memory until consumed by the host application.
 */
data class ProviderOAuthGrant(
    val provider: UserProvider,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresInSeconds: Long? = null,
    val scopes: List<String> = emptyList(),
    val clientId: String? = null,
    val email: String? = null,
) {
    override fun toString() =
        "ProviderOAuthGrant(provider=$provider, scopes=$scopes, clientId=$clientId, accessToken=<redacted>)"
}

abstract class AuthAdapter<Controller>(
    controller: Controller,
    private val authClient: AuthService,
    private val sessionStore: AuthSessionStore? = null,
): Adapter<Controller>(controller) {
    private val refreshMutex = Mutex()
    protected var activeEnvironment = Environment.PROD
        private set
    private val _loginState = MutableStateFlow<AuthLoginState>(AuthLoginState.Idle)
    val loginState: StateFlow<AuthLoginState> = _loginState.asStateFlow()
    val currentLoginState: AuthLoginState
        get() = _loginState.value

    private val _sessionEndedAt = MutableStateFlow(0L)
    val sessionEndedAt: StateFlow<Long> = _sessionEndedAt.asStateFlow()

    private var refusedRefreshToken: String? = null
    private val rotatedSessions = mutableMapOf<Environment, StoredAuthSession>()

    /** Provider proof from the latest interactive login, kept only in memory until consumed. */
    private var pendingProviderIdentityToken: String? = null
    private var pendingProviderOAuthGrant: ProviderOAuthGrant? = null

    fun takeProviderIdentityToken(): String? = pendingProviderIdentityToken.also { pendingProviderIdentityToken = null }

    fun takeProviderOAuthGrant(): ProviderOAuthGrant? =
        pendingProviderOAuthGrant.also { pendingProviderOAuthGrant = null }

    protected val providers = hashMapOf<UserProvider, AuthProvider<AuthAdapter<*>, out AuthProviderUser>>()

    /** Providers configured by this platform at application startup. */
    val supportedProviders: Set<UserProvider> get() = providers.keys.toSet()

    fun register(provider: UserProvider, authProvider: AuthProvider<AuthAdapter<*>, out AuthProviderUser>) {
        providers[provider] = authProvider
    }
    fun unregister(provider: UserProvider) {
        providers.remove(provider)
    }
    fun clear() {
        providers.clear()
    }

    suspend fun login(
        appId: String,
        environment: Environment = Environment.PROD,
        userProvider: UserProvider,
        mode: AuthLoginMode = AuthLoginMode.Interactive,
        tenantHint: String? = null,
        contextHint: String? = null,
    ): LoginResponse = refreshMutex.withLock {
        try { loginLocked(appId, environment, userProvider, mode, tenantHint, contextHint) }
        catch (cancelled: CancellationException) { resetLoginState(); throw cancelled }
    }

    private suspend fun loginLocked(
        appId: String,
        environment: Environment,
        userProvider: UserProvider,
        mode: AuthLoginMode,
        tenantHint: String?,
        contextHint: String?,
    ): LoginResponse {
        activeEnvironment = environment
        pendingProviderIdentityToken = null
        pendingProviderOAuthGrant = null
        transitionTo(AuthLoginState.LoadingProvider(userProvider, mode))
        val authProvider = providers[userProvider]
            ?: return failLogin(
                userProvider,
                mode,
                AuthLoginFailure.UnsupportedProvider,
                LoginResponse.Failure.UnsupportedUserProvider
            )

        transitionTo(AuthLoginState.WaitingForProvider(userProvider, mode))
        val providerUser = when (mode) {
            AuthLoginMode.Interactive -> authProvider.login()
            AuthLoginMode.ExistingSession -> authProvider.getUser()
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            return failLogin(
                userProvider,
                mode,
                AuthLoginFailure.ProviderFailed(error.message ?: error::class.simpleName ?: "Provider login failed"),
                LoginResponse.Failure.AppLoginFailure(userProvider)
            )
        }

        Logger.i {
            "Provider login succeeded: provider=$userProvider email=${providerUser.emailId.ifBlank { "<empty>" }} idTokenPresent=${providerUser.idToken.isNotBlank()}"
        }

        transitionTo(AuthLoginState.SigningIntoReaktor(userProvider, providerUser.emailId))
        val response = runCatching {
            authClient.login(
                LoginRequest(
                    idToken = providerUser.idToken,
                    appId = appId,
                    provider = userProvider,
                    tenantHint = tenantHint,
                    contextHint = contextHint,
                    givenName = providerUser.givenName,
                    familyName = providerUser.familyName,
                    profile = providerUser.json(),
                    environment = environment
                )
            )
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            LoginResponse.Failure.ServerError(error.message ?: "Auth service login failed")
        }

        when (response) {
            is LoginResponse.Success -> {
                val context = response.context.toAuthContext()
                try {
                    currentCoroutineContext().ensureActive()
                    cache(response, environment)
                } catch (error: Exception) {
                    withContext(NonCancellable) {
                        runCatching { withTimeout(10_000) {
                            response.tokenSet.refreshToken?.let { token ->
                                authClient.sessionLogout(LogoutRequest(token, environment = environment))
                            }
                        } }
                        runCatchingCancellable {
                            if (sessionStore != null) clearStoredSession(environment) else authStoreOrNull()?.clear()
                        }
                    }
                    if (error is CancellationException) throw error
                    return failLogin(userProvider, mode, AuthLoginFailure.ProviderFailed("Could not securely store the Reaktor session"),
                        LoginResponse.Failure.ServerError("Could not securely store the Reaktor session"))
                }
                rotatedSessions.remove(environment)
                refusedRefreshToken = null
                _sessionEndedAt.value = 0L
                transitionTo(AuthLoginState.Authenticated(context))
                if (mode == AuthLoginMode.Interactive) {
                    pendingProviderIdentityToken = providerUser.idToken
                    val googleUser = providerUser as? GoogleUser
                    val oauthAccess = googleUser?.accessToken?.takeIf(String::isNotBlank)
                    if (oauthAccess != null) {
                        pendingProviderOAuthGrant = ProviderOAuthGrant(
                            provider = userProvider,
                            accessToken = oauthAccess,
                            refreshToken = googleUser.refreshToken?.takeIf(String::isNotBlank),
                            expiresInSeconds = googleUser.expiresInSeconds,
                            scopes = googleUser.grantedScopes,
                            clientId = googleUser.oauthClientId,
                            email = googleUser.emailId.takeIf(String::isNotBlank),
                        )
                    }
                }
            }
            is LoginResponse.Failure -> {
                transitionTo(AuthLoginState.Failed(userProvider, mode, AuthLoginFailure.ReaktorRejected(response)))
            }
        }

        Logger.i { "Reaktor login response: ${response::class.simpleName}" }
        return response
    }

    abstract suspend fun logout(): Result<Unit>

    suspend fun accountProfile(environment: Environment = activeEnvironment): kotlinx.serialization.json.JsonElement? =
        if (currentLoginState is AuthLoginState.Authenticated) readStoredSession(environment)?.profile else null

    suspend fun resumeSession(environment: Environment = Environment.PROD): Boolean {
        activeEnvironment = environment
        if (sessionHeaders(environment).isEmpty()) { resetLoginState(); return false }
        val context = if (sessionStore != null) {
            readStoredSession(environment)?.context
        } else {
            authStoreOrNull()?.getContext()
        }
        if (context == null) { resetLoginState(); return false }
        transitionTo(AuthLoginState.Authenticated(context))
        return true
    }

    /**
     * Grace-period account deletion. Sends the caller's session access token to
     * `/auth/account/deactivate`, which revokes every session + refresh token and
     * marks the principal + identity SOFT_DELETED (stamping deactivated_at). The
     * hard purge runs later off that timestamp. Local teardown (clearing cached
     * user/session, same as logout) is the caller's responsibility.
     *
     * [appId] is the token audience — session access tokens are minted with the
     * app id as their audience, so it must match here for verification to pass.
     */
    protected open val appleDeletionClientId: String? = null

    protected open suspend fun appleDeletionCode(): String? = null

    suspend fun deactivateAccount(
        appId: String,
        environment: Environment = Environment.PROD,
    ): DeactivateAccountResponse {
        val headers = sessionHeaders(environment)
        if (headers.isEmpty()) {
            return DeactivateAccountResponse(statusCode = StatusCode.UNAUTHORIZED)
        }
        val clientId = appleDeletionClientId
        val code = try {
            val options = if (clientId == null) null else authClient.accountDeletionOptions(
                DeactivateAccountRequest(audience = appId, headers = headers, environment = environment)
            )
            if (options?.statusCode == StatusCode.OK && options.appleLinked) appleDeletionCode() else null
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
        return runCatching {
            authClient.accountDeactivate(
                DeactivateAccountRequest(
                    audience = appId,
                    appleAuthorizationCode = code,
                    appleClientId = clientId,
                    headers = headers,
                    environment = environment,
                )
            )
        }.getOrElse {
            if (it is CancellationException) throw it
            Logger.e { "Account deactivation request failed: count=1" }
            DeactivateAccountResponse(statusCode = StatusCode.INTERNAL_SERVER_ERROR)
        }
    }

    suspend fun logoutEverywhere(appId: String, environment: Environment = activeEnvironment): Boolean {
        val headers = sessionHeaders(environment)
        if (headers.isEmpty()) return false
        return runCatching {
            authClient.sessionLogoutAll(LogoutAllRequest(audience = appId, headers = headers, environment = environment)).statusCode == StatusCode.OK
        }.onFailure { error ->
            if (error is CancellationException) throw error
            Logger.e(error) { "Signing out every session failed" }
        }.getOrDefault(false)
    }

    suspend fun accessToken(): String? = if (sessionStore != null) {
        readStoredSession(activeEnvironment)?.tokens?.accessToken
    } else {
        authStoreOrNull()?.getAccessToken()
    }

    suspend fun refreshToken(): String? = if (sessionStore != null) {
        readStoredSession(activeEnvironment)?.tokens?.refreshToken
    } else {
        authStoreOrNull()?.getRefreshToken()
    }

    suspend fun sessionHeaders(
        environment: Environment = Environment.PROD,
        refreshIfMissing: Boolean = true,
    ): MutableMap<String, String> {
        if (sessionStore != null) {
            val session = readStoredSession(environment)
            val cached = session?.takeIf {
                it.expiresAtEpochMillis > Clock.System.now().toEpochMilliseconds() + REFRESH_SKEW_MILLIS
            }?.tokens
            val tokens = cached ?: if (refreshIfMissing) refreshSession(environment) else null
            return tokens?.let { mutableMapOf(AUTHORIZATION_HEADER to bearerAuthorization(it.accessToken)) }
                ?: mutableMapOf()
        }
        val store = authStoreOrNull()
        val cached = store?.getFreshAccessToken()
        val refreshed = if (cached == null && refreshIfMissing) {
            refreshSession(environment)?.accessToken
        } else {
            null
        }
        val accessToken = cached ?: refreshed
            ?: return mutableMapOf()

        return mutableMapOf(AUTHORIZATION_HEADER to bearerAuthorization(accessToken))
    }

    suspend fun sessionExpiresAt(environment: Environment = Environment.PROD): Long? =
        if (sessionStore != null) readStoredSession(environment)?.expiresAtEpochMillis
        else authStoreOrNull()?.getAccessTokenExpiresAtEpochMillis()

    suspend fun renewAhead(lead: Duration, environment: Environment = Environment.PROD): Boolean {
        val expiresAt = sessionExpiresAt(environment) ?: return false
        if (expiresAt > Clock.System.now().toEpochMilliseconds() + lead.inWholeMilliseconds) return false
        return refreshSession(environment, lead) != null
    }

    suspend fun refreshSession(
        environment: Environment = Environment.PROD,
        lead: Duration = REFRESH_SKEW_MILLIS.milliseconds,
        force: Boolean = false,
    ): TokenSet? = refreshMutex.withLock {
        if (sessionStore != null) {
            return@withLock refreshStoredSessionLocked(environment, lead, force)
        }
        refreshObjectStoreLocked(environment, lead, force)
    }

    private suspend fun refreshStoredSessionLocked(
        environment: Environment,
        lead: Duration,
        force: Boolean,
    ): TokenSet? {
        val current = readStoredSession(environment) ?: return null
        val now = Clock.System.now().toEpochMilliseconds()
        if (!force && current.expiresAtEpochMillis > now + lead.inWholeMilliseconds) return current.tokens
        val token = current.tokens.refreshToken?.takeUnless { it == refusedRefreshToken } ?: return null
        return withContext(NonCancellable) {
            val response = runCatchingCancellable {
                authClient.sessionRefresh(RefreshRequest(token, environment = environment))
            }.getOrElse { error ->
                Logger.e(error) { "Failed to refresh Reaktor auth session" }
                return@withContext null
            }
            if (response.statusCode == StatusCode.UNAUTHORIZED) {
                endRefusedSession(token) { clearStoredSession(environment) }
                return@withContext null
            }
            if (response.statusCode != StatusCode.OK) {
                Logger.w { "Reaktor session refresh unavailable (${response.statusCode})" }
                return@withContext null
            }
            val tokens = response.tokenSet ?: return@withContext null
            val expiresAt = tokens.accessTokenExpiresAtEpochMillis()
            if (tokens.refreshToken.isNullOrBlank() || expiresAt == null) {
                Logger.e { "Refresh did not return a complete rotated session" }
                return@withContext null
            }
            persistRotatedSession(environment, current.copy(tokens = tokens, expiresAtEpochMillis = expiresAt))
            tokens
        }
    }

    private suspend fun refreshObjectStoreLocked(
        environment: Environment,
        lead: Duration,
        force: Boolean,
    ): TokenSet? {
        val store = authStoreOrNull() ?: return null
        val session = store.readSession() ?: return null
        val now = Clock.System.now().toEpochMilliseconds()
        val held = session.accessToken
        val heldUntil = session.expiresAt
        if (!force && held != null && heldUntil != null && heldUntil > now + lead.inWholeMilliseconds) {
            return TokenSet(
                accessToken = held,
                refreshToken = session.refreshToken,
                expiresInSeconds = ((heldUntil - now) / 1000).toInt(),
            )
        }
        val refreshToken = session.refreshToken?.takeUnless { it == refusedRefreshToken } ?: return null
        return withContext(NonCancellable) {
            val response = runCatchingCancellable {
                authClient.sessionRefresh(RefreshRequest(refreshToken = refreshToken, environment = environment))
            }.getOrElse { error ->
                Logger.e(error) { "Failed to refresh Reaktor auth session" }
                return@withContext null
            }
            if (response.statusCode == StatusCode.UNAUTHORIZED) {
                endRefusedSession(refreshToken) { store.clear() }
                return@withContext null
            }
            if (response.statusCode != StatusCode.OK) {
                Logger.w { "Reaktor session refresh unavailable (${response.statusCode})" }
                return@withContext null
            }
            val tokenSet = response.tokenSet ?: return@withContext null
            cache(tokenSet)
            tokenSet
        }
    }

    suspend fun exchangeRefreshToken(refreshToken: String, environment: Environment = activeEnvironment): RefreshResponse =
        authClient.sessionRefresh(RefreshRequest(refreshToken = refreshToken, environment = environment))

    /** Revoke remotely, then clear local credentials even when offline; report an unconfirmed revocation. */
    protected suspend fun logoutSession(environment: Environment = activeEnvironment): Result<Unit> = refreshMutex.withLock {
        val token = runCatchingCancellable {
            if (sessionStore != null) readStoredSession(environment)?.tokens?.refreshToken
            else authStoreOrNull()?.getRefreshToken()
        }.onFailure { error ->
            Logger.w(error) { "Could not read refresh token before logout; clearing local session" }
        }.getOrNull()
        try {
            runCatchingCancellable {
                if (token != null) {
                    val response = authClient.sessionLogout(LogoutRequest(token, environment = environment))
                    check(response.success || response.statusCode == StatusCode.UNAUTHORIZED) {
                        "Server logout was not confirmed"
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    if (sessionStore != null) clearStoredSession(environment) else authStoreOrNull()?.clear()
                } finally {
                    refusedRefreshToken = null
                    _sessionEndedAt.value = 0L
                    resetLoginState()
                }
            }
        }
    }

    protected fun resetLoginState() {
        pendingProviderIdentityToken = null
        pendingProviderOAuthGrant = null
        transitionTo(AuthLoginState.Idle)
    }

    private suspend fun endRefusedSession(token: String, forget: suspend () -> Unit) {
        refusedRefreshToken = token
        try { forget() }
        catch (error: Exception) { Logger.e(error) { "A refused Reaktor session could not be cleared from local storage" } }
        finally {
            resetLoginState()
            _sessionEndedAt.value = Clock.System.now().toEpochMilliseconds()
        }
    }

    private suspend fun readStoredSession(environment: Environment): StoredAuthSession? =
        rotatedSessions[environment] ?: sessionStore?.read(environment)

    private suspend fun clearStoredSession(environment: Environment) {
        rotatedSessions.remove(environment)
        sessionStore?.clear(environment)
    }

    private suspend fun persistRotatedSession(environment: Environment, updated: StoredAuthSession) {
        val store = sessionStore ?: return
        var failure: Throwable? = null
        repeat(2) { attempt ->
            try {
                store.write(environment, updated)
                rotatedSessions.remove(environment)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                failure = error
                if (attempt == 0) delay(50L)
            }
        }
        rotatedSessions[environment] = updated
        Logger.e(failure) { "Failed to persist rotated Reaktor session after retry; keeping rotated session in memory" }
    }

    private suspend fun cache(response: LoginResponse.Success, environment: Environment) {
        if (sessionStore != null) {
            val expiry = requireNotNull(response.tokenSet.accessTokenExpiresAtEpochMillis()) { "Login returned no session expiry" }
            sessionStore.write(environment, StoredAuthSession(response.context.toAuthContext(), response.tokenSet, expiry, response.profile))
            rotatedSessions.remove(environment)
            return
        }
        val db = Feature.Database ?: return
        transitionTo(AuthLoginState.CachingSession(response.context.principalId))
        try {
            val authStore = AuthObjectStore(db)
            authStore.setSession(response.context.toAuthContext(), response.tokenSet.accessToken,
                response.tokenSet.refreshToken, response.tokenSet.accessTokenExpiresAtEpochMillis())
        } catch (e: Exception) {
            Logger.e(e) { "Failed to cache auth tokens to ObjectDatabase" }
            throw e
        }
    }

    private suspend fun cache(tokenSet: TokenSet) {
        val store = authStoreOrNull() ?: return
        runCatchingCancellable {
            store.setTokensPreservingInMemory(
                tokenSet.accessToken,
                tokenSet.refreshToken,
                tokenSet.accessTokenExpiresAtEpochMillis(),
            )
        }.onFailure { error ->
            Logger.e(error) { "Failed to cache refreshed auth tokens to ObjectDatabase" }
        }
    }

    private fun authStoreOrNull(): AuthObjectStore? =
        Feature.Database?.let(::AuthObjectStore)

    private suspend fun AuthObjectStore.getFreshAccessToken(): String? {
        val session = readSession() ?: return null
        val token = session.accessToken ?: return null
        val expiresAt = session.expiresAt ?: return null
        return token.takeIf { expiresAt > Clock.System.now().toEpochMilliseconds() + REFRESH_SKEW_MILLIS }
    }

    private fun TokenSet.accessTokenExpiresAtEpochMillis(): Long? {
        if (expiresInSeconds <= 0) return null
        return Clock.System.now().toEpochMilliseconds() + expiresInSeconds.toLong() * 1_000L
    }

    private fun failLogin(
        provider: UserProvider,
        mode: AuthLoginMode,
        failure: AuthLoginFailure,
        response: LoginResponse.Failure
    ): LoginResponse.Failure {
        transitionTo(AuthLoginState.Failed(provider, mode, failure))
        return response
    }

    private fun transitionTo(state: AuthLoginState) {
        _loginState.value = state
        Logger.i { "Auth login state: ${state.debugName}" }
    }

    private companion object {
        const val REFRESH_SKEW_MILLIS = 60_000L
    }
}

var Feature.Auth by CreateSlot<AuthAdapter<*>>()
