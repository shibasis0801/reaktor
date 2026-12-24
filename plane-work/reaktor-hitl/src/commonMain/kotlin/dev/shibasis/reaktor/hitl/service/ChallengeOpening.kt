package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.OtpChannel
import dev.shibasis.reaktor.hitl.producer.ChallengeProducers
import dev.shibasis.reaktor.service.contract.reject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal fun openedChallenge(
    operator: Operator,
    request: OpenChallenge,
    now: Long,
    producers: ChallengeProducers = ChallengeProducers.Standard,
    key: String = "",
): Challenge {
    val title = request.title.trim()
    if (title.isEmpty()) reject<Problem>(Problem.InvalidInput("title"), 400, "Challenge title is required.")
    val policy = producers[request.source?.producer]
    if (policy != null && policy.kind != request.kind) {
        reject<Problem>(Problem.InvalidInput("kind"), 400, "Producer ${policy.producer} opens ${policy.kind} only.")
    }
    val required = policy?.takeoverReason
    val takeoverReason = request.takeoverReason ?: required
    if (required != null && takeoverReason != required) {
        reject<Problem>(Problem.InvalidInput("takeoverReason"), 400, "This producer opens ${required.label} only.")
    }
    val channel = if (request.kind == ChallengeKind.OtpRelay) request.otpChannel ?: OtpChannel() else null
    return Challenge(
        id = if (key.isEmpty()) "hitl-${Uuid.random()}" else keyedChallengeId(operator.principal, key),
        kind = request.kind,
        title = title,
        summary = request.summary.trim(),
        requesterId = operator.id,
        requesterName = operator.name,
        assigneeRole = request.assigneeRole.trim(),
        portalId = request.portalId.trim(),
        portalUrl = request.portalUrl.trim(),
        workflowRunId = request.workflowRunId.trim(),
        workflowStepKey = request.workflowStepKey.trim(),
        takeoverReason = takeoverReason,
        otpChannel = channel,
        createdAtMillis = now,
        expiresAtMillis = now + request.ttlMillis.coerceIn(MIN_TTL_MILLIS, MAX_TTL_MILLIS),
        requester = operator.principal,
        audience = request.audience.copy(role = request.audience.role.trim()),
        source = request.source,
    )
}

private const val MIN_TTL_MILLIS = 30_000L
private const val MAX_TTL_MILLIS = 86_400_000L
