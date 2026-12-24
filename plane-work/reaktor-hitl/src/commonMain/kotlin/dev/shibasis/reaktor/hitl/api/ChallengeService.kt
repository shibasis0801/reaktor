@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.hitl.api

import dev.shibasis.reaktor.db.WatchCursor
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeAudience
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.EphemeralCode
import dev.shibasis.reaktor.hitl.model.OtpChannel
import dev.shibasis.reaktor.hitl.model.TakeoverReason
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

@Serializable
sealed interface Problem {
    @Serializable
    data object Unauthorized : Problem

    @Serializable
    data class Forbidden(val reason: String) : Problem

    @Serializable
    data class NotFound(val id: String) : Problem

    @Serializable
    data class InvalidInput(val field: String) : Problem

    @Serializable
    data class IllegalMove(val current: ChallengePhase, val move: String) : Problem

    @Serializable
    data class Expired(val id: String) : Problem

    @Serializable
    data class RevisionConflict(val id: String, val expectedRevision: Long, val actualRevision: Long) : Problem
}

@Serializable
data class ListChallenges(
    val includeClosed: Boolean = false,
    /** Attention feeds pass false so a deferred challenge stays out of sight until its deferral ends. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val includeDeferred: Boolean = true,
)

@Serializable
data class ChallengeFeed(val challenges: List<Challenge>)

/** The feed is current through [cursor]; a watcher reconnecting within this host's lifetime resumes after it. */
@Serializable
data class ChallengeFeedPage(val cursor: WatchCursor, val feed: ChallengeFeed)

@Serializable
data class OpenChallenge(
    val kind: ChallengeKind,
    val title: String,
    val summary: String = "",
    val assigneeRole: String = "",
    val portalId: String = "",
    val portalUrl: String = "",
    val workflowRunId: String = "",
    val workflowStepKey: String = "",
    val takeoverReason: TakeoverReason? = null,
    val otpChannel: OtpChannel? = null,
    val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val audience: ChallengeAudience = ChallengeAudience(role = assigneeRole),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val source: ChallengeSource? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
) {
    companion object {
        const val DEFAULT_TTL_MILLIS = 300_000L
    }
}

@Serializable
data class ClaimChallenge(
    val id: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expectedRevision: Long = Challenge.UNSPECIFIED_REVISION,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
)

@Serializable
data class ResolveChallenge(
    val id: String,
    val note: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expectedRevision: Long = Challenge.UNSPECIFIED_REVISION,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
)

@Serializable
data class RelayCode(
    val id: String,
    val code: String,
    val note: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expectedRevision: Long = Challenge.UNSPECIFIED_REVISION,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
)

@Serializable
data class ReadCode(val id: String, val consume: Boolean = false)

@Serializable
data class CancelChallenge(
    val id: String,
    val reason: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expectedRevision: Long = Challenge.UNSPECIFIED_REVISION,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
)

@Serializable
data class DeferChallenge(
    val id: String,
    val untilMillis: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expectedRevision: Long = Challenge.UNSPECIFIED_REVISION,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val commandKey: String = "",
)

open class ChallengeService : Service(id = "reaktor.hitl", version = 1) {
    open val list by get<ListChallenges, ChallengeFeed>(
        path = "/challenges",
        effect = Effect.ReadOnly,
        summary = "Lists active or recent human-in-the-loop challenges.",
    )

    open val open by post<OpenChallenge, Challenge>(
        path = "/challenges",
        effect = Effect.ProductionReversibleWrite,
        summary = "Opens a challenge and pushes it to the assigned human operator.",
    )

    open val claim by post<ClaimChallenge, Challenge>(
        path = "/challenges/{id}/claim",
        effect = Effect.ProductionReversibleWrite,
        summary = "Marks a challenge as actively being handled by a human operator.",
    )

    open val resolve by post<ResolveChallenge, Challenge>(
        path = "/challenges/{id}/resolve",
        effect = Effect.ProductionReversibleWrite,
        summary = "Resolves an approval, document, payment, decision, or visible takeover challenge.",
    )

    open val relayCode by post<RelayCode, Challenge>(
        path = "/challenges/{id}/relay-code",
        effect = Effect.ProductionReversibleWrite,
        summary = "Relays a human-approved ephemeral one-time code with strict TTL erasure.",
    )

    open val readCode by post<ReadCode, EphemeralCode>(
        path = "/challenges/{id}/code",
        effect = Effect.ProductionReversibleWrite,
        summary = "Reads an ephemeral code for the authorized requester before expiry.",
    )

    open val decline by post<CancelChallenge, Challenge>(
        path = "/challenges/{id}/decline",
        effect = Effect.ProductionReversibleWrite,
        summary = "Declines an open challenge and wakes any waiting workflow.",
    )

    open val defer by post<DeferChallenge, Challenge>(
        path = "/challenges/{id}/defer",
        effect = Effect.ProductionReversibleWrite,
        summary = "Defers an open challenge, releasing its claim until the deferral ends.",
    )

    open val cancel by post<CancelChallenge, Challenge>(
        path = "/challenges/{id}/cancel",
        effect = Effect.ProductionReversibleWrite,
        summary = "Cancels an open challenge.",
    )
}
