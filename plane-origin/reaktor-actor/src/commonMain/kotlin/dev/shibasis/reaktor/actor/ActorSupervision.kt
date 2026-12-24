package dev.shibasis.reaktor.actor

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.portgraph.attach.AttachmentKey
import dev.shibasis.reaktor.portgraph.attach.attach
import dev.shibasis.reaktor.portgraph.attach.attachment
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

enum class ActorDirective {
    Resume,
    Restart,
    Stop,
    Escalate,
}

enum class ActorSupervisionScope {
    OneForOne,
    OneForAll,
}

/** Where in its life an actor was when it failed. */
enum class ActorPhase {
    /** Starting up, before the first turn of an incarnation. */
    PreStart,

    /** Handling a message. */
    Receive,

    /** Running work the actor scheduled on its own loop, such as a timed state-machine move. */
    Internal,
}

/**
 * Restart intensity and pacing. At most [maxRestarts] restarts fit in any sliding [within] window;
 * one more escalates. Each restart waits an exponentially growing backoff, capped at [maxBackoff]
 * and spread by up to ±[jitter] of itself so a fleet of actors failing together does not restart
 * in lockstep.
 */
data class ActorRestartPolicy(
    val maxRestarts: Int = 5,
    val within: Duration = 60.seconds,
    val initialBackoff: Duration = 10.milliseconds,
    val maxBackoff: Duration = 5.seconds,
    val backoffFactor: Double = 2.0,
    val jitter: Double = 0.2,
) {
    init {
        require(maxRestarts >= 0) { "maxRestarts must be >= 0, got $maxRestarts." }
        require(within >= Duration.ZERO) { "within must be non-negative, got $within." }
        require(initialBackoff >= Duration.ZERO) { "initialBackoff must be non-negative." }
        require(maxBackoff >= initialBackoff) { "maxBackoff must be >= initialBackoff." }
        require(backoffFactor >= 1.0) { "backoffFactor must be >= 1.0." }
        require(jitter in 0.0..1.0) { "jitter must be within 0.0..1.0, got $jitter." }
    }

    /** The deterministic backoff before restart number [attemptIndex], before jitter. */
    fun backoffForAttempt(attemptIndex: Int): Duration {
        if (initialBackoff <= Duration.ZERO || attemptIndex <= 0) return Duration.ZERO
        val scale = backoffFactor.pow((attemptIndex - 1).coerceAtMost(20))
        val scaled = initialBackoff * scale
        return if (scaled > maxBackoff) maxBackoff else scaled
    }

    /** [backoffForAttempt] spread by [jitter] and never above [maxBackoff]. */
    fun jitteredBackoff(attemptIndex: Int, random: Random = Random): Duration {
        val base = backoffForAttempt(attemptIndex)
        if (base <= Duration.ZERO || jitter == 0.0) return base
        val spread = 1.0 + jitter * (random.nextDouble() * 2.0 - 1.0)
        return (base * spread).coerceAtMost(maxBackoff)
    }

    companion object {
        val Immediate = ActorRestartPolicy(
            maxRestarts = 5,
            within = 60.seconds,
            initialBackoff = Duration.ZERO,
            maxBackoff = Duration.ZERO,
            backoffFactor = 1.0,
        )
    }
}

fun interface ActorSupervisorStrategy {
    suspend fun onActorFailure(
        actor: ActorNode<*>,
        message: Any,
        error: Throwable,
    ): ActorDirective
}

/**
 * Restarts the failed actor: a fresh incarnation with reset state and a bounded, jittered
 * backoff. Silently resuming kept whatever half-applied state a failure left behind, and a
 * failure past the restart window still escalates rather than looping forever.
 */
val DefaultActorSupervisorStrategy = ActorSupervisorStrategy { _, _, _ ->
    ActorDirective.Restart
}

/** One failure an actor met and what supervision decided to do about it. */
data class ActorFailure(
    val actor: ActorAddress,
    val phase: ActorPhase,
    val error: Throwable,
    val directive: ActorDirective,
)

/** Hears about every actor failure in a graph and the graphs below it. */
fun interface ActorErrorObserver {
    fun onActorFailure(failure: ActorFailure)
}

private val supervisionKey = AttachmentKey<ActorSupervisorStrategy>("reaktor.actor.supervision")
private val supervisionScopeKey = AttachmentKey<ActorSupervisionScope>("reaktor.actor.supervision.scope")
private val errorObserverKey = AttachmentKey<ActorErrorObserver>("reaktor.actor.errors")

var Graph.actorSupervisorStrategy: ActorSupervisorStrategy
    get() = attachment(supervisionKey) ?: DefaultActorSupervisorStrategy
    set(strategy) = attach(supervisionKey, strategy)

var Graph.actorSupervisionScope: ActorSupervisionScope
    get() = attachment(supervisionScopeKey) ?: ActorSupervisionScope.OneForOne
    set(scope) = attach(supervisionScopeKey, scope)

/** The observer installed on this graph itself; failures also reach every observer up the parent chain. */
var Graph.actorErrorObserver: ActorErrorObserver?
    get() = attachment(errorObserverKey)
    set(observer) {
        if (observer == null) detachRaw(errorObserverKey.name) else attach(errorObserverKey, observer)
    }

internal fun Graph.hasExplicitSupervisorStrategy(): Boolean =
    attachment(supervisionKey) != null

/**
 * Tells every observer from this graph up to the root about [failure]. With none installed the
 * failure is logged, so no actor failure is ever silent.
 */
internal fun Graph.reportActorFailure(failure: ActorFailure) {
    val observers = generateSequence(this) { it.parentGraph }.mapNotNull { it.actorErrorObserver }.toList()
    if (observers.isEmpty()) {
        Logger.w(failure.error) { "Actor ${failure.actor} failed in ${failure.phase}; ${failure.directive}" }
        return
    }
    for (observer in observers) {
        try {
            observer.onActorFailure(failure)
        } catch (error: Exception) {
            Logger.w(error) { "Actor failure observer threw while reporting ${failure.actor}" }
        }
    }
}

internal suspend fun Graph.resolveEscalation(
    actor: ActorNode<*>,
    message: Any,
    error: Throwable,
    includeSelf: Boolean,
): Pair<ActorDirective, Graph?> {
    var cursor: Graph? = if (includeSelf) this else parentGraph
    while (cursor != null) {
        if (cursor.hasExplicitSupervisorStrategy()) {
            val directive = cursor.actorSupervisorStrategy.onActorFailure(actor, message, error)
            if (directive != ActorDirective.Escalate) {
                return directive to cursor
            }
        }
        cursor = cursor.parentGraph
    }
    return ActorDirective.Escalate to null
}
