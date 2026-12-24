package dev.shibasis.reaktor.auth.runtime.nodes

import dev.shibasis.reaktor.auth.api.AuthService
import dev.shibasis.reaktor.auth.api.TokenRequest
import dev.shibasis.reaktor.auth.api.TokenResponse
import dev.shibasis.reaktor.auth.AuthAuditEventType
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.AuthGrantType
import dev.shibasis.reaktor.auth.fga.AccessDecision
import dev.shibasis.reaktor.auth.graph.CodeAccess
import dev.shibasis.reaktor.auth.jwt.JwtMinter
import dev.shibasis.reaktor.auth.jwt.JwtVerifier
import dev.shibasis.reaktor.auth.jwt.authSessionId
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.runtime.AUTH_RUNTIME_CONFIG_DEPENDENCY
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeConfig
import dev.shibasis.reaktor.auth.runtime.AuthTokenGrants
import dev.shibasis.reaktor.auth.runtime.TOKEN_EXCHANGE_GRANT
import dev.shibasis.reaktor.auth.runtime.audienceAllowed
import dev.shibasis.reaktor.auth.runtime.audited
import dev.shibasis.reaktor.auth.runtime.bearerOrRawToken
import dev.shibasis.reaktor.auth.runtime.clampedAccessTokenTtl
import dev.shibasis.reaktor.auth.runtime.requiredAudience
import dev.shibasis.reaktor.auth.runtime.ports.AuthAuditSink
import dev.shibasis.reaktor.auth.runtime.ports.AuthPersonalTokens
import dev.shibasis.reaktor.auth.runtime.ports.AuthServiceAccounts
import dev.shibasis.reaktor.auth.runtime.scopeList
import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.di.dependency
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.provides
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AuthTokenGrantNode(
    graph: Graph,
) : BasicNode(graph), AuthTokenGrants {
    private val config by dependency<AuthRuntimeConfig>(AUTH_RUNTIME_CONFIG_DEPENDENCY)
    val personalTokensPort by consumes<AuthPersonalTokens>()
    val serviceAccountsPort by consumes<AuthServiceAccounts>()
    val jwtMinterPort by consumes<JwtMinter>()
    val jwtVerifierPort by consumes<JwtVerifier>()
    val auditPort by consumes<AuthAuditSink>()
    val tokenGrantsPort by provides<AuthTokenGrants>(this)

    override suspend fun issue(request: TokenRequest): TokenResponse =
        when (request.grantType) {
            AuthGrantType.CLIENT_CREDENTIALS.wireName -> clientCredentials(request)
            TOKEN_EXCHANGE_GRANT -> tokenExchange(request)
            AuthGrantType.PAT.wireName, AuthGrantType.PERSONAL_ACCESS_TOKEN.wireName -> patAccessToken(request)
            else -> {
                auditPort.suspended {
                    auditFailure(
                        request = request,
                        grantType = request.grantType,
                        reason = "unsupported_grant",
                        audience = request.audience,
                    )
                }
                TokenResponse("", statusCode = StatusCode.BAD_REQUEST)
            }
        }

    private suspend fun clientCredentials(request: TokenRequest): TokenResponse {
        val audience = request.audience.requiredAudience()
        if (audience == null) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                    grantType = AuthGrantType.CLIENT_CREDENTIALS.wireName,
                    reason = "missing_audience",
                    scopes = request.scopes,
                )
            }
            return TokenResponse("", statusCode = StatusCode.BAD_REQUEST)
        }
        val ttlSeconds = request.ttlSeconds.clampedAccessTokenTtl()
        if (request.clientId.isNullOrBlank() && request.clientAssertion.isNullOrBlank()) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                    grantType = AuthGrantType.CLIENT_CREDENTIALS.wireName,
                    reason = "missing_client_authentication",
                    audience = audience,
                    scopes = request.scopes,
                )
            }
            return TokenResponse("", statusCode = StatusCode.BAD_REQUEST)
        }
        val result = serviceAccountsPort.suspended {
            issueClientCredentialsToken(
                clientId = request.clientId,
                clientSecret = request.clientSecret,
                clientAssertion = request.clientAssertion,
                clientAssertionType = request.clientAssertionType,
                audience = audience,
                requestedScopes = request.scopes,
                ttlSeconds = ttlSeconds,
                environment = request.environment,
            )
        }
        if (result == null) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                    grantType = AuthGrantType.CLIENT_CREDENTIALS.wireName,
                    reason = "invalid_client_credentials",
                    audience = audience,
                    scopes = request.scopes,
                )
            }
            return TokenResponse("", statusCode = StatusCode.UNAUTHORIZED)
        }

        val decision = admitted(request, PrincipalRef(result.principalId, PrincipalKind.SERVICE), result.scopes)
        if (decision?.blocks == true) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    subjectPrincipalId = result.principalId,
                    appId = result.appId,
                    credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                    grantType = AuthGrantType.CLIENT_CREDENTIALS.wireName,
                    tokenId = result.serviceAccountId,
                    reason = AccessRefused,
                    audience = result.audience,
                    scopes = result.scopes,
                    data = decision.audited,
                )
            }
            return TokenResponse("", statusCode = StatusCode.FORBIDDEN)
        }

        auditPort.suspended {
            auditSuccess(
                request = request,
                eventType = AuthAuditEventType.TOKEN_MINT,
                subjectPrincipalId = result.principalId,
                appId = result.appId,
                credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                grantType = AuthGrantType.CLIENT_CREDENTIALS.wireName,
                tokenId = result.serviceAccountId,
                audience = result.audience,
                scopes = result.scopes,
                data = decision.audited,
            )
        }

        return TokenResponse(
            accessToken = result.accessToken,
            expiresInSeconds = result.expiresInSeconds,
            scopes = result.scopes,
        )
    }

    private suspend fun tokenExchange(request: TokenRequest): TokenResponse {
        val actor = serviceAccountsPort.suspended {
            authenticateClient(
                clientId = request.clientId,
                clientSecret = request.clientSecret,
                clientAssertion = request.clientAssertion,
                clientAssertionType = request.clientAssertionType,
                environment = request.environment,
            )
        } ?: return rejectExchange(request, null, null, null, null, StatusCode.UNAUTHORIZED, "invalid_actor_credentials")

        val actorSubject = serviceAccountsPort { subjectOf(actor) }
        val subjectToken = request.subjectToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: return rejectExchange(request, actorSubject, null, actor.appId, null, StatusCode.BAD_REQUEST, "missing_subject_token")
        val subjectClaims = jwtVerifierPort { verifyReaktorSignature(subjectToken) }.getOrNull()
            ?: return rejectExchange(request, actorSubject, null, actor.appId, null, StatusCode.UNAUTHORIZED, "invalid_subject_token")

        val outcome = TokenExchangePolicy.evaluate(
            actor = actor,
            actorSubject = actorSubject,
            subjectClaims = subjectClaims,
            request = request,
            audienceAllowed = { account, aud -> serviceAccountsPort { audienceAllowed(account, aud) } },
            scopesFor = { account, req -> serviceAccountsPort { scopesFor(account, req) } },
        )
        return when (outcome) {
            is TokenExchangeOutcome.Rejected -> rejectExchange(
                request = request,
                actorSubject = actorSubject,
                subject = outcome.subjectPrincipalId,
                appId = actor.appId,
                sessionId = subjectClaims.authSessionId(),
                statusCode = outcome.statusCode,
                reason = outcome.reason,
                audience = outcome.audience ?: request.audience,
                data = outcome.data,
            )
            is TokenExchangeOutcome.Approved -> issueDelegatedToken(request, actor.appId, subjectClaims.authSessionId(), outcome)
        }
    }

    private suspend fun issueDelegatedToken(
        request: TokenRequest,
        appId: String,
        sessionId: String?,
        approved: TokenExchangeOutcome.Approved,
    ): TokenResponse {
        val decision = admitted(request, PrincipalRef(approved.actorSubject, PrincipalKind.SERVICE), approved.scopes)
        if (decision?.blocks == true) {
            return rejectExchange(
                request = request,
                actorSubject = approved.actorSubject,
                subject = approved.subject,
                appId = appId,
                sessionId = sessionId,
                statusCode = StatusCode.FORBIDDEN,
                reason = AccessRefused,
                audience = approved.audience,
                scopes = approved.scopes,
                data = decision.audited as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
        val token = jwtMinterPort {
            mintDelegatedToken(
                subject = approved.subject,
                actorSubject = approved.actorSubject,
                audience = approved.audience,
                scopes = approved.scopes,
                ttlSeconds = approved.ttlSeconds,
                appId = appId,
                contextId = approved.contextId,
                ceiling = approved.ceiling,
                subjectKind = approved.subjectKind,
                priorAct = approved.priorAct,
                expiresAtEpochMillis = approved.expiresAtEpochMillis,
            )
        }
        auditPort.suspended {
            auditSuccess(
                request = request,
                eventType = AuthAuditEventType.TOKEN_EXCHANGE,
                actorPrincipalId = approved.actorSubject,
                subjectPrincipalId = approved.subject,
                appId = appId,
                sessionId = sessionId,
                credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                grantType = TOKEN_EXCHANGE_GRANT,
                audience = approved.audience,
                scopes = approved.scopes,
                data = decision.audited,
            )
        }
        return TokenResponse(
            accessToken = token,
            expiresInSeconds = approved.ttlSeconds,
            scopes = approved.scopes,
            audience = approved.audience,
            contextId = approved.contextId,
        )
    }

    private suspend fun rejectExchange(
        request: TokenRequest,
        actorSubject: String?,
        subject: String?,
        appId: String?,
        sessionId: String?,
        statusCode: StatusCode,
        reason: String,
        audience: String = request.audience,
        scopes: List<String> = request.scopes,
        data: JsonObject = JsonObject(emptyMap()),
    ): TokenResponse {
        auditPort.suspended {
            auditFailure(
                request = request,
                actorPrincipalId = actorSubject,
                subjectPrincipalId = subject,
                appId = appId,
                sessionId = sessionId,
                credentialType = AuthCredentialType.CLIENT_CREDENTIALS.wireName,
                grantType = TOKEN_EXCHANGE_GRANT,
                reason = reason,
                audience = audience,
                scopes = scopes,
                data = data,
            )
        }
        return TokenResponse("", statusCode = statusCode)
    }

    private suspend fun patAccessToken(request: TokenRequest): TokenResponse {
        val rawToken = request.bearerOrRawToken()
        if (rawToken == null) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    reason = "missing_pat",
                    audience = request.audience,
                )
            }
            return TokenResponse("", statusCode = StatusCode.UNAUTHORIZED)
        }

        val pat = personalTokensPort.suspended { verifyPersonalAccessToken(rawToken) }
        if (pat == null) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    reason = "invalid_pat",
                    audience = request.audience,
                )
            }
            return TokenResponse("", statusCode = StatusCode.UNAUTHORIZED)
        }

        val audience = request.audience.requiredAudience()
        if (audience == null) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    subjectPrincipalId = pat.principalId,
                    appId = pat.appId,
                    contextId = pat.contextId,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    tokenId = pat.id,
                    reason = "missing_audience",
                    scopes = pat.scopeList(),
                )
            }
            return TokenResponse("", statusCode = StatusCode.BAD_REQUEST)
        }
        if (!pat.audienceAllowed(audience)) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    subjectPrincipalId = pat.principalId,
                    appId = pat.appId,
                    contextId = pat.contextId,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    tokenId = pat.id,
                    reason = "audience_not_allowed",
                    audience = audience,
                    scopes = pat.scopeList(),
                )
            }
            return TokenResponse("", statusCode = StatusCode.FORBIDDEN)
        }

        if (pat.contextId != null && request.contextId != null && request.contextId != pat.contextId) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    subjectPrincipalId = pat.principalId,
                    appId = pat.appId,
                    contextId = pat.contextId,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    tokenId = pat.id,
                    reason = "context_not_allowed",
                    audience = audience,
                    scopes = pat.scopeList(),
                    data = contexts(pat.contextId, request.contextId),
                )
            }
            return TokenResponse("", statusCode = StatusCode.FORBIDDEN)
        }

        val decision = admitted(request, pat.principalId?.let { PrincipalRef(it, PrincipalKind.USER) }, pat.scopeList())
        if (decision?.blocks == true) {
            auditPort.suspended {
                auditFailure(
                    request = request,
                    subjectPrincipalId = pat.principalId,
                    appId = pat.appId,
                    contextId = pat.contextId,
                    credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                    grantType = AuthGrantType.PAT.wireName,
                    tokenId = pat.id,
                    reason = AccessRefused,
                    audience = audience,
                    scopes = pat.scopeList(),
                    data = decision.audited,
                )
            }
            return TokenResponse("", statusCode = StatusCode.FORBIDDEN)
        }

        val ttlSeconds = request.ttlSeconds.clampedAccessTokenTtl()
        val token = personalTokensPort { createAccessToken(pat = pat, audience = audience, ttlSeconds = ttlSeconds) }
        auditPort.suspended {
            auditSuccess(
                request = request,
                eventType = AuthAuditEventType.TOKEN_EXCHANGE,
                subjectPrincipalId = pat.principalId,
                appId = pat.appId,
                contextId = pat.contextId,
                credentialType = AuthCredentialType.PERSONAL_ACCESS_TOKEN.wireName,
                grantType = AuthGrantType.PAT.wireName,
                tokenId = pat.id,
                audience = audience,
                scopes = pat.scopeList(),
                data = decision.audited,
            )
        }
        return TokenResponse(
            accessToken = token,
            expiresInSeconds = ttlSeconds,
            tokenId = pat.id,
            scopes = pat.scopeList(),
            audience = audience,
            contextId = pat.contextId,
        )
    }

    private fun contexts(bound: String?, requested: String?): JsonObject = buildJsonObject {
        put("boundContext", bound)
        put("requestedContext", requested)
    }

    private fun admitted(request: TokenRequest, principal: PrincipalRef?, scopes: List<String>): AccessDecision? {
        val access = config.access ?: return null
        val subject = CodeAccess.subject(principal ?: return null)
        return access.invoking(request, subject, CodeAccess.contextual(subject, permissions = scopes), AuthService::token.name)
    }

    private companion object {
        const val AccessRefused = "access_model_refused"
    }
}
