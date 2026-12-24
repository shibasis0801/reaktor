package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class CatalogPhase {
    Cold,
    Probing,
    Fresh,
    Stale,
    Degraded,
}

/**
 * Explicit lifecycle for runtime model catalog discovery and cache freshness.
 */
object CatalogLifecycle : StateMachine<CatalogPhase>(
    states = CatalogPhase.entries,
    entry = setOf(CatalogPhase.Cold),
    finals = emptySet(),
    inFlight = setOf(CatalogPhase.Probing),
) {
    val loadCache by move(CatalogPhase.Cold, into = CatalogPhase.Fresh)
    val loadStaleCache by move(CatalogPhase.Cold, into = CatalogPhase.Stale)
    val beginProbe by move(
        setOf(CatalogPhase.Cold, CatalogPhase.Fresh, CatalogPhase.Stale, CatalogPhase.Degraded),
        into = CatalogPhase.Probing,
    )
    val probeSucceeded by move(CatalogPhase.Probing, into = CatalogPhase.Fresh)
    val probeFailed by move(CatalogPhase.Probing, into = CatalogPhase.Degraded)
    val probeTimedOut by move(CatalogPhase.Probing, into = CatalogPhase.Degraded, after = 10.seconds)
    val expire by move(CatalogPhase.Fresh, into = CatalogPhase.Stale, after = 5.minutes)
    val reset by move(
        setOf(CatalogPhase.Fresh, CatalogPhase.Stale, CatalogPhase.Degraded),
        into = CatalogPhase.Cold,
    )
}
