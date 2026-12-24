package dev.shibasis.reaktor.work.definition

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.spine.AdoptionInput
import dev.shibasis.reaktor.work.spine.AdoptionKind
import dev.shibasis.reaktor.work.spine.WorkSpine
import kotlinx.serialization.Serializable

@Serializable
data class PlanDescriptor(val id: String, val shapeDigest: String, val policyDigest: String)

/** Renames persisted step and signal paths while preserving results, checkpoints and effect identities. */
@Serializable
data class StepMigration(val from: PlanDescriptor, val renames: Map<String, String>) {
    init {
        require(renames.values.toSet().size == renames.size) { "Migration destinations must be unique" }
    }
}

sealed interface Adoption {
    data class Same(val plan: PlanDescriptor) : Adoption
    data class Pinned(val plan: PlanDescriptor) : Adoption
    data class Compatible(val plan: PlanDescriptor) : Adoption
    data class Migrate(val plan: PlanDescriptor, val migration: StepMigration) : Adoption
    data class Quarantine(val reason: String) : Adoption
}

internal class PlanVersions(plans: List<WorkflowPlan>) {
    val byVersion = plans.associateBy { it.descriptor }
    val current = plans.groupBy { it.id }.mapValues { (_, versions) ->
        versions.maxWith(planOrder)
    }

    init {
        require(byVersion.size == plans.size) { "Each workflow version needs a unique descriptor" }
    }

    fun installed(workflow: Durable<*, *>): WorkflowPlan? =
        byVersion.values.firstOrNull { it.workflow === workflow }

    fun pinned(record: RunRecord): WorkflowPlan? =
        if (record.policyDigest == null) {
            byVersion.values.singleOrNull { record.matches(it.descriptor) }
        } else {
            byVersion[PlanDescriptor(record.workflow, record.digest, record.policyDigest)]
        }

    fun resolve(record: RunRecord): Adoption {
        val target = current[record.workflow]
        val exact = pinned(record)
        val inflight = exact == null && hasInflightStep(record)
        val candidate = target?.takeIf { exact == null && !inflight }
        val route = candidate?.let { route(record, it) }
        val migration = route?.migration
        val facts = AdoptionInput(
            workflowInstalled = target != null,
            exactMatchesTarget = exact != null && exact === target,
            exactMatchesPinned = exact != null,
            hasInflightStep = inflight,
            migrationMatchesAndFits = migration != null,
            compatibleMatchesAndFits = route != null && migration == null,
        )
        return when (WorkSpine.select().resolveAdoption(facts)) {
            AdoptionKind.Same -> Adoption.Same(checkNotNull(target).descriptor)
            AdoptionKind.Pinned -> Adoption.Pinned(checkNotNull(exact).descriptor)
            AdoptionKind.Compatible -> Adoption.Compatible(checkNotNull(target).descriptor)
            AdoptionKind.Migrate -> Adoption.Migrate(checkNotNull(target).descriptor, checkNotNull(migration))
            AdoptionKind.Quarantine -> quarantine(record, target, inflight)
        }
    }

    private fun hasInflightStep(record: RunRecord): Boolean =
        record.steps.values.any { it.state == StepState.Undoing || it.state == StepState.Running }

    private fun route(record: RunRecord, target: WorkflowPlan): Route? {
        val plans = byVersion.values.filter { it.id == record.workflow }.sortedWith(planOrder)
        val source = record.sourceDescriptor(plans) ?: return null
        val start = Route(record, null)
        start.to(target, source)?.let { return it }
        val reached = mutableListOf<Pair<WorkflowPlan, Route>>()
        for (plan in plans) {
            val next = start.to(plan, source) ?: reached.asReversed().firstNotNullOfOrNull { (previous, route) ->
                if (previous.version < plan.version) route.to(plan, source) else null
            }
            if (plan === target) return next
            if (next != null) reached += plan to next
        }
        return null
    }

    private fun quarantine(record: RunRecord, target: WorkflowPlan?, inflight: Boolean): Adoption.Quarantine =
        Adoption.Quarantine(
            when {
                target == null -> "Workflow '${record.workflow}' is not installed in this host"
                inflight -> "Workflow '${record.workflow}' has in-flight work under a different definition"
                else -> "Workflow '${record.workflow}' changed after this run started"
            },
        )

