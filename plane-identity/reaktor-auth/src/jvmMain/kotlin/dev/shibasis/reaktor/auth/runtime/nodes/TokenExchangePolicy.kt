package dev.shibasis.reaktor.auth.runtime.nodes

import com.nimbusds.jwt.JWTClaimsSet
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.ServiceAccount
import dev.shibasis.reaktor.auth.api.TokenRequest
import dev.shibasis.reaktor.auth.jwt.authAppId
import dev.shibasis.reaktor.auth.jwt.authPrincipalKindStrict
import dev.shibasis.reaktor.auth.jwt.toAuthContext
import dev.shibasis.reaktor.auth.kernel.ActorClaim
import dev.shibasis.reaktor.auth.kernel.AuthDefaults
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.MayActConstraint
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.kernel.ceiling
import dev.shibasis.reaktor.auth.runtime.clampedAccessTokenTtl
import dev.shibasis.reaktor.auth.runtime.requiredAudience
import dev.shibasis.reaktor.core.network.StatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface TokenExchangeOutcome {
    data class Approved(
        val subject: String,
        val subjectKind: PrincipalKind,
        val actorSubject: String,
        val audience: String,
        val contextId: String?,
        val scopes: List<String>,
        val ceiling: CredentialCeiling?,
        val priorAct: ActorClaim?,
        val expiresAtEpochMillis: Long,
        val ttlSeconds: Int,
    ) : TokenExchangeOutcome

    data class Rejected(
        val statusCode: StatusCode,
        val reason: String,
        val subjectPrincipalId: String? = null,
        val audience: String? = null,
        val data: JsonObject = JsonObject(emptyMap()),
    ) : TokenExchangeOutcome
}

