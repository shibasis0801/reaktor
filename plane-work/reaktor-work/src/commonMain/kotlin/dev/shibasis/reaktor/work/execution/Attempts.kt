package dev.shibasis.reaktor.work.execution

import dev.shibasis.reaktor.graph.step.StepNode
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.run.StepRecord
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.spine.EffectKeyInput
import dev.shibasis.reaktor.work.spine.EffectKind
import dev.shibasis.reaktor.work.spine.WorkSpine
import kotlinx.coroutines.sync.Semaphore
import okio.ByteString.Companion.encodeUtf8
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal const val MAX_ATTEMPTS = 3
internal const val PARALLELISM = 4

/** All scopes and request, drain and replay entry points in this process share one budget. */
internal val hostPermits = Semaphore(PARALLELISM)
internal val LeaseGrace = 30.seconds
internal val BlockedRecheck = 15.minutes

internal val StepNode<*>.attemptMillis: Long get() = (timeout + LeaseGrace).inWholeMilliseconds
internal val StepNode<*>.leaseMillis: Long get() = minOf(attemptMillis, 60_000L)

internal fun Long.deadline(delay: Long): Long = if (this > Long.MAX_VALUE - delay) Long.MAX_VALUE else this + delay

internal fun backoff(attempt: Int): Long = (1_000L shl (attempt.coerceIn(1, 7) - 1)).coerceAtMost(60_000)

internal fun StepNode<*>.interrupted(step: StepRecord, nowMillis: Long, reason: String): StepRecord {
    val released = step.copy(fence = step.fence + 1, leaseOwner = null, leaseUntilMillis = null,
        leaseDeadlineMillis = null, reason = reason)
    return when {
        step.attempt >= MAX_ATTEMPTS && effect.retriable -> released.copy(
            state = StepState.Failed, endedAtMillis = nowMillis,
        )

        step.attempt >= MAX_ATTEMPTS -> released.copy(state = StepState.Unknown)

        effect.retriable -> released.copy(
            state = StepState.Pending, dueAtMillis = nowMillis.deadline(backoff(step.attempt)),
        )

        reconcile != null -> released.copy(
            state = StepState.Pending, reconcile = true,
            dueAtMillis = nowMillis.deadline(backoff(step.attempt)),
        )

        else -> released.copy(state = StepState.Unknown)
    }
}

internal fun undoInterrupted(step: StepRecord, nowMillis: Long, reason: String): StepRecord {
    val released = step.copy(fence = step.fence + 1, leaseOwner = null, leaseUntilMillis = null,
        leaseDeadlineMillis = null, reason = reason)
    return if (step.undoAttempt >= MAX_ATTEMPTS) {
        released.copy(state = StepState.Unknown)
    } else {
        released.copy(state = StepState.Succeeded, dueAtMillis = nowMillis.deadline(backoff(step.undoAttempt)))
    }
}

internal typealias EffectAction = EffectKind

internal fun effectKey(scope: WorkScope, id: String, path: String, step: StepRecord, action: EffectAction): String =
    WorkSpine.select().computeEffectKey(EffectKeyInput(scope.key, id, path, step.effectPath, step.effectEpoch, action))

internal fun pureEffectKey(input: EffectKeyInput): String {
    val origin = input.effectPathOverride ?: input.stepPath
    val identity = if (input.effectEpoch == 0L && input.action == EffectAction.Forward) {
        "reaktor-effect-v1\u0000${input.scopeKey}\u0000${input.runId}\u0000$origin"
    } else {
        val fields = listOf(input.scopeKey, input.runId, origin, input.action.name, input.effectEpoch.toString())
        fields.joinToString(separator = "", prefix = "reaktor-effect-v2\u0000") { "${it.length}:$it" }
    }
    return identity.encodeUtf8().sha256().hex()
}
