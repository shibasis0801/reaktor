package dev.shibasis.reaktor.work.graph.resources

import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A disposition partitions one whole hold. Validate by subtraction even for a maximum-sized resource. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.resources.Allocation")
data class Allocation(
    val consumed: Long = 0,
    val released: Long = 0,
    val transferred: Long = 0,
    val recipient: WorkId? = null,
) {
    internal fun conserves(amount: Long): Boolean {
        if (consumed !in 0..amount || released !in 0..(amount - consumed)) return false
        return transferred == amount - consumed - released && (transferred > 0) == (recipient != null)
    }

    val debit: Long get() = consumed + transferred
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.resources.Escrow")
data class Escrow(val work: WorkId, val beneficiary: WorkId, val arbiter: WorkId? = null)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.resources.Disposition")
data class Disposition(val allocation: Allocation, val actor: WorkId, val authority: WorkId, val at: Long)
