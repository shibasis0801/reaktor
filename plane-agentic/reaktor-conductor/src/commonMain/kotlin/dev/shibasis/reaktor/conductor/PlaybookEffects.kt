package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.step.StepScope
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.graph.step.input
import dev.shibasis.reaktor.graph.step.step
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.work.Work
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.heartbeat
import dev.shibasis.reaktor.work.execution.WorkScheduler
import dev.shibasis.reaktor.work.graph.PlaybookInvocation
import dev.shibasis.reaktor.work.run.RunLinks
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.store.Admission
import dev.shibasis.reaktor.work.store.JournalBatch
import dev.shibasis.reaktor.work.store.JournalEvent
import dev.shibasis.reaktor.work.store.RunPage
import dev.shibasis.reaktor.work.store.WorkStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import org.koin.dsl.koinApplication
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * Runs each playbook step as a Work run. With a durable [store] the run is admitted before the provider is
 * called and its transcript is the step's output, so a restart reads a finished turn back instead of asking
 * the provider again. A bounded heartbeat renews the step lease until the provider exits, and a run that
 * exists without a retained transcript is never driven twice.
 */
internal data class PlaybookLeaseConfig(
    val clock: Clock = Clock.System,
    val heartbeatInterval: Duration = PlaybookEffects.DefaultHeartbeatInterval,
    val heartbeatWait: suspend (Duration) -> Unit = { delay(it) },
    val owner: String = PlaybookEffects.DefaultOwner,
)

internal data class PlaybookArtifactStore(
    val retain: suspend (workId: String, payload: String) -> String?,
    val read: suspend (ref: String) -> String?,
)

