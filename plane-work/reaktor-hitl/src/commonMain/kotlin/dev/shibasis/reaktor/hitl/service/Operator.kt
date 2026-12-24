package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.hitl.model.Challenge

data class Operator(
    val id: String,
    val name: String,
    val role: String,
    val canResolve: Boolean = true,
    val principal: PrincipalRef = PrincipalRef(id, PrincipalKind.USER),
) {
    constructor(principal: PrincipalRef, name: String, role: String, canResolve: Boolean = true) : this(
        principal.id, name, role, canResolve, principal,
    )

    internal val isHuman: Boolean
        get() = principal.kind == PrincipalKind.USER && principal.id == id && id.isNotBlank()

    internal fun matchesAudience(challenge: Challenge): Boolean =
        challenge.audience.matches(principal, role) &&
            (challenge.assigneeRole.isBlank() || challenge.assigneeRole == role)

    internal fun canReview(challenge: Challenge): Boolean = isHuman && canResolve && matchesAudience(challenge)
}
