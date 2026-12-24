package dev.shibasis.reaktor.work

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthDecision
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.auth.kernel.LocalAuthorizer
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.StepNode
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.portgraph.traversal.Members
import dev.shibasis.reaktor.portgraph.traversal.Step
import dev.shibasis.reaktor.portgraph.traversal.depthFirst
import dev.shibasis.reaktor.work.definition.Adoption
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.PlanDescriptor
import dev.shibasis.reaktor.work.definition.PlanVersions
import dev.shibasis.reaktor.work.definition.SignalNode
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.adopting
import dev.shibasis.reaktor.work.execution.Drain
import dev.shibasis.reaktor.work.execution.Executor
import dev.shibasis.reaktor.work.execution.RequestStore
import dev.shibasis.reaktor.work.execution.WorkScheduler
import dev.shibasis.reaktor.work.execution.readResult
import dev.shibasis.reaktor.work.run.MAX_PAYLOAD_BYTES
import dev.shibasis.reaktor.work.run.RunLinks
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.StepRecord
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.store.Admission
import dev.shibasis.reaktor.work.store.WorkStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.time.Clock

@Suppress("PropertyName")
var Feature.Work by CreateSlot<Work>()

class Work(
    graph: Graph,
    val scope: WorkScope,
    val store: WorkStore,
    private val scheduler: WorkScheduler,
    private val authority: suspend (WorkScope) -> AuthContext?,
    private val owner: String,
    private val clock: Clock = Clock.System,
) : BasicNode(graph) {
    init {
        require(owner.isNotBlank() && owner.length <= 256) {
            "A Work host needs an owner name of 1 to 256 characters"
        }
    }

    private val draining = Mutex()

    @Volatile
    private var planned: Map<Durable<*, *>, WorkflowPlan> = emptyMap()

    private val now: Long get() = clock.now().toEpochMilliseconds()

    suspend fun <I : Any, O : Any> start(
        workflow: Durable<I, O>, input: I, key: String, links: RunLinks = RunLinks(),
    ): Run<O> {
        admit(workflow, input, key, links, awake = true)
        rearmQuietly()
        return Run(this, key, workflow.output)
    }

    internal suspend fun <I : Any> admit(
        workflow: Durable<I, *>, input: I, key: String, links: RunLinks, awake: Boolean,
    ): RunRecord =
        when (val admission = store.admit(prepare(workflow, input, key, links, awake))) {
            is Admission.Conflict -> throw RunConflict(key)
            is Admission.Accepted -> admission.record
        }

    private suspend fun <I : Any> prepare(
        workflow: Durable<I, *>, input: I, key: String, links: RunLinks, awake: Boolean,
    ): RunRecord {
        require(key.isNotBlank() && key.length <= 512 && key.none { it == '/' || it == '#' }) {
            "A run key needs 1 to 512 characters and no '/' or '#'"
        }
        val plan = installed(workflow)
        authorize(workflow.requirement)
        val encoded = json.encodeToString(workflow.input.serializer, input)
        require(encoded.encodeToByteArray().size <= MAX_PAYLOAD_BYTES) {
            "A run input is limited to 64 KB; pass a reference to larger data"
        }
        val createdAt = now
        val initial = StepRecord(
            StepState.Succeeded, result = encoded, startedAtMillis = createdAt, endedAtMillis = createdAt,
        )
        return RunRecord(
            scope, key, plan.id, plan.digest, encoded, createdAtMillis = createdAt, links = links,
            nextWakeAtMillis = createdAt.takeIf { awake }, policyDigest = plan.descriptor.policyDigest,
            steps = mapOf(workflow.input.name to initial),
        )
    }

    suspend fun <I : Any, O : Any> execute(
        workflow: Durable<I, O>, input: I, key: String, links: RunLinks = RunLinks(),
    ): Run<O> {
        if (store.get(scope, key) == null) {
            val versions = versions
            val record = prepare(workflow, input, key, links, awake = true)
            val request = RequestStore(store, checkNotNull(versions.pinned(record)), record)
            Executor(scope, request, versions, authority, owner, clock) {
                if (request.stored) rearmQuietly()
            }.drive(key)
            if (!request.persist()) throw RunConflict(key)
        } else {
            admit(workflow, input, key, links, awake = true)
            executor.drive(key)
        }
        rearmQuietly()
        return Run(this, key, workflow.output)
    }

    fun <O : Any> run(workflow: Durable<*, O>, key: String): Run<O> = Run(this, key, workflow.output)

    suspend fun drain(): Drain = draining.withLock { executor.drain().also { rearm() } }

    suspend fun rearm() = scheduler.arm(scope, store.nextWake(scope))

    fun workflows(): List<Durable<*, *>> = graph.depthFirst(Members)
        .filterIsInstance<Step.Enter>()
        .map { it.element }
        .filterIsInstance<Durable<*, *>>()
        .toList()

    /** The highest installed version is the adoption target. Older shapes remain executable. */
    fun planDescriptors(): List<PlanDescriptor> = versions.byVersion.values.map { it.descriptor }

    fun currentPlan(workflowId: String): PlanDescriptor? = versions.current[workflowId]?.descriptor

    fun adoption(record: RunRecord): Adoption = versions.resolve(record)

    /** Resume a quarantined run after installing a safe definition, without resetting any attempts or effects. */
    suspend fun recover(id: String, expectedRevision: Long): Boolean {
        val stored = store.get(scope, id) ?: return false
        if (stored.revision != expectedRevision || stored.state != RunState.Quarantined) return false
        val installed = versions
        val adoption = installed.resolve(stored)
        val plan = installed.select(stored, adoption) ?: return false
        authorize(plan.workflow.requirement)
        val at = now
        val resumed = stored.adopting(adoption).copy(state = RunState.Running, nextWakeAtMillis = at, reason = null)
        if (!store.replace(stored, resumed.after(stored, at))) return false
        rearmQuietly()
        return true
    }

    internal fun plans(): Map<String, WorkflowPlan> = versions.current

    internal val versions: PlanVersions
        get() {
            val installed = workflows().map { workflow -> planned[workflow] ?: WorkflowPlan(workflow) }
            planned = installed.associateBy { it.workflow }
            return PlanVersions(installed)
        }

    internal fun installed(workflow: Durable<*, *>): WorkflowPlan = versions.installed(workflow)
        ?: throw IllegalArgumentException("Workflow '${workflow.workflowId}' is not part of this Work node's graph")

    internal suspend fun <T : Any> signal(
        id: String,
        wait: SignalNode<T>,
        value: T,
        sender: AuthContext?,
        wake: Boolean = true,
    ): Boolean {
        val caller = sender ?: if (wait.sender == null) authority(scope) else null
        require(caller != null && caller.method != AuthMethod.ANONYMOUS &&
            caller.appId == scope.appId && caller.tenantId == scope.tenantId
        ) { "An authenticated sender in this application and tenant is required" }
        val encoded = json.encodeToString(wait.serializer, value)
        require(encoded.encodeToByteArray().size <= MAX_PAYLOAD_BYTES) { "A signal is limited to 64 KB" }
        val versions = versions
        val delivered = update(id) { record ->
            require(record.workflow == wait.workflowId) {
                "Signal '${wait.name}' belongs to workflow '${wait.workflowId}'"
            }
            val adoption = versions.resolve(record)
            val plan = requireNotNull(versions.select(record, adoption))
            require(plan.node(wait.name) === wait) {
                "The signal belongs to another workflow version"
            }
            val requirement = wait.sender ?: plan.workflow.requirement
            require((wait.sender != null || scope.matches(caller)) &&
                LocalAuthorizer.authorize(caller, requirement) is AuthDecision.Allow
            ) { "This sender may not deliver signal '${wait.name}'" }
            val adopted = record.adopting(adoption)
            val step = adopted.step(wait.name)
            if (record.state.finished || record.cancelRequested || record.state == RunState.Quarantined ||
                record.state == RunState.Compensating || wait.name in adopted.signals || step.state.settled ||
                step.dueAtMillis?.let { it <= now } == true
            ) {
                null
            } else {
                adopted.copy(
                    signals = adopted.signals + (wait.name to encoded),
                    nextWakeAtMillis = if (wake) now else adopted.nextWakeAtMillis,
                )
            }
        }
        if (wake) rearmQuietly()
        return delivered != null
    }

    internal suspend fun cancel(id: String, expectedRevision: Long? = null): RunRecord? = update(id) { record ->
        if (expectedRevision != null && record.revision != expectedRevision) {
            null
        } else if (record.state.finished || record.cancelRequested) {
            null
        } else {
            record.copy(cancelRequested = true, nextWakeAtMillis = now)
        }
    }.also { rearmQuietly() }

    internal suspend fun retry(id: String, expectedRevision: Long, path: String?): RunRecord? {
        val stored = store.get(scope, id) ?: return null
        val activeVersions = versions
        val adoption = activeVersions.resolve(stored)
        val plan = activeVersions.select(stored, adoption) ?: return null
        authorize(
            plan.workflow.operatorRetry
                ?: throw IllegalStateException("Workflow '${plan.id}' does not allow operator retries")
        )
        if (stored.revision != expectedRevision) return null
        if (stored.state !in RETRYABLE_RUNS || stored.steps.values.any {
                it.state == StepState.Running || it.state == StepState.Undoing
            }
        ) return null
        authorizeChildRetries(stored.adopting(adoption), path, activeVersions)
        return update(id) { record ->
            val adopted = record.adopting(adoption)
            when {
                record.revision != expectedRevision -> null
                path != null -> adopted.retryStep(path, now)
                adopted.state in RETRYABLE_RUNS -> adopted.retryRun(now)
                else -> null
            }
        }.also { rearmQuietly() }
    }

    /** Authorize the entire replay before the parent CAS. A stale command must never restart a child. */
    private suspend fun authorizeChildRetries(parent: RunRecord, path: String?, plans: PlanVersions) {
        for ((name, step) in parent.steps) {
            if (step.state == StepState.Succeeded || (path != null && path != name)) continue
            for (child in step.children) {
                val previous = store.get(scope, child.id) ?: continue
                check(previous.parent == parent.id && previous.state.finished)
                val plan = checkNotNull(plans.select(previous, plans.resolve(previous)))
                authorize(checkNotNull(plan.workflow.operatorRetry) {
                    "Workflow '${plan.id}' does not allow operator retries"
                })
                authorizeChildRetries(previous, null, plans)
            }
        }
    }

    internal suspend fun reconcile(id: String, expectedRevision: Long, path: String): RunRecord? {
        val stored = store.get(scope, id) ?: return null
        val activeVersions = versions
        val adoption = activeVersions.resolve(stored)
        val node = activeVersions.select(stored, adoption)?.node(path) as? StepNode<*>
        check(node?.reconcile != null) { "Step '$path' has no reconcile function" }
        return update(id) { record ->
            val adopted = record.adopting(adoption)
            val step = adopted.steps[path]
            if (record.revision != expectedRevision || step?.state != StepState.Unknown) {
                null
            } else {
                adopted.copy(
                    steps =
                    adopted.steps + (
                        path to step.copy(
                            state = StepState.Pending, attempt = 0, reconcile = true,
                            fence = step.fence + 1, dueAtMillis = null, reason = "Operator reconcile"
                        )
                        ),
                    state = RunState.Running, nextWakeAtMillis = now, reason = null
                )
            }
        }.also { rearmQuietly() }
    }

    private suspend fun update(id: String, change: (RunRecord) -> RunRecord?): RunRecord? {
        repeat(MAX_UPDATES) {
            val stored = store.get(scope, id) ?: return null
            val next = change(stored)?.after(stored, now) ?: return null
            if (store.replace(stored, next)) return next
        }
        error("Run '$id' kept changing; try again")
    }

    private suspend fun authorize(requirement: AuthRequirement) {
        val auth = authority(scope)
        require(auth != null && scope.matches(auth)) { "The current authority does not match this Work scope" }
        val decision = LocalAuthorizer.authorize(auth, requirement)
        require(decision is AuthDecision.Allow) { (decision as AuthDecision.Deny).safeMessage }
    }

    private val executor: Executor
        get() = Executor(scope, store, versions, authority, owner, clock) { rearmQuietly() }
}

