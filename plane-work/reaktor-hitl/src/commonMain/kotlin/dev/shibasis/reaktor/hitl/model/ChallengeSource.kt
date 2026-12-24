package dev.shibasis.reaktor.hitl.model

import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import kotlinx.serialization.Serializable

@Serializable
data class ChallengeAudience(
    val role: String = "",
    val principals: Set<PrincipalRef> = emptySet(),
) {
    fun matches(principal: PrincipalRef, actorRole: String): Boolean =
        (role.isBlank() || role == actorRole) && (principals.isEmpty() || principal in principals)
}

/** A producer must supersede open challenges when the reviewed binding changes. */
@Serializable
data class ChallengeSource(val producer: String, val sourceId: String, val bindingDigest: String) {
    init {
        require(producer.isNotBlank() && sourceId.isNotBlank() && bindingDigest.isNotBlank())
    }

    fun supersedes(previous: ChallengeSource): Boolean =
        producer == previous.producer && sourceId == previous.sourceId && bindingDigest != previous.bindingDigest
}
