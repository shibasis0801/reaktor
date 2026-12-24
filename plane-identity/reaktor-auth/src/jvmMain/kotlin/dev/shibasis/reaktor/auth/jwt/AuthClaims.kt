package dev.shibasis.reaktor.auth.jwt

import com.nimbusds.jwt.JWTClaimsSet
import dev.shibasis.reaktor.auth.AuthCredentialType
import dev.shibasis.reaktor.auth.kernel.ActorClaim
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDefaults
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.Delegation
import dev.shibasis.reaktor.auth.kernel.MayActConstraint
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.auth.kernel.RoleRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

fun JWTClaimsSet.authScopes(): List<String> =
    stringListClaim("scp").ifEmpty { stringListClaim("scopes") }

fun JWTClaimsSet.authRoles(): List<String> =
    stringListClaim("roles")

fun JWTClaimsSet.authPermissions(): List<String> =
    stringListClaim("permissions").ifEmpty { stringListClaim("perms") }

fun JWTClaimsSet.authPrincipalKind(): PrincipalKind =
    authPrincipalKindStrict() ?: PrincipalKind.USER

fun JWTClaimsSet.authPrincipalKindStrict(): PrincipalKind? {
    val raw = stringClaim("principal_type") ?: return PrincipalKind.USER
    return PrincipalKind.fromWireName(raw)
}

fun JWTClaimsSet.authActorChain(): ActorClaim? =
    runCatching { ActorClaim.fromMap(getClaim("act")) }.getOrNull()

fun JWTClaimsSet.authActorSubject(): String? =
    authActorChain()?.sub

fun JWTClaimsSet.authMayAct(): MayActConstraint? =
    runCatching { MayActConstraint.fromMap(getClaim("may_act")) }.getOrNull()

fun JWTClaimsSet.authAppId(): String? =
    stringClaim("app_id") ?: audience.firstOrNull()

fun JWTClaimsSet.authSessionId(): String? =
    stringClaim("sid")

fun JWTClaimsSet.authClaims(): JsonObject =
    runCatching { Json.parseToJsonElement(toString()).jsonObject }.getOrDefault(JsonObject(emptyMap()))

fun JWTClaimsSet.toAuthContext(): AuthContext {
    val appId = authAppId().orEmpty()
    val principal = PrincipalRef(subject.orEmpty(), authPrincipalKind())
    val actorChain = authActorChain()
    val chainRefs = actorChain?.chain().orEmpty()
    val actor = chainRefs.firstOrNull()
    val capabilities = (authPermissions() + authScopes()).distinct()
    return AuthContext(
        principal = principal,
        identityId = stringClaim("identity_id"),
        appId = appId,
        tenantId = stringClaim("tid"),
        contextId = stringClaim("ctx"),
        sessionId = authSessionId(),
        tokenId = getJWTID(),
        credentialId = stringClaim("pat_id"),
        issuer = issuer ?: AuthDefaults.ISSUER,
        audience = audience.firstOrNull() ?: appId,
        scopes = authScopes().map { PermissionRef(name = it) }.toSet(),
        roles = authRoles().map { RoleRef(name = it) }.toSet(),
        permissions = capabilities.map { PermissionRef(name = it) }.toSet(),
        method = authMethod(),
        actor = actor,
        delegation = actor?.let { Delegation(actor = it, subject = principal, chain = chainRefs) },
        claims = authClaims(),
    )
}

private fun JWTClaimsSet.authMethod(): AuthMethod =
    when (AuthCredentialType.fromWireName(stringClaim("credential_type"))) {
        AuthCredentialType.PERSONAL_ACCESS_TOKEN -> AuthMethod.PERSONAL_ACCESS_TOKEN
        AuthCredentialType.CLIENT_CREDENTIALS -> AuthMethod.SERVICE_CREDENTIAL
        AuthCredentialType.ANONYMOUS -> AuthMethod.ANONYMOUS
        else -> AuthMethod.ACCESS_TOKEN
    }

private fun JWTClaimsSet.stringClaim(name: String): String? =
    runCatching { getStringClaim(name) }.getOrNull()

private fun JWTClaimsSet.stringListClaim(name: String): List<String> =
    runCatching { getStringListClaim(name) }.getOrNull().orEmpty()