internal class PlaybookEffects(
    private val continuation: suspend (String) -> Int,
    private val claim: suspend (String, String) -> Unit,
    private val handoff: suspend (String, String, Int) -> Unit,
    private val store: WorkStore? = null,
    execution: String = "request",
    private val lease: PlaybookLeaseConfig = PlaybookLeaseConfig(),
    private val artifacts: PlaybookArtifactStore? = null,
) {
    private val authority = AuthContext(
        principal = PrincipalRef("conductor", PrincipalKind.SERVICE),
        appId = "conductor",
        tenantId = tenant(execution),
        audience = "conductor",
        method = AuthMethod.SERVICE_CREDENTIAL,
    )
    private val scope = WorkScope.from("playbook", authority)

    suspend fun <T : Any> run(
        partition: String,
        invocation: PlaybookInvocation,
        effect: Effect,
        serializer: KSerializer<T>,
        body: suspend () -> T,
    ): EffectsResult<T> {
        require(effect in Effects)
        val original = "$partition-${invocation.scope.slot}-${invocation.commitment.slot}-${invocation.attempt}"
        val sequence = continuation(original)
        val id = if (sequence == 0) original else "$original-handoff-$sequence"
        var result: Result<T>? = null
        var leaseLost: CancellationException? = null
        val perform: suspend () -> PlaybookTranscript? = {
            try {
                claim(id, invocation.step.key)
                val produced = body()
                result = Result.success(produced)
                encodeTranscript(id, serializer, produced)
            } catch (cancelled: CancellationException) {
                result = Result.failure(cancelled)
                throw cancelled
            } catch (failure: Exception) {
                result = Result.failure(failure)
                null
            }
        }
        return host(store ?: StepRequestStore(), effect, perform, onLeaseLost = { leaseLost = it }) { work, definition ->
            val prior = work.run(definition, id)
            if (prior.record() != null) {
                val retained = decodeRetained(prior.result(), serializer)
                    ?: throw PlaybookWorkUnreported(setOf(id))
                return@host EffectsResult(id, retained)
            }
            val links = RunLinks(resourceIds = setOf("commitment:${invocation.commitment.slot}"))
            work.start(definition, Unit, id, links)
            val run = work.execute(definition, Unit, id, links)
            val lost = leaseLost
            if (lost != null) {
                throw PlaybookCommitException(
                    runId = id,
                    stepKey = invocation.step.key,
                    commitOutcome = PlaybookCommitOutcome.LeaseLost,
                    participantSucceeded = result?.isSuccess == true,
                    message = "Playbook Work lease was lost before commit for ${invocation.step.key} ($id): ${lost.message ?: "ownership lost"}",
                )
            }
            val value = try {
                result?.getOrThrow()
            } catch (waiting: AgentHandoffRequired) {
                handoff(id, original, sequence)
                throw waiting
            }
            val committed = run.result()
            if (committed == null) {
                val step = run.record()?.steps?.get(definition.output.name)
                val outcome = if (step?.state == StepState.Running || step?.leaseOwner != null) {
                    PlaybookCommitOutcome.LeaseLost
                } else {
                    PlaybookCommitOutcome.CommitRejected
                }
                throw PlaybookCommitException(
                    runId = id,
                    stepKey = invocation.step.key,
                    commitOutcome = outcome,
                    participantSucceeded = value != null,
                    message = buildCommitFailureMessage(id, invocation.step.key, outcome, value != null, step?.reason),
                )
            }
            check(value != null) { "Playbook Work committed without an in-memory value for ${invocation.step.key}" }
            EffectsResult(run.id, value)
        }
    }

    /** True when [id] finished and its transcript (inline or retained artifact) is readable without a provider turn. */
    suspend fun retained(id: String): Boolean {
        val runs = store ?: return false
        return host(runs, Effect.LocalEphemeral, { null }) { work, definition ->
            val transcript = work.run(definition, id).result() ?: return@host false
            transcript.value != null ||
                (transcript.retainedArtifactRef != null && artifacts?.read?.invoke(transcript.retainedArtifactRef) != null)
        }
    }

    /** Read-only inspection of one Work step for historical reconciliation; never starts or modifies work. */
    suspend fun inspect(id: String): PlaybookWorkInspection? {
        val runs = store ?: return null
        val record = runs.get(scope, id) ?: return null
        val step = record.steps["output"]
        val transcript = step?.result?.let {
            runCatching { ConductorJson.decodeFromString(PlaybookTranscript.serializer(), it) }.getOrNull()
        }
        return PlaybookWorkInspection(
            workId = id,
            runState = record.state.name,
            stepState = step?.state?.name,
            leaseOwner = step?.leaseOwner,
            leaseUntilMillis = step?.leaseUntilMillis,
            fence = step?.fence ?: 0L,
            attempt = step?.attempt ?: 0,
            hasInlineTranscript = transcript?.value != null,
            oversizedBytes = transcript?.oversizedBytes,
            retainedArtifactRef = transcript?.retainedArtifactRef,
            reason = step?.reason ?: record.reason,
        )
    }

    private suspend fun <T : Any> encodeTranscript(
        id: String,
        serializer: KSerializer<T>,
        value: T,
    ): PlaybookTranscript {
        val inline = PlaybookTranscript.of(serializer, value)
        if (inline.oversizedBytes == null) return inline
        val encoded = ConductorJson.encodeToString(serializer, value)
        val ref = artifacts?.retain?.invoke(id, encoded)
        return inline.copy(retainedArtifactRef = ref)
    }

    private suspend fun <T : Any> decodeRetained(
        transcript: PlaybookTranscript?,
        serializer: KSerializer<T>,
    ): T? {
        if (transcript == null) return null
        transcript.decode(serializer)?.let { return it }
        val ref = transcript.retainedArtifactRef ?: return null
        val raw = artifacts?.read?.invoke(ref) ?: return null
        return runCatching { ConductorJson.decodeFromString(serializer, raw) }.getOrNull()
    }

    private suspend fun <R> host(
        runs: WorkStore,
        effect: Effect,
        perform: suspend () -> PlaybookTranscript?,
        onLeaseLost: (CancellationException) -> Unit = {},
        block: suspend (Work, EffectWorkflow) -> R,
    ): R {
        val application = koinApplication {}
        try {
            Graph(dependencyAdapter = KoinDependencyAdapter(application)).use { graph ->
                val definition = graph.Node {
                    EffectWorkflow(it, effect, lease.heartbeatInterval, lease.heartbeatWait, onLeaseLost, perform)
                }
                val work = graph.Node {
                    Work(it, scope, runs, WorkScheduler { _, _ -> }, { authority }, lease.owner, lease.clock)
                }
                return block(work, definition)
            }
        } finally {
            application.close()
        }
    }

    private class EffectWorkflow(
        graph: Graph,
        effect: Effect,
        heartbeatInterval: Duration,
        heartbeatWait: suspend (Duration) -> Unit,
        onLeaseLost: (CancellationException) -> Unit,
        perform: suspend () -> PlaybookTranscript?,
    ) : Workflow(graph, "conductor.playbook.step", "Playbook step"), Durable<Unit, PlaybookTranscript> {
        override val input by input<Unit>()
        override val output by step<PlaybookTranscript>(effect, timeout = 365.days) {
            runWithLeaseHeartbeat(heartbeatInterval, heartbeatWait, onLeaseLost) { perform() }
                ?: fail("Playbook step failed")
        }
    }

    companion object {
        val DefaultHeartbeatInterval: Duration = 15.seconds
        const val DefaultOwner: String = "conductor"
        private val Effects = setOf(Effect.LocalEphemeral, Effect.SourceWrite, Effect.LocalArtifactWrite)
        private const val MaxTenant = 200

        internal fun tenant(execution: String): String {
            require(execution.isNotBlank()) { "A playbook execution needs a name" }
            if (execution.length <= MaxTenant) return execution
            var hash = -0x340d631b7bdddcdbL
            for (char in execution) hash = (hash xor char.code.toLong()) * 0x100000001b3L
            return "${execution.take(MaxTenant - 17)}~${hash.toULong().toString(16).padStart(16, '0')}"
        }
    }
}