internal object TokenExchangePolicy {
    fun evaluate(
        actor: ServiceAccount,
        actorSubject: String,
        subjectClaims: JWTClaimsSet,
        request: TokenRequest,
        audienceAllowed: (ServiceAccount, String) -> Boolean,
        scopesFor: (ServiceAccount, List<String>) -> List<String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): TokenExchangeOutcome {
        val subject = subjectClaims.subject?.takeIf(String::isNotBlank)
            ?: return TokenExchangeOutcome.Rejected(StatusCode.UNAUTHORIZED, "subject_token_missing_subject")
        val subjectKind = subjectClaims.authPrincipalKindStrict()
            ?: return TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "invalid_subject_kind", subject)
        validateSubjectBinding(actor, subjectClaims, subject, request)?.let { return it }
        val audience = request.audience.requiredAudience()
            ?: return TokenExchangeOutcome.Rejected(StatusCode.BAD_REQUEST, "missing_audience", subject)
        validateAudiences(actor, actorSubject, subjectClaims, subject, audience, audienceAllowed)?.let { return it }
        val chainCheck = validateDelegationChain(subjectClaims, actor, actorSubject, subject, audience)
        if (chainCheck is ChainValidation.Failed) return chainCheck.rejection
        val expiry = computeCappedExpiry(subjectClaims, request, subject, audience, nowMillis)
        if (expiry is ExpiryCheck.Failed) return expiry.rejection
        return buildApproval(
            actor = actor,
            actorSubject = actorSubject,
            subject = subject,
            subjectKind = subjectKind,
            subjectClaims = subjectClaims,
            request = request,
            audience = audience,
            priorAct = (chainCheck as ChainValidation.Valid).prior,
            expiry = expiry as ExpiryCheck.Valid,
            scopesFor = scopesFor,
        )
    }

    private fun validateSubjectBinding(
        actor: ServiceAccount,
        subjectClaims: JWTClaimsSet,
        subject: String,
        request: TokenRequest,
    ): TokenExchangeOutcome.Rejected? {
        if (isAnonymousSubject(subjectClaims)) {
            return TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "anonymous_subject_not_delegatable", subject)
        }
        if (subjectClaims.authAppId() != actor.appId) {
            return TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "subject_app_mismatch", subject)
        }
        val boundContextId = subjectClaims.toAuthContext().contextId
        val requestedContextId = request.contextId ?: boundContextId
        if (boundContextId != null && requestedContextId != boundContextId) {
            return TokenExchangeOutcome.Rejected(
                StatusCode.FORBIDDEN,
                "subject_context_mismatch",
                subject,
                data = contextMismatchData(boundContextId, requestedContextId),
            )
        }
        return null
    }

    private fun validateAudiences(
        actor: ServiceAccount,
        actorSubject: String,
        subjectClaims: JWTClaimsSet,
        subject: String,
        audience: String,
        audienceAllowed: (ServiceAccount, String) -> Boolean,
    ): TokenExchangeOutcome.Rejected? {
        if (!audienceAllowed(actor, audience)) {
            return TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "audience_not_allowed", subject, audience)
        }
        if (!subjectAudienceMatches(subjectClaims, actor, actorSubject, audience)) {
            return TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "subject_audience_mismatch", subject, audience)
        }
        return null
    }

    private fun computeCappedExpiry(
        subjectClaims: JWTClaimsSet,
        request: TokenRequest,
        subject: String,
        audience: String,
        nowMillis: Long,
    ): ExpiryCheck {
        val parentExp = subjectClaims.expirationTime?.time
        if (parentExp == null || parentExp <= nowMillis) {
            return ExpiryCheck.Failed(
                TokenExchangeOutcome.Rejected(StatusCode.UNAUTHORIZED, "subject_token_expired", subject, audience),
            )
        }
        val requestedTtl = request.ttlSeconds.clampedAccessTokenTtl()
        val effectiveExpMillis = minOf(nowMillis + requestedTtl * 1000L, parentExp)
        val effectiveTtlSeconds = ((effectiveExpMillis - nowMillis) / 1000L).toInt().coerceAtLeast(1)
        return ExpiryCheck.Valid(effectiveExpMillis, effectiveTtlSeconds)
    }

    private fun buildApproval(
        actor: ServiceAccount,
        actorSubject: String,
        subject: String,
        subjectKind: PrincipalKind,
        subjectClaims: JWTClaimsSet,
        request: TokenRequest,
        audience: String,
        priorAct: ActorClaim?,
        expiry: ExpiryCheck.Valid,
        scopesFor: (ServiceAccount, List<String>) -> List<String>,
    ): TokenExchangeOutcome.Approved {
        val bound = subjectClaims.toAuthContext()
        val granted = scopesFor(actor, request.scopes)
        val scopes = bound.ceiling?.narrow(granted) ?: granted
        val childCeiling = bound.ceiling?.attenuate(scopes)
        return TokenExchangeOutcome.Approved(
            subject = subject,
            subjectKind = subjectKind,
            actorSubject = actorSubject,
            audience = audience,
            contextId = request.contextId ?: bound.contextId,
            scopes = scopes,
            ceiling = childCeiling,
            priorAct = priorAct,
            expiresAtEpochMillis = expiry.expiresAtEpochMillis,
            ttlSeconds = expiry.ttlSeconds,
        )
    }

    private fun isAnonymousSubject(claims: JWTClaimsSet): Boolean =
        runCatching { claims.getStringClaim("credential_type") }.getOrNull() == AuthCredentialType.ANONYMOUS.wireName

    private fun subjectAudienceMatches(
        subjectClaims: JWTClaimsSet,
        actor: ServiceAccount,
        actorSubject: String,
        targetAudience: String,
    ): Boolean {
        val subjectAudiences = subjectClaims.audience.orEmpty().map(String::trim).filter(String::isNotEmpty)
        if (subjectAudiences.isEmpty()) return false
        val accepted = setOf(
            actor.appId,
            targetAudience,
            AuthDefaults.ISSUER,
            "${AuthDefaults.ISSUER}/token",
            actorSubject,
            actor.clientId,
        )
        return subjectAudiences.any { it in accepted }
    }

    private fun validateDelegationChain(
        subjectClaims: JWTClaimsSet,
        actor: ServiceAccount,
        actorSubject: String,
        subject: String,
        audience: String,
    ): ChainValidation {
        val rawAct = subjectClaims.getClaim("act")
        val prior = if (rawAct == null) {
            null
        } else {
            ActorClaim.fromMap(rawAct) ?: return ChainValidation.Failed(
                TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "invalid_act_chain", subject, audience),
            )
        }
        val nextDepth = (prior?.depth() ?: 0) + 1
        if (nextDepth > ActorClaim.MAX_DELEGATION_DEPTH) {
            return ChainValidation.Failed(
                TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "delegation_depth_exceeded", subject, audience),
            )
        }
        return validateMayAct(subjectClaims, actor, actorSubject, subject, audience, prior, nextDepth)
    }

    private fun validateMayAct(
        subjectClaims: JWTClaimsSet,
        actor: ServiceAccount,
        actorSubject: String,
        subject: String,
        audience: String,
        prior: ActorClaim?,
        nextDepth: Int,
    ): ChainValidation {
        val rawMayAct = subjectClaims.getClaim("may_act") ?: return ChainValidation.Valid(prior)
        val mayAct = MayActConstraint.fromMap(rawMayAct)
            ?: return ChainValidation.Failed(
                TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, "may_act_denied", subject, audience),
            )
        val actorRef = PrincipalRef(actorSubject, PrincipalKind.SERVICE)
        if (mayAct.allows(actorRef, actor.clientId, nextDepth)) return ChainValidation.Valid(prior)
        val maxDepth = mayAct.maxDepth
        val reason = if (maxDepth != null && nextDepth > maxDepth) {
            "delegation_depth_exceeded"
        } else {
            "may_act_denied"
        }
        return ChainValidation.Failed(
            TokenExchangeOutcome.Rejected(StatusCode.FORBIDDEN, reason, subject, audience),
        )
    }

    private fun contextMismatchData(bound: String?, requested: String?): JsonObject = buildJsonObject {
        put("boundContext", bound)
        put("requestedContext", requested)
    }

    private sealed interface ChainValidation {
        data class Valid(val prior: ActorClaim?) : ChainValidation
        data class Failed(val rejection: TokenExchangeOutcome.Rejected) : ChainValidation
    }

    private sealed interface ExpiryCheck {
        data class Valid(val expiresAtEpochMillis: Long, val ttlSeconds: Int) : ExpiryCheck
        data class Failed(val rejection: TokenExchangeOutcome.Rejected) : ExpiryCheck
    }
}
