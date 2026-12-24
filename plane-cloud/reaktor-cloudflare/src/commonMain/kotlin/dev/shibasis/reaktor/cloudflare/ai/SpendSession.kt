package dev.shibasis.reaktor.cloudflare.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Reservations cover concurrent calls without holding a lock during provider I/O. */
class SpendSession(val cap: AiSpendCap) {
    private data class Balance(val paid: Double, val pending: Double)

    private val balance = MutableStateFlow(Balance(0.0, 0.0))

    val spentUsd: Double get() = balance.value.paid

    val remainingUsd: Double
        get() = balance.value.let { (cap.maxSessionUsd - it.paid - it.pending).coerceAtLeast(0.0) }

    fun checkUsage(cost: Double, tokens: Long, requested: Int) {
        if (requested !in 1..cap.maxTokensPerRequest || tokens !in 0L..requested.toLong() ||
            !cost.isFinite() || cost < 0 || cost > cap.maxRequestUsd
        ) {
            throw AiSpendCapExceededException("AI request exceeded its budget")
        }
    }

    /** Reconcile even on cancellation or when the provider reports an overrun. */
    suspend fun <T> reserved(estimate: Double, actual: () -> Double, invoke: suspend () -> T): T {
        if (!estimate.isFinite() || estimate < 0 || estimate > cap.maxRequestUsd) {
            throw AiSpendCapExceededException("AI request exceeds spend cap")
        }
        balance.update {
            if (it.paid + it.pending + estimate > cap.maxSessionUsd) {
                throw AiSpendCapExceededException("AI session exceeds spend cap")
            }
            it.copy(pending = it.pending + estimate)
        }
        val result = try {
            invoke()
        } finally {
            val cost = actual().takeIf { it.isFinite() && it >= 0 } ?: cap.maxSessionUsd
            balance.update { Balance(it.paid + cost, (it.pending - estimate).coerceAtLeast(0.0)) }
        }
        if (spentUsd > cap.maxSessionUsd) throw AiSpendCapExceededException("AI session exceeded spend cap")
        return result
    }
}