private suspend fun <R> StepScope.runWithLeaseHeartbeat(
    interval: Duration,
    wait: suspend (Duration) -> Unit,
    onLeaseLost: (CancellationException) -> Unit,
    block: suspend () -> R,
): R = coroutineScope {
    val stepScope = this@runWithLeaseHeartbeat
    val bodyJob = async { block() }
    val heart = launch {
        while (true) {
            wait(interval)
            try {
                stepScope.heartbeat()
            } catch (lost: CancellationException) {
                if (currentCoroutineContext().isActive) {
                    onLeaseLost(lost)
                    bodyJob.cancel(lost)
                }
                throw lost
            }
        }
    }
    try {
        bodyJob.await()
    } finally {
        withContext(NonCancellable) { heart.cancelAndJoin() }
    }
}

private fun buildCommitFailureMessage(
    workId: String,
    stepKey: String,
    outcome: PlaybookCommitOutcome,
    participantSucceeded: Boolean,
    stepReason: String?,
): String {
    val participant = if (participantSucceeded) "participant completed" else "participant did not complete"
    val cause = when (outcome) {
        PlaybookCommitOutcome.LeaseLost -> "step lease expired or ownership changed before durable commit"
        PlaybookCommitOutcome.CommitRejected -> "durable commit did not settle"
        else -> "durable commit failed"
    }
    val extra = stepReason?.takeIf(String::isNotBlank)?.let { " ($it)" }.orEmpty()
    return "Playbook Work $cause for $stepKey ($workId; $participant)$extra. Inspect retained output before retrying."
}

@Serializable
enum class PlaybookCommitOutcome {
    Committed,
    LeaseLost,
    CommitRejected,
    OversizedRetained,
    OversizedDropped,
}

@Serializable
data class PlaybookWorkInspection(
    val workId: String,
    val runState: String,
    val stepState: String? = null,
    val leaseOwner: String? = null,
    val leaseUntilMillis: Long? = null,
    val fence: Long = 0L,
    val attempt: Int = 0,
    val hasInlineTranscript: Boolean = false,
    val oversizedBytes: Int? = null,
    val retainedArtifactRef: String? = null,
    val reason: String? = null,
)

internal class PlaybookCommitException(
    val runId: String,
    val stepKey: String,
    val commitOutcome: PlaybookCommitOutcome,
    val participantSucceeded: Boolean,
    message: String,
) : IllegalStateException(message)

/**
 * A finished step's output. When the serialized value exceeds [RetainedBytes], [value] is dropped whole
 * and [oversizedBytes] (plus an optional [retainedArtifactRef]) records the evidence gap explicitly.
 */
