package dev.shibasis.reaktor.auth.jwt

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.proc.BadJWTException
import com.nimbusds.jwt.proc.ConfigurableJWTProcessor
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.security.MessageDigest
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.UserProvider
import dev.shibasis.reaktor.auth.api.LoginRequest
import dev.shibasis.reaktor.auth.kernel.ActorClaim
import dev.shibasis.reaktor.auth.kernel.AuthDefaults
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.MayActConstraint
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.core.utils.fail
import dev.shibasis.reaktor.db.service.JdbcParallelism
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URL
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class AuthenticatedUser(
    val subject: String,
    val provider: UserProvider,
    val issuer: String,
    val email: String? = null,
    val emailVerified: Boolean = false,
    val scopes: List<String> = emptyList()
) {
    companion object {
        operator fun invoke(jwtClaims: JWTClaimsSet, userProvider: UserProvider) = AuthenticatedUser(
            subject = jwtClaims.subject,
            provider = userProvider,
            issuer = jwtClaims.issuer,
            email = runCatching { jwtClaims.getStringClaim("email") }.getOrNull(),
            emailVerified = runCatching { jwtClaims.getBooleanClaim("email_verified") }.getOrNull() == true,
            scopes = runCatching { jwtClaims.getStringListClaim("scopes") }.getOrNull() ?: emptyList()
        )
    }
}

sealed class UserAuthenticationProvider(open val audiences: List<String>) {
    sealed class External(
        val userProvider: UserProvider,
        val issuer: String,
        val jwksUrl: String,
        override val audiences: List<String>,
        open val appId: String? = null,
        open val acceptedIssuers: Set<String> = setOf(issuer),
    ): UserAuthenticationProvider(audiences)

    data class App(
        override val audiences: List<String>
    ): UserAuthenticationProvider(audiences)


    data class Google(
        override val audiences: List<String>,
        override val appId: String? = null,
    ): External(
        userProvider = UserProvider.GOOGLE,
        issuer = "https://accounts.google.com",
        jwksUrl = "https://www.googleapis.com/oauth2/v3/certs",
        audiences = audiences,
        appId = appId,
        acceptedIssuers = setOf("https://accounts.google.com", "accounts.google.com"),
    )

    data class Apple(
        override val audiences: List<String>,
        override val appId: String? = null,
    ): External(
        userProvider = UserProvider.APPLE,
        issuer = "https://appleid.apple.com",
        jwksUrl = "https://appleid.apple.com/auth/keys",
        audiences = audiences,
        appId = appId,
        acceptedIssuers = setOf("https://appleid.apple.com"),
    )
}


private val providerJwksDispatcher = Dispatchers.IO.limitedParallelism(JdbcParallelism, "reaktor-jwks")

