package dev.shibasis.reaktor.surface

import kotlin.math.abs

sealed interface Detent {
    data object Fit : Detent
    data object Full : Detent
    data class Fraction(val value: Float) : Detent {
        init {
            require(value > 0f && value <= 1f) { "Detent fraction must be in (0, 1], got $value" }
        }
    }
}

data class SettleProperties(val threshold: Float = 0.35f, val flingVelocity: Float = 1200f)

data class Release(val offset: Float, val extent: Float, val velocity: Float)

sealed interface SettleEvent {
    data object Dismiss : SettleEvent
    data object Restore : SettleEvent
    data class Snap(val detent: Detent) : SettleEvent
}

object SettleKernel : BehaviorKernel<SettleProperties, Unit, Release, SettleEvent> {
    override fun initial(properties: SettleProperties) = Unit

    override fun reduce(properties: SettleProperties, state: Unit, input: Release): Reduction<Unit, SettleEvent> =
        if (input.velocity > properties.flingVelocity || input.offset > input.extent * properties.threshold) {
            Reduction(Unit, listOf(SettleEvent.Dismiss))
        } else {
            Reduction(Unit, listOf(SettleEvent.Restore))
        }
}

fun settleDetent(
    offset: Float,
    extent: Float,
    velocity: Float,
    detents: List<Detent>,
    properties: SettleProperties = SettleProperties(),
): SettleEvent {
    if (detents.size <= 1 || extent <= 0f) {
        return SettleKernel.reduce(properties, Unit, Release(offset, extent, velocity)).events.first()
    }
    val ordered = detents.sortedBy { detentOffset(it, extent) }
    val lowestOffset = detentOffset(ordered.last(), extent)
    val dismissThreshold = lowestOffset + (extent - lowestOffset) * properties.threshold
    if (velocity > properties.flingVelocity && offset >= lowestOffset) {
        return SettleEvent.Dismiss
    }
    if (offset > dismissThreshold) {
        return SettleEvent.Dismiss
    }
    val projected = (offset + velocity * 0.12f).coerceIn(0f, extent)
    val nearest = ordered.minBy { abs(detentOffset(it, extent) - projected) }
    return SettleEvent.Snap(nearest)
}

fun detentOffset(detent: Detent, extent: Float): Float = when (detent) {
    Detent.Fit, Detent.Full -> 0f
    is Detent.Fraction -> (1f - detent.value) * extent
}