@Serializable
internal data class PlaybookTranscript(
    val value: String? = null,
    val oversizedBytes: Int? = null,
    val retainedArtifactRef: String? = null,
) {
    fun <T> decode(serializer: KSerializer<T>): T? = value?.let { ConductorJson.decodeFromString(serializer, it) }

    companion object {
        const val RetainedBytes = 60_000

        fun <T> of(serializer: KSerializer<T>, value: T, retainedArtifactRef: String? = null): PlaybookTranscript {
            val retained = PlaybookTranscript(ConductorJson.encodeToString(serializer, value))
            val size = ConductorJson.encodeToString(PlaybookTranscript.serializer(), retained).encodeToByteArray().size
            return if (size <= RetainedBytes) {
                retained
            } else {
                PlaybookTranscript(value = null, oversizedBytes = size, retainedArtifactRef = retainedArtifactRef)
            }
        }
    }
}

/** Reads whether a durable playbook run already holds its transcript, for owners deciding on recovery. */
internal suspend fun retainedPlaybookWork(
    store: WorkStore,
    execution: String,
    id: String,
    artifacts: PlaybookArtifactStore? = null,
): Boolean = PlaybookEffects({ 0 }, { _, _ -> }, { _, _, _ -> }, store, execution, artifacts = artifacts).retained(id)

/** Read-only inspection of a durable playbook Work row, without starting or modifying execution. */
internal suspend fun inspectPlaybookWork(
    store: WorkStore,
    execution: String,
    id: String,
): PlaybookWorkInspection? = PlaybookEffects({ 0 }, { _, _ -> }, { _, _, _ -> }, store, execution).inspect(id)

internal data class EffectsResult<T>(val runId: String, val value: T)

internal class PlaybookWorkUnreported(val runIds: Set<String>) :
    IllegalStateException("Inspect the effects of unreported Work runs before starting a new attempt: ${runIds.sorted().joinToString()}")

private class StepRequestStore : WorkStore {
    private val run = MutableStateFlow<RunRecord?>(null)

    override suspend fun admit(record: RunRecord): Admission {
        if (run.compareAndSet(null, record)) return Admission.Accepted(record, existing = false)
        val existing = run.value
        val same = existing != null && existing.scope == record.scope && existing.id == record.id &&
            existing.workflow == record.workflow && existing.input == record.input && existing.parent == record.parent
        return if (same) Admission.Accepted(checkNotNull(existing), existing = true) else Admission.Conflict(record.id)
    }

    override suspend fun get(scope: WorkScope, id: String): RunRecord? =
        run.value?.takeIf { it.scope == scope && it.id == id }

    override suspend fun replace(before: RunRecord, after: RunRecord): Boolean {
        require(after.scope == before.scope && after.id == before.id && after.revision == before.revision + 1)
        return run.compareAndSet(before, after)
    }

    override suspend fun due(scope: WorkScope, nowMillis: Long, limit: Int): List<RunRecord> =
        listOfNotNull(run.value?.takeIf { it.scope == scope && it.open && it.nextWakeAtMillis?.let { at -> at <= nowMillis } == true })
            .take(limit)

    override suspend fun nextWake(scope: WorkScope): Long? =
        run.value?.takeIf { it.scope == scope && it.open }?.nextWakeAtMillis

    override suspend fun page(scope: WorkScope, after: String?, limit: Int, include: (RunRecord) -> Boolean): RunPage =
        RunPage(listOfNotNull(run.value?.takeIf { it.scope == scope && (after == null || it.id > after) && include(it) })
            .take(limit), emptyList(), null)

    override fun observe(scope: WorkScope, id: String) = run.map { it?.takeIf { row -> row.scope == scope && row.id == id } }

    override fun changes(scope: WorkScope) = run.map { }

    override suspend fun history(scope: WorkScope, afterSequence: Long, limit: Int): List<JournalEvent> = emptyList()

    override suspend fun events(scope: WorkScope, consumer: String, limit: Int): JournalBatch =
        error("A playbook request has no retained event journal")

    override suspend fun acknowledge(batch: JournalBatch): Boolean = false
}