open class JwtVerifier internal constructor(
    val userAuthenticationProviders: List<UserAuthenticationProvider>,
    val signingKeys: SigningKeys,
    private val remoteJwks: (URL) -> JWKSource<SecurityContext>,
) {
    constructor(userAuthenticationProviders: List<UserAuthenticationProvider>, signingKeys: SigningKeys) : this(
        userAuthenticationProviders,
        signingKeys,
        { url -> JWKSourceBuilder.create<SecurityContext>(url).build() },
    )

    private val cachedProcessors = ConcurrentHashMap<UserAuthenticationProvider, ConfigurableJWTProcessor<SecurityContext>>()

    // Reaktor access tokens are stamped `typ=at+jwt` (RFC 9068). Nimbus's DefaultJWTProcessor otherwise
    // allows only `JWT`/absent and rejects EVERY Reaktor token at verification. Accept at+jwt (+ JWT + absent).
    private val reaktorTokenTypeVerifier = DefaultJOSEObjectTypeVerifier<SecurityContext>(
        JOSEObjectType("at+jwt"), JOSEObjectType.JWT, null
    )
    fun getProcessor(userAuthenticationProvider: UserAuthenticationProvider): ConfigurableJWTProcessor<SecurityContext> =
        cachedProcessors.computeIfAbsent(userAuthenticationProvider, ::buildProcessor)

    private fun buildProcessor(userAuthenticationProvider: UserAuthenticationProvider): ConfigurableJWTProcessor<SecurityContext> {
        val jwtProcessor = DefaultJWTProcessor<SecurityContext>()

        when (userAuthenticationProvider) {
            is UserAuthenticationProvider.App -> {
                // Reaktor-issued ES256 access tokens: verify locally against our published JWKS
                // (no shared secret, no DB hit). Pins the algorithm, the issuer, and the audience(s).
                jwtProcessor.jwsKeySelector = JWSVerificationKeySelector(
                    signingKeys.algorithm,
                    ImmutableJWKSet(signingKeys.publicJwkSet())
                )
                jwtProcessor.jwsTypeVerifier = reaktorTokenTypeVerifier
                jwtProcessor.jwtClaimsSetVerifier = DefaultJWTClaimsVerifier(
                    userAuthenticationProvider.audiences.toSet(),
                    JWTClaimsSet.Builder().issuer(AuthDefaults.ISSUER).build(),
                    setOf("sub", "iss", "aud", "exp"),
                    setOf()
                )
            }
            is UserAuthenticationProvider.External -> {
                jwtProcessor.jwsKeySelector = JWSVerificationKeySelector(
                    JWSAlgorithm.RS256,
                    remoteJwks(URI(userAuthenticationProvider.jwksUrl).toURL())
                )
                val exactMatch = if (userAuthenticationProvider.acceptedIssuers.size == 1) {
                    JWTClaimsSet.Builder().issuer(userAuthenticationProvider.acceptedIssuers.single()).build()
                } else {
                    null
                }
                jwtProcessor.jwtClaimsSetVerifier = object : DefaultJWTClaimsVerifier<SecurityContext>(
                    userAuthenticationProvider.audiences.toSet(),
                    exactMatch,
                    setOf("sub", "email", "iss", "aud", "exp"),
                    setOf()
                ) {
                    override fun verify(claimsSet: JWTClaimsSet, context: SecurityContext?) {
                        super.verify(claimsSet, context)
                        if (claimsSet.issuer !in userAuthenticationProvider.acceptedIssuers) {
                            throw BadJWTException("Unexpected JWT issuer")
                        }
                    }
                }
            }
        }

        return jwtProcessor
    }


    open suspend operator fun invoke(loginRequest: LoginRequest): Result<AuthenticatedUser> {
        val userProvider = loginRequest.provider
        val externalProviders = userAuthenticationProviders.asSequence()
            .filterIsInstance<UserAuthenticationProvider.External>()
            .filter { it.userProvider == userProvider }
            .toList()
        val userAuthenticationProvider = externalProviders.firstOrNull { it.appId == loginRequest.appId }
            ?: externalProviders.firstOrNull { it.appId == null }
            ?: return fail("Misconfiguration, need provider for $userProvider")

        return try {
            val claims = verifyProviderToken(loginRequest.idToken, userAuthenticationProvider)
            val expectedNonce = loginRequest.nonce
            if (expectedNonce != null) {
                val tokenNonce = runCatching { claims.getStringClaim("nonce") }.getOrNull()
                val matches = expectedNonce.isNotBlank() &&
                    tokenNonce != null &&
                    MessageDigest.isEqual(
                        tokenNonce.toByteArray(Charsets.UTF_8),
                        expectedNonce.toByteArray(Charsets.UTF_8),
                    )
                if (!matches) return fail("Unable to verify external identity token")
            }
            Result.success(AuthenticatedUser(claims, userProvider))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fail("Unable to verify external identity token")
        }
    }

    suspend fun verifyProviderToken(token: String, provider: UserAuthenticationProvider.External): JWTClaimsSet =
        withContext(providerJwksDispatcher) { getProcessor(provider).process(token, null) }

    /**
     * Verify a Reaktor-issued ES256 access token locally against the published JWKS.
     * Used by the server security filter (and mirrored by the edge WorkerJwtVerifier).
     */
    fun verifyReaktorToken(token: String, audiences: List<String>): Result<JWTClaimsSet> {
        val validAudiences = audiences.map(String::trim).filter(String::isNotEmpty)
        if (validAudiences.isEmpty()) return fail("Token verification requires at least one audience")
        val processor = getProcessor(UserAuthenticationProvider.App(validAudiences))
        return runCatching { processor.process(token, null) }
    }

    // Signature + issuer + expiry only (NO audience pinning). The security filter uses this to
    // AUTHENTICATE; audience/scope/resource AUTHORIZATION happens per-route via LocalAuthorizer.
    private val reaktorSignatureProcessor: ConfigurableJWTProcessor<SecurityContext> by lazy {
        DefaultJWTProcessor<SecurityContext>().apply {
            jwsKeySelector = JWSVerificationKeySelector(
                signingKeys.algorithm,
                ImmutableJWKSet(signingKeys.publicJwkSet())
            )
            jwsTypeVerifier = reaktorTokenTypeVerifier
            jwtClaimsSetVerifier = DefaultJWTClaimsVerifier(
                null,
                JWTClaimsSet.Builder().issuer(AuthDefaults.ISSUER).build(),
                setOf("sub", "iss", "exp"),
                emptySet()
            )
        }
    }

    fun verifyReaktorSignature(token: String): Result<JWTClaimsSet> =
        runCatching { reaktorSignatureProcessor.process(token, null) }
}

