package dev.shibasis.reaktor.work.execution

import dev.shibasis.reaktor.graph.step.StepNode
import dev.shibasis.reaktor.graph.step.StepScope
import dev.shibasis.reaktor.work.definition.Heartbeat
import dev.shibasis.reaktor.work.definition.PlanVersions
import dev.shibasis.reaktor.work.definition.SignalNode
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.adopting
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock

internal interface RecordedSteps {
    suspend fun <T> record(name: String, serializer: KSerializer<T>, limitMillis: Long, produce: suspend () -> T): T
    suspend fun delivery(name: String, untilMillis: Long): Delivery?
}

@Serializable
internal sealed interface Delivery {
    @Serializable
    @SerialName("signal")
    data class Signal(val name: String, val value: String) : Delivery

    @Serializable
    @SerialName("cancel")
    data object Cancel : Delivery
}

internal class Replay private constructor(
    private val fixedPlan: WorkflowPlan?,
    private val versions: PlanVersions?,
    private val steps: RecordedSteps,
    private val clock: Clock,
    private val mirror: suspend (RunRecord) -> Unit,
    start: RunRecord,
) {
    constructor(
        plan: WorkflowPlan,
        steps: RecordedSteps,
        clock: Clock,
        mirror: suspend (RunRecord) -> Unit,
        start: RunRecord,
    ) : this(plan, null, steps, clock, mirror, start)

    constructor(
        versions: PlanVersions,
        steps: RecordedSteps,
        clock: Clock,
        mirror: suspend (RunRecord) -> Unit,
        start: RunRecord,
    ) : this(null, versions, steps, clock, mirror, start)

    private lateinit var plan: WorkflowPlan
    private var record = start
    private var now = start.createdAtMillis
    private var waits = 0

    suspend fun run(): RunRecord {
        plan = resolvePlan() ?: return record
        while (true) {
            val advance = plan.advance(record, now, REPLAY_OWNER, PARALLELISM)
            change(advance.record)
            if (record.state.finished) return record
            check(advance.spawn.isEmpty() && advance.cancel.isEmpty()) {
                "Workflow '${plan.id}' runs child workflows, which this host does not run"
            }
            if (advance.claims > 0) settle(advance) else wait()
        }
    }

    private suspend fun resolvePlan(): WorkflowPlan? {
        val registry = versions
        if (registry != null) {
            val adoption = registry.resolve(record)
            val selected = registry.select(record, adoption)
            change(record.adopting(adoption))
            return selected
        }
        val expected = checkNotNull(fixedPlan)
        if (record.digest != expected.digest ||
            (record.policyDigest != null && record.policyDigest != expected.descriptor.policyDigest)
        ) {
            change(
                record.copy(
                    state = RunState.Quarantined,
                    nextWakeAtMillis = null,
                    reason = "Workflow '${expected.id}' changed after this run started",
                ),
            )
            return null
        }
        return expected
    }

    private suspend fun settle(advance: Advance) {
        val claimed = record
        val attempts = advance.claimed.map { it to EffectAction.Forward } +
            listOfNotNull(advance.undoing).map { it to EffectAction.Undo }
        val settled = coroutineScope {
            attempts.map { (node, action) ->
                async {
                    when (action) {
                        EffectAction.Forward -> attempt(claimed, node)
                        EffectAction.Undo -> undo(claimed, node)
                    }
                }
            }.awaitAll()
        }
        val claimedAt = now
        now = maxOf(now, settled.maxOf { it.atMillis })
        val updates = attempts.zip(settled).associate { (attempt, done) ->
            val (node, action) = attempt
            val at = maxOf(claimedAt, done.atMillis)
            node.name to done.outcome.applied(node, record.step(node.name), action == EffectAction.Undo, at)
        }
        change(record.copy(steps = record.steps + updates))
    }

    private suspend fun attempt(claimed: RunRecord, node: StepNode<*>): Settled {
        val claim = claimed.step(node.name)
        val scope = StepScope(
            effectKey(claimed.scope, claimed.id, node.name, claim, EffectAction.Forward),
            claim.attempt, claim.checkpoint
        ) {
            throw UnsupportedOperationException("Checkpoints are not durable on this host")
        }
        val name = attemptName(node.name, claim.attempt, claim.effectEpoch)
        return steps.record(name, Settled.serializer(), node.attemptMillis) {
            hostPermits.withPermit {
                withContext(Heartbeat(scope) {}) { Settled(node.perform(claimed, claim, scope), currentMillis()) }
            }
        }
    }

    private suspend fun undo(claimed: RunRecord, node: StepNode<*>): Settled {
        val claim = claimed.step(node.name)
        val scope = StepScope(
            effectKey(claimed.scope, claimed.id, node.name, claim, EffectAction.Undo),
            claim.undoAttempt, claim.checkpoint
        ) { error("An undo cannot checkpoint") }
        val name = attemptName("${node.name}~undo", claim.undoAttempt, claim.effectEpoch)
        return steps.record(name, Settled.serializer(), node.attemptMillis) {
            hostPermits.withPermit {
                withContext(Heartbeat(scope) {}) { Settled(node.revert(claim, scope), currentMillis()) }
            }
        }
    }

    private fun attemptName(path: String, attempt: Int, epoch: Long): String =
        if (epoch == 0L) "$path#$attempt" else "$path#retry$epoch#$attempt"

    private suspend fun wait() {
        val due = record.nextWakeAtMillis
        check(due == null || due > now) { "Run '${record.id}' stopped making progress" }
        val wait = waits++
        val delivery = steps.delivery("wait#$wait", minOf(due ?: Long.MAX_VALUE, now + LONGEST_WAIT_MILLIS))
        now = maxOf(now, steps.record("clock#$wait", Long.serializer(), CLOCK_READ_MILLIS) { currentMillis() })
        when (delivery) {
            null -> Unit

            is Delivery.Signal -> if (plan.node(delivery.name) is SignalNode<*> && delivery.name !in record.signals) {
                change(record.copy(signals = record.signals + (delivery.name to delivery.value)))
            }

            Delivery.Cancel -> if (!record.cancelRequested) change(record.copy(cancelRequested = true))
        }
    }

    private suspend fun change(next: RunRecord): RunRecord {
        if (next != record) {
            record = next.after(record, now)
            mirror(record)
        }
        return record
    }

    private fun currentMillis() = clock.now().toEpochMilliseconds()
}

@Serializable
private class Settled(val outcome: Outcome, val atMillis: Long)

internal const val LONGEST_WAIT_MILLIS = 30L * 24 * 60 * 60 * 1_000
internal val LongestWaitMillis: Long get() = LONGEST_WAIT_MILLIS
private const val CLOCK_READ_MILLIS = 10_000L
private const val REPLAY_OWNER = "replay"
