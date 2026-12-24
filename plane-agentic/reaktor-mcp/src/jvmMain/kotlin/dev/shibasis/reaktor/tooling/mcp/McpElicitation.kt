package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One owner-issued challenge. Only the owner's authenticated decision can complete a HITL transition. */
class McpElicitation(private val expiresAtMillis: Long) {
    private val lock = Mutex()
    private var phase = ChallengeLifecycle.step(ChallengePhase.Pending, ChallengeLifecycle.notify)

    suspend fun settle(now: Long, approved: Boolean, authorize: suspend () -> Unit) = lock.withLock {
        check(phase !in ChallengeLifecycle.finals) { "Input is already settled" }
        if (now >= expiresAtMillis) {
            phase = ChallengeLifecycle.step(phase, ChallengeLifecycle.expire)
            error("Input expired")
        }
        val transition = if (approved) ChallengeLifecycle.resolve else ChallengeLifecycle.decline
        val next = ChallengeLifecycle.step(phase, transition)
        authorize()
        phase = next
    }
}