class JwtMinter(
    private val signingKeys: SigningKeys
) {
    private fun mintReaktorToken(
        subject: String,
        audience: String,
        scopes: List<String>,
        roles: List<String> = emptyList(),
        permissions: List<String> = emptyList(),
        ttlSeconds: Int = AuthDefaults.ACCESS_TOKEN_TTL_SECONDS,
        expirationMs: Long = ttlSeconds * 1000L,
        expiresAtEpochMillis: Long? = null,
        principalKind: PrincipalKind,
        credentialType: String,
        configure: JWTClaimsSet.Builder.() -> Unit = {},
    ): String {
        val now = Date()
        val builder = JWTClaimsSet.Builder()
            .subject(subject)
            .issuer(AuthDefaults.ISSUER)
            .audience(audience)
            .jwtID(UUID.randomUUID().toString())
            .claim("scopes", scopes)
            .claim("scp", scopes)
            .claim("roles", roles)
            .claim("permissions", permissions)
            .claim("principal_type", principalKind.name.lowercase())
            .claim("credential_type", credentialType)
            .issueTime(now)
            .expirationTime(Date(expiresAtEpochMillis ?: (now.time + expirationMs)))

        builder.configure()
        return sign(builder.build())
    }

    private val CredentialCeiling.claim: Map<String, Any>
        get() = mapOf("version" to version, "scopes" to scopes.sorted())

    private fun sign(claimsSet: JWTClaimsSet): String {
        val header = JWSHeader.Builder(signingKeys.algorithm)
            .keyID(signingKeys.kid)
            .type(JOSEObjectType("at+jwt"))
            .build()
        return SignedJWT(header, claimsSet).apply { sign(signingKeys.signer) }.serialize()
    }

    fun mintAccessToken(
        principalId: String,
        appId: String,
        scopes: List<String>,
        roles: List<String> = emptyList(),
        permissions: List<String> = emptyList(),
        sessionId: String? = null,
        identityId: String? = null,
        tenantId: String? = null,
        contextId: String? = null,
        principalKind: PrincipalKind = PrincipalKind.USER,
        credentialType: String = AuthCredentialType.ACCESS_TOKEN.wireName,
        audience: String = appId,
        ttlSeconds: Int = AuthDefaults.ACCESS_TOKEN_TTL_SECONDS,
        expirationMs: Long = ttlSeconds * 1000L,
        expiresAtEpochMillis: Long? = null,
        mayAct: MayActConstraint? = null,
        ceiling: CredentialCeiling? = null,
    ): String = mintReaktorToken(
        subject = principalId,
        audience = audience,
        scopes = scopes,
        roles = roles,
        permissions = permissions,
        ttlSeconds = ttlSeconds,
        expirationMs = expirationMs,
        expiresAtEpochMillis = expiresAtEpochMillis,
        principalKind = principalKind,
        credentialType = credentialType,
    ) {
        if (audience != appId) claim("app_id", appId)
        if (sessionId != null) claim("sid", sessionId)
        if (identityId != null) claim("identity_id", identityId)
        if (tenantId != null) claim("tid", tenantId)
        if (contextId != null) claim("ctx", contextId)
        if (mayAct != null) claim("may_act", mayAct.toClaimMap())
        if (ceiling != null) claim(CredentialCeiling.Claim, ceiling.claim)
    }

    /**
     * Mint a service (machine) access token for the `client_credentials` grant (RFC 6749 §4.4).
     * Same ES256 + `kid` + JWKS path as user tokens, so the security filter and edge WorkerJwtVerifier
     * verify it identically. `principal_type=service` lets authorization distinguish machine callers.
     */
    fun mintServiceToken(
        subject: String,
        audience: String,
        scopes: List<String>,
        appId: String? = null,
        ttlSeconds: Int = AuthDefaults.ACCESS_TOKEN_TTL_SECONDS
    ): String = mintReaktorToken(
        subject = subject,
        audience = audience,
        scopes = scopes,
        ttlSeconds = ttlSeconds,
        principalKind = PrincipalKind.SERVICE,
        credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
    ) {
        if (appId != null && appId != audience) claim("app_id", appId)
    }

    fun mintPatAccessToken(
        patId: String,
        subject: String,
        name: String,
        audience: String,
        scopes: List<String>,
        appId: String? = null,
        contextId: String? = null,
        principalKind: PrincipalKind,
        ttlSeconds: Int,
        ceiling: CredentialCeiling? = null,
    ): String = mintReaktorToken(
        subject = subject,
        audience = audience,
        scopes = scopes,
        ttlSeconds = ttlSeconds,
        principalKind = principalKind,
        credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
    ) {
        claim("pat_id", patId)
        claim("name", name)
        if (appId != null && appId != audience) claim("app_id", appId)
        if (contextId != null) claim("ctx", contextId)
        if (ceiling != null) claim(CredentialCeiling.Claim, ceiling.claim)
    }

    /**
     * Mint a delegated token for the RFC 8693 token-exchange grant: the effective principal is [subject]
     * (the user), and the calling service is recorded in the nested **`act`** claim (auditable actor chain).
     * Authorization can gate delegated calls via `AuthRequirement.allowDelegation`.
     */
    fun mintDelegatedToken(
        subject: String,
        actorSubject: String,
        audience: String,
        scopes: List<String>,
        ttlSeconds: Int = AuthDefaults.ACCESS_TOKEN_TTL_SECONDS,
        appId: String? = null,
        contextId: String? = null,
        ceiling: CredentialCeiling? = null,
        subjectKind: PrincipalKind = PrincipalKind.USER,
        actorKind: PrincipalKind = PrincipalKind.SERVICE,
        priorAct: ActorClaim? = null,
        expiresAtEpochMillis: Long? = null,
        mayAct: MayActConstraint? = null,
    ): String {
        val actChain = ActorClaim(sub = actorSubject, principalKind = actorKind, act = priorAct)
        require(actChain.depth() <= ActorClaim.MAX_DELEGATION_DEPTH) {
            "Delegation chain depth ${actChain.depth()} exceeds maximum ${ActorClaim.MAX_DELEGATION_DEPTH}"
        }
        return mintReaktorToken(
            subject = subject,
            audience = audience,
            scopes = scopes,
            ttlSeconds = ttlSeconds,
            expiresAtEpochMillis = expiresAtEpochMillis,
            principalKind = subjectKind,
            credentialType = AuthCredentialType.DELEGATION.wireName,
        ) {
            claim("act", actChain.toClaimMap())
            if (appId != null) claim("app_id", appId)
            if (contextId != null) claim("ctx", contextId)
            if (ceiling != null) claim(CredentialCeiling.Claim, ceiling.claim)
            if (mayAct != null) claim("may_act", mayAct.toClaimMap())
        }
    }
}
