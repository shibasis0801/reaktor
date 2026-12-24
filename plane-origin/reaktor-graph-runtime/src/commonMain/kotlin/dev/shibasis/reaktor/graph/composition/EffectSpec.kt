package dev.shibasis.reaktor.graph.composition

/**
 * Divides effects into inside-boundary reversible acquisitions (tracked by LIFO inverses and
 * covered by quiescent confluence) and outside-boundary emissions (governed by idempotent
 * effect contracts and honest unknown outcomes).
 */
enum class EffectBoundary {
    ReversibleAcquisition,
    ExternalEmission,
}

/**
 * Compiler- and runtime-checked effect specifiers inspired by Verse's effect lattice.
 */
enum class EffectSpecifier {
    Reads,
    Writes,
    Transacts,
    Decides,
    Suspends,
    Emits,
}

/**
 * Lattice element describing the boundary and allowed effect specifiers of a step or component.
 */
data class EffectProfile(
    val boundary: EffectBoundary,
    val specifiers: Set<EffectSpecifier>,
) {
    val supportsTransactionalRollback: Boolean
        get() = boundary == EffectBoundary.ReversibleAcquisition && EffectSpecifier.Emits !in specifiers

    infix fun join(other: EffectProfile): EffectProfile {
        val mergedBoundary = if (
            boundary == EffectBoundary.ExternalEmission ||
            other.boundary == EffectBoundary.ExternalEmission
        ) {
            EffectBoundary.ExternalEmission
        } else {
            EffectBoundary.ReversibleAcquisition
        }
        return EffectProfile(mergedBoundary, specifiers + other.specifiers)
    }

    companion object {
        val Pure = EffectProfile(EffectBoundary.ReversibleAcquisition, emptySet())
        val Transactional = EffectProfile(
            EffectBoundary.ReversibleAcquisition,
            setOf(EffectSpecifier.Reads, EffectSpecifier.Writes, EffectSpecifier.Transacts),
        )
        val External = EffectProfile(
            EffectBoundary.ExternalEmission,
            setOf(EffectSpecifier.Reads, EffectSpecifier.Writes, EffectSpecifier.Emits),
        )
    }
}

/**
 * Signals a Verse-style speculative failure inside a `decides` or `transact` block, triggering
 * automatic LIFO rollback of reversible acquisitions accumulated in the failed scope.
 */
class SpeculationFailed(
    val reason: String,
) : RuntimeException(reason)

/**
 * Fails the enclosing `transact` or `decides` block when [condition] does not hold.
 */
fun decide(condition: Boolean, reason: () -> String = { "Speculative decision failed" }) {
    if (!condition) {
        throw SpeculationFailed(reason())
    }
}