    fun select(record: RunRecord, adoption: Adoption): WorkflowPlan? = when (adoption) {
        is Adoption.Same, is Adoption.Pinned -> pinned(record)
        is Adoption.Compatible, is Adoption.Migrate -> current[record.workflow]
        is Adoption.Quarantine -> null
    }
}

private val planOrder = compareBy<WorkflowPlan>({ it.version }, { it.digest }, { it.descriptor.policyDigest })

/** A legacy row without a policy digest must not pick between competing declarations. */
private fun RunRecord.sourceDescriptor(plans: List<WorkflowPlan>): PlanDescriptor? {
    if (policyDigest != null) return PlanDescriptor(workflow, digest, policyDigest)
    return plans.flatMap { plan ->
        listOf(plan.descriptor) + plan.workflow.compatiblePlans + plan.workflow.stepMigrations.map { it.from }
    }.filter { matches(it) }.distinct().singleOrNull()
}

/** Validate every hop before composing its paths. Only the final mapping is persisted, in one CAS. */
private class Route(val record: RunRecord, val migration: StepMigration?) {
    fun to(plan: WorkflowPlan, source: PlanDescriptor): Route? {
        val from = record.policyDigest?.let { PlanDescriptor(record.workflow, record.digest, it) } ?: source
        val edge = plan.workflow.stepMigrations.singleOrNull { it.from == from }
        if (edge == null && from !in plan.workflow.compatiblePlans) return null
        val renames = edge?.renames.orEmpty()
        if (!record.fits(plan, renames)) return null
        val combined = when {
            edge == null -> migration
            migration == null -> StepMigration(source, renames)
            else -> {
                val paths = migration.renames.then(renames)
                if (paths.values.distinct().size != paths.size) return null
                StepMigration(source, paths)
            }
        }
        return Route(record.migrate(plan.descriptor, renames), combined)
    }
}

private fun Map<String, String>.then(next: Map<String, String>): Map<String, String> =
    mapValues { (_, path) -> next[path] ?: path } + next.filterKeys { it !in values && it !in keys }

private fun RunRecord.matches(plan: PlanDescriptor): Boolean =
    workflow == plan.id && digest == plan.shapeDigest && (policyDigest == null || policyDigest == plan.policyDigest)

private fun RunRecord.fits(plan: WorkflowPlan, renames: Map<String, String>): Boolean {
    val mapped = steps.mapKeys { (path, _) -> renames[path] ?: path }
    val deliveries = signals.mapKeys { (path, _) -> renames[path] ?: path }
    val paths = steps.keys + signals.keys
    if (paths.map { renames[it] ?: it }.distinct().size != paths.size) return false
    if (!plan.workflow.input.accepts(input)) return false
    return mapped.all { (path, step) -> plan.node(path)?.accepts(step.result) == true } &&
        deliveries.all { (path, value) -> (plan.node(path) as? SignalNode<*>)?.accepts(value) == true }
}

private fun Output<*>.accepts(encoded: String?): Boolean = try {
    if (encoded != null) json.decodeFromString(serializer, encoded)
    true
} catch (_: IllegalArgumentException) {
    false
}

internal fun RunRecord.adopting(adoption: Adoption): RunRecord = when (adoption) {
    is Adoption.Same, is Adoption.Pinned -> this
    is Adoption.Compatible -> copy(digest = adoption.plan.shapeDigest, policyDigest = adoption.plan.policyDigest)
    is Adoption.Migrate -> migrate(adoption.plan, adoption.migration.renames)
    is Adoption.Quarantine -> copy(state = RunState.Quarantined, nextWakeAtMillis = null, reason = adoption.reason)
}

private fun RunRecord.migrate(plan: PlanDescriptor, renames: Map<String, String>): RunRecord = copy(
    digest = plan.shapeDigest,
    policyDigest = plan.policyDigest,
    steps = steps.entries.associate { (path, step) ->
        val target = renames[path] ?: path
        target to step.copy(
            effectPath = step.effectPath ?: path.takeIf { target != path },
            childResults = step.childResults?.let { it.copy(path = renames[it.path] ?: it.path) },
        )
    },
    signals = signals.mapKeys { (path, _) -> renames[path] ?: path },
)