private suspend fun Work.rearmQuietly() {
    runCatchingCancellable { rearm() }.onFailure { failure ->
        Logger.w("ReaktorWork") { "The run is stored; arming the next wake failed: ${failure.message}" }
    }
}

class Run<O : Any> internal constructor(private val work: Work, val id: String, private val output: Output<O>) {
    val updates: Flow<RunRecord?> get() = work.store.observe(work.scope, id)

    suspend fun record(): RunRecord? = work.store.get(work.scope, id)

    suspend fun result(): O? {
        val run = record()?.takeIf { it.state == RunState.Succeeded } ?: return null
        return work.store.readResult(run, output.name)?.let { json.decodeFromString(output.serializer, it) }
    }

    suspend fun <T : Any> signal(wait: SignalNode<T>, value: T, sender: AuthContext? = null): Boolean =
        work.signal(id, wait, value, sender)

    suspend fun cancel(): Boolean = work.cancel(id) != null
}

class RunConflict(val id: String) : IllegalStateException("Run '$id' already holds different work")

private fun RunRecord.retryStep(path: String, at: Long): RunRecord? {
    val step = steps[path]?.takeIf { it.state in RETRYABLE_STEPS } ?: return null
    return copy(
        steps = steps + (path to step.reset()), state = RunState.Running, parentNotified = false,
        nextWakeAtMillis = at, reason = null,
    )
}

private fun RunRecord.retryRun(at: Long) = copy(
    steps = steps.mapValues { (_, step) -> if (step.state == StepState.Succeeded) step else step.reset() },
    state = RunState.Running, cancelRequested = false, parentNotified = false, nextWakeAtMillis = at, reason = null,
)

private fun StepRecord.reset() = copy(
    state = StepState.Pending, attempt = 0, fence = fence + 1, reconcile = false, undoAttempt = 0,
    leaseOwner = null, leaseUntilMillis = null, dueAtMillis = null, result = null,
    children = emptyList(), childResults = null, leaseDeadlineMillis = null, startedAtMillis = null,
    endedAtMillis = null, checkpoint = null, effectEpoch = effectEpoch + 1,
    reason = "Operator retry",
)

private val RETRYABLE_STEPS = setOf(
    StepState.Failed, StepState.TimedOut, StepState.Unknown, StepState.Cancelled, StepState.Undone, StepState.Skipped,
)
private val RETRYABLE_RUNS = setOf(RunState.Failed, RunState.Blocked, RunState.Quarantined)
private const val MAX_UPDATES = 64
