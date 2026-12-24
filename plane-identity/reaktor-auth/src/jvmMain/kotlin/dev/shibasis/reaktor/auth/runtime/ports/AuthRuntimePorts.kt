package dev.shibasis.reaktor.auth.runtime.ports

import dev.shibasis.reaktor.auth.Session
import dev.shibasis.reaktor.auth.api.DeviceCredentialRequest
import dev.shibasis.reaktor.auth.api.DeviceCredentialResponse
import dev.shibasis.reaktor.auth.App
import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.AuthAuditOutcome
import dev.shibasis.reaktor.auth.AuthPrincipal
import dev.shibasis.reaktor.auth.AuthProviderAccount
import dev.shibasis.reaktor.auth.PersonalAccessToken
import dev.shibasis.reaktor.auth.ServiceAccount
import dev.shibasis.reaktor.auth.api.LoginRequest
import dev.shibasis.reaktor.auth.db.ResolvedAnonymousPrincipal
import dev.shibasis.reaktor.auth.db.ResolvedAuthPrincipal
import dev.shibasis.reaktor.auth.kernel.AuthProviderKind
import dev.shibasis.reaktor.auth.runtime.DEFAULT_TOKEN_AUDIENCE
import dev.shibasis.reaktor.auth.services.NewSession
import dev.shibasis.reaktor.service.Environment
import dev.shibasis.reaktor.auth.services.RotatedSession
import dev.shibasis.reaktor.auth.services.RefreshDecision
import dev.shibasis.reaktor.auth.services.RefreshRotation
import dev.shibasis.reaktor.auth.services.ServiceTokenResult
import dev.shibasis.reaktor.service.Request
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.UUID

interface AuthAppCatalog {
    suspend fun findById(request: Request, id: UUID): Result<App?>
    suspend fun findByName(request: Request, name: String): Result<App?>
    suspend fun all(request: Request): Result<List<App>>
}

interface AuthPrincipalDirectory {
    suspend fun resolveAnonymousLogin(
        request: Request,
        app: App,
        profile: JsonElement,
        tenantId: String? = null,
        contextId: String? = null,
    ): Result<ResolvedAnonymousPrincipal>

    suspend fun resolveExternalLogin(
        request: Request,
        app: App,
        provider: AuthProviderKind,
        issuer: String,
        subject: String,
        email: String?,
        emailVerified: Boolean,
        profile: JsonElement,
        tenantId: String? = null,
        contextId: String? = null,
    ): Result<ResolvedAuthPrincipal>

    suspend fun getPrincipalPermissions(request: Request, principalId: UUID, appId: UUID, tenantId: String? = null, contextId: String? = null): Result<List<String>>
    suspend fun getPrincipalRoles(request: Request, principalId: UUID, appId: UUID, tenantId: String? = null, contextId: String? = null): Result<List<String>>
    suspend fun getPrincipal(request: Request, principalId: UUID): Result<AuthPrincipal?>
    suspend fun providerAccounts(request: Request, principalId: UUID): Result<List<AuthProviderAccount>>
    suspend fun softDeleteAccount(request: Request, principalId: UUID): Result<Boolean>
}

interface AuthExternalIdentityVerifier {
    suspend fun verify(request: LoginRequest): Result<dev.shibasis.reaktor.auth.jwt.AuthenticatedUser>
}

interface AuthPersonalTokens {
    suspend fun createPersonalAccessToken(
        principalId: String?,
        name: String,
        scopes: List<String>,
        contextId: String? = null,
        appId: String? = null,
        allowedAudiences: List<String> = listOf(DEFAULT_TOKEN_AUDIENCE),
        expiresInDays: Int? = null,
    ): Pair<PersonalAccessToken, String>

    suspend fun verifyPersonalAccessToken(rawToken: String): PersonalAccessToken?
    fun createAccessToken(pat: PersonalAccessToken, audience: String, ttlSeconds: Int): String
    suspend fun revokePersonalAccessToken(tokenId: String): Boolean
}

interface AuthDevices {
    suspend fun issue(request: DeviceCredentialRequest): DeviceCredentialResponse
}

interface AuthSessionLifecycle {
    suspend fun activeSession(sessionId: String, environment: Environment = Environment.PROD): Session?
    // `environment` selects the tier's database — sessions live alongside their principal.
    suspend fun createSession(
        principalId: String,
        appId: String,
        tenantId: String? = null,
        contextId: String? = null,
        environment: Environment = Environment.PROD,
    ): NewSession

    suspend fun rotate(rawRefresh: String, environment: Environment = Environment.PROD): RotatedSession?
    suspend fun rotateWithDecision(rawRefresh: String, environment: Environment = Environment.PROD): RefreshRotation =
        rotate(rawRefresh, environment)?.let { RefreshRotation.Success(it) } ?: RefreshRotation.Refused(RefreshDecision.Unknown)
    suspend fun revokeAllForPrincipal(principalId: String, environment: Environment = Environment.PROD): Int
    suspend fun revokeByRefreshToken(rawRefresh: String, environment: Environment = Environment.PROD): Boolean
}

interface AuthServiceAccounts {
    fun audienceAllowed(serviceAccount: ServiceAccount, audience: String): Boolean
    fun scopesFor(serviceAccount: ServiceAccount, requested: List<String>): List<String>
    fun subjectOf(serviceAccount: ServiceAccount): String
    suspend fun authenticateClient(
        clientId: String?,
        clientSecret: String?,
        clientAssertion: String?,
        clientAssertionType: String?,
        environment: Environment = Environment.PROD,
    ): ServiceAccount?

    suspend fun issueClientCredentialsToken(
        clientId: String?,
        clientSecret: String?,
        clientAssertion: String?,
        clientAssertionType: String?,
        audience: String,
        requestedScopes: List<String>,
        ttlSeconds: Int,
        environment: Environment = Environment.PROD,
    ): ServiceTokenResult?
}

data class AuthAuditEventDraft(
    val eventType: AuthAuditEventType,
    val outcome: AuthAuditOutcome,
    val actorPrincipalId: String? = null,
    val subjectPrincipalId: String? = null,
    val appId: String? = null,
    val tenantId: String? = null,
    val contextId: String? = null,
    val sessionId: String? = null,
    val credentialType: String? = null,
    val grantType: String? = null,
    val tokenId: String? = null,
    val audience: String? = null,
    val scopes: JsonElement = JsonArray(emptyList()),
    val reason: String? = null,
    val data: JsonElement = JsonObject(emptyMap()),
)

interface AuthAuditSink {
    suspend fun record(request: Request, event: AuthAuditEventDraft): Result<Unit>
}
