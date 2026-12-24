package dev.shibasis.reaktor.work.execution

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.StepNode
import dev.shibasis.reaktor.graph.step.StepScope
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.definition.Heartbeat
import dev.shibasis.reaktor.work.definition.PlanDescriptor
import dev.shibasis.reaktor.work.definition.PlanVersions
import dev.shibasis.reaktor.work.definition.Spawns
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.adopting
import dev.shibasis.reaktor.work.run.ChildRecord
import dev.shibasis.reaktor.work.run.MAX_PAYLOAD_BYTES
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.StepRecord
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.store.Admission
import dev.shibasis.reaktor.work.store.WorkStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.time.Clock

data class Drain(val runs: Int, val steps: Int)

internal class Executor(
    private val scope: WorkScope,
    private val store: WorkStore,
    private val plans: PlanVersions,
    private val authority: suspend (WorkScope) -> AuthContext?,
    private val owner: String,
    private val clock: Clock,
    private val armed: suspend () -> Unit,
) {
    private val mutex = Mutex()
    private val decisions = mutableMapOf<PlanDescriptor, Boolean>()
    private val troubled = mutableSetOf<String>()
    private var executed = 0

    private val now: Long get() = clock.now().toEpochMilliseconds()

    suspend fun drain(): Drain {
        var runs = 0
        repeat(MAX_ROUNDS) {
            val skipped = mutex.withLock { troubled.toSet() }
            val limit = (DUE_BATCH + skipped.size).coerceAtMost(256)
            val due = store.due(scope, now, limit).filter { it.id !in skipped }.take(DUE_BATCH)
            if (due.isEmpty()) return Drain(runs, mutex.withLock { executed })
            runs += due.size
            supervisorScope { due.forEach { record -> launch { guard(record.id) { visit(record) } } } }
            if (hostPermits.availablePermits == 0) return Drain(runs, mutex.withLock { executed })
        }
        return Drain(runs, mutex.withLock { executed })
    }

    suspend fun drive(id: String) = supervisorScope {
        store.get(scope, id)?.let { record -> launch { guard(id) { visit(record) } } }
    }

    private suspend fun CoroutineScope.visit(record: RunRecord) {
        if (record.state.finished) return notify(record)
        val parent = record.parent?.takeIf { record.revision == 1L }?.let { store.get(scope, it) }
        val stopping = parent?.cancelRequested == true || parent?.state == RunState.Compensating
        advance(record) { current ->
            if (stopping && !current.state.finished) current.copy(cancelRequested = true) else current
        }?.let { follow(it) }
    }

    private suspend fun CoroutineScope.follow(advance: Advance) {
        val record = advance.record
        var reserved = advance.claims
        try {
            if (reserved > 0) armed()
            for (node in advance.claimed) {
                launchAttempt(record, node, EffectAction.Forward)
                reserved--
            }
            advance.undoing?.let { node ->
                launchAttempt(record, node, EffectAction.Undo)
                reserved--
            }
        } finally {
            release(reserved)
        }
        if (advance.spawn.isNotEmpty()) admit(record, advance.spawn)
        if (advance.cancel.isNotEmpty()) {
            launch { guard(record.id) { cancelChildren(record, advance.cancel) } }
        }
        if (record.state.finished) notify(record)
    }

    private suspend fun advance(initial: RunRecord, change: (RunRecord) -> RunRecord?): Advance? {
        var stored = initial
        repeat(MAX_CONFLICTS) {
            val modified = change(stored) ?: return null
            val planned = plan(modified, hostPermits.availablePermits)
            val held = hold(planned.claims)
            var retained = 0
            try {
                if (held != planned.claims) return@repeat
                val next = if (planned.record == stored) stored else planned.record.after(stored, now)
                if (next === stored || store.replace(stored, next)) {
                    retained = planned.claims
                    return Advance(next, planned.claimed, planned.undoing, planned.spawn, planned.cancel)
                }
            } finally {
                release(held - retained)
            }
            stored = store.get(scope, initial.id) ?: return null
        }
        error("Run '${initial.id}' kept changing while this host advanced it")
    }

    private suspend fun plan(record: RunRecord, capacity: Int): Advance {
        if (record.state.finished || record.state == RunState.Quarantined) return Advance(record)
        val adoption = plans.resolve(record)
        val plan = plans.select(record, adoption) ?: return Advance(record.adopting(adoption))
        if (!authorized(plan)) {
            return Advance(
                record.copy(
                    state = RunState.Blocked,
                    nextWakeAtMillis = now.deadline(BlockedRecheck.inWholeMilliseconds),
                    reason = "The authority of this scope is unavailable or denied",
                ),
            )
        }
        val adopted = record.adopting(adoption)
        val outputs = store.childOutputs(adopted, plan)
        return plan.advance(adopted, now, owner, capacity, outputs)
    }

    private fun CoroutineScope.launchAttempt(record: RunRecord, node: StepNode<*>, action: EffectAction) {
        launch(start = CoroutineStart.UNDISPATCHED) {
            guard(record.id) {
                val lease = Lease(record.id, node, record.step(node.name))
                val outcome = try {
                    yield()
                    val current = store.get(scope, record.id) ?: throw ClaimLost()
                    if (!lease.owns(current.step(node.name), now)) throw ClaimLost()
                    attempt(record, lease, action)
                } finally {
                    hostPermits.release()
                }
                commit(lease) { step -> outcome.applied(node, step, action == EffectAction.Undo, now) }
            }
        }
    }

    private suspend fun attempt(record: RunRecord, lease: Lease, action: EffectAction): Outcome {
        val node = lease.node
        val undoing = action == EffectAction.Undo
        val claim = lease.claim
        val context = StepScope(
            effectKey(scope, record.id, node.name, claim, action),
            if (undoing) claim.undoAttempt else claim.attempt, claim.checkpoint
        ) { value ->
            check(!undoing) { "An undo cannot checkpoint" }
            require(value.encodeToByteArray().size <= MAX_PAYLOAD_BYTES) { "A checkpoint is limited to 64 KB" }
            renew(lease, value)
        }
        return withContext(Heartbeat(context) { renew(lease, null) }) {
            if (undoing) node.revert(claim, context) else node.perform(record, claim, context, store)
        }
    }

    private suspend fun CoroutineScope.commit(lease: Lease, change: (StepRecord) -> StepRecord) {
        val stored = store.get(scope, lease.id) ?: return
        val advance = advance(stored) { record ->
            val step = record.step(lease.node.name)
            if (!lease.owns(step, now)) return@advance null
            val completed = change(step).copy(leaseOwner = null, leaseUntilMillis = null)
            record.copy(steps = record.steps + (lease.node.name to completed))
        } ?: return
        follow(advance)
        mutex.withLock { executed++ }
    }

    private suspend fun renew(lease: Lease, checkpoint: String?) {
        repeat(MAX_CONFLICTS) {
            val current = store.get(scope, lease.id)
            val at = now
            val stored = current?.takeIf { lease.owns(it.step(lease.node.name), at) } ?: throw ClaimLost()
            val step = stored.step(lease.node.name)
            val previous = checkNotNull(step.leaseUntilMillis)
            val deadline = step.leaseDeadlineMillis ?: previous
            val until = at.deadline(lease.node.leaseMillis).coerceIn(previous, deadline)
            val renewed = step.copy(checkpoint = checkpoint ?: step.checkpoint, leaseUntilMillis = until)
            val steps = stored.steps + (lease.node.name to renewed)
            val wake = if (stored.nextWakeAtMillis == previous) {
                steps.values.minOf { minOf(it.dueAtMillis ?: Long.MAX_VALUE, it.leaseUntilMillis ?: Long.MAX_VALUE) }
            } else {
                stored.nextWakeAtMillis
            }
            val next = stored.copy(steps = steps, nextWakeAtMillis = wake)
            if (next == stored) return
            if (store.replace(stored, next.after(stored, at))) {
                if (wake != stored.nextWakeAtMillis) armed()
                return
            }
        }
        throw ClaimLost()
    }

    private suspend fun CoroutineScope.admit(parent: RunRecord, spawn: List<Pair<Output<*>, ChildRecord>>) {
        val outcomes = spawn.associate { (node, child) -> child.id to admitChild(parent, node, child) }
        val advance = advance(parent) { record ->
            record.withChildren { child -> if (child.admitted) child else outcomes[child.id] ?: child }
        } ?: return
        follow(advance)
        if (advance.record.state == RunState.Compensating) return
        outcomes.filterValues { it.state == null }.keys.forEach { id ->
            launch { guard(id) { store.get(scope, id)?.let { visit(it) } } }
        }
    }

    private suspend fun admitChild(parent: RunRecord, node: Output<*>, child: ChildRecord): ChildRecord {
        val target = checkNotNull((node as? Spawns)?.target) { "Node '${node.name}' runs no child workflow" }
        val plan = plans.installed(target) ?: return child.copy(admitted = true, state = RunState.Failed)
        val at = now
        val record = RunRecord(
            scope, child.id, plan.id, plan.digest, child.input,
            createdAtMillis = at, parent = parent.id, links = parent.links,
            cancelRequested = parent.state == RunState.Compensating,
            policyDigest = plan.descriptor.policyDigest,
            steps = mapOf(
                target.input.name to
                    StepRecord(StepState.Succeeded, result = child.input, startedAtMillis = at, endedAtMillis = at),
            ),
        )
        return when (val admission = store.admit(record)) {
            is Admission.Conflict -> child.copy(admitted = true, state = RunState.Failed)

            is Admission.Accepted -> if (!admission.record.state.finished) {
                child.copy(admitted = true)
            } else {
                child.receiving(admission.record)
            }
        }
    }

    private fun ChildRecord.receiving(record: RunRecord): ChildRecord {
        if (record.revision < revision) return this
        val path = if (record.state == RunState.Succeeded) {
            checkNotNull(plans.pinned(record)).workflow.output.name
        } else {
            null
        }
        return copy(
            admitted = true, state = if (record.state.finished) record.state else RunState.Compensating,
            revision = record.revision, result = null,
            outputPath = path, outputEpoch = path?.let { record.step(it).effectEpoch } ?: 0,
        )
    }

    private suspend fun CoroutineScope.cancelChildren(parent: RunRecord, ids: List<String>) {
        val dispatched = ids.associateWith { id -> cancelChild(parent, id) }
        advance(parent) { current ->
            if (current.state != RunState.Compensating) return@advance null
            current.withChildren { child ->
                val receipt = dispatched[child.id]
                if (receipt == null || receipt.revision < child.revision) child else child.receiving(receipt)
            }
        }?.let { follow(it) }
    }

    private suspend fun CoroutineScope.cancelChild(parent: RunRecord, id: String): RunRecord {
        val stored = checkNotNull(store.get(scope, id))
        check(stored.parent == parent.id)
        val result = advance(stored) { record ->
            if (record.cancelRequested || record.state == RunState.Failed || record.state == RunState.Cancelled) {
                return@advance null
            }
            record.copy(
                state = RunState.Compensating, cancelRequested = true, parentNotified = false, nextWakeAtMillis = now,
            )
        }
        if (result != null) follow(result)
        return checkNotNull(store.get(scope, id))
    }

    private suspend fun CoroutineScope.notify(child: RunRecord) {
        val parentId = child.parent ?: return
        if (child.parentNotified) return
        val stored = store.get(scope, parentId) ?: return
        advance(stored) { parent ->
            parent.withChildren { if (it.id == child.id) it.receiving(child) else it }
        }?.let { follow(it) }
        advance(child) { record ->
            if (record.revision != child.revision || record.parentNotified) null
            else record.copy(parentNotified = true, nextWakeAtMillis = null)
        }
    }

    private fun RunRecord.withChildren(change: (ChildRecord) -> ChildRecord): RunRecord =
        copy(steps = steps.mapValues { (_, step) -> step.copy(children = step.children.map(change)) })

    private suspend fun authorized(plan: WorkflowPlan): Boolean {
        mutex.withLock { decisions[plan.descriptor] }?.let { return it }
        val auth = authority(scope)
        val allowed =
            auth != null && scope.matches(auth) &&
                LocalAuthorizer.authorize(auth, plan.workflow.requirement) is AuthDecision.Allow
        mutex.withLock { decisions[plan.descriptor] = allowed }
        return allowed
    }

    private suspend fun guard(id: String, block: suspend () -> Unit) {
        runCatchingCancellable { block() }.onFailure { failure ->
            mutex.withLock { troubled += id }
            Logger.w("ReaktorWork") { "Run '$id' could not advance: ${failure.message}" }
        }
    }

    private fun hold(count: Int): Int {
        var held = 0
        while (held < count && hostPermits.tryAcquire()) held++
        return held
    }

    private fun release(count: Int) = repeat(count) { hostPermits.release() }
}

private class Lease(val id: String, val node: StepNode<*>, val claim: StepRecord) {
    fun owns(step: StepRecord, now: Long): Boolean =
        step.fence == claim.fence && step.effectEpoch == claim.effectEpoch &&
            step.state == claim.state && step.leaseOwner == claim.leaseOwner &&
            (step.leaseUntilMillis ?: Long.MIN_VALUE) > now
}

private class ClaimLost : CancellationException("This attempt's claim was lost")

private const val MAX_ROUNDS = 16
private const val DUE_BATCH = 32
private const val MAX_CONFLICTS = 64
