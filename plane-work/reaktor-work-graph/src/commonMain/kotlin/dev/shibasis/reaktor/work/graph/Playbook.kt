package dev.shibasis.reaktor.work.graph

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Playbook")
data class Playbook(
    val name: String,
    val actors: Map<String, ActorRole>,
    val steps: List<PlaybookStep>,
    val parameters: Set<String> = emptySet(),
    val cycles: List<PlaybookCycles> = emptyList(),
) {
    internal fun ordered(): List<PlaybookStep> {
        require(name.isNotBlank() && steps.isNotEmpty())
        require(actors.keys.none(String::isBlank) && parameters.none(String::isBlank))
        val index = steps.associateBy(PlaybookStep::key)
        require(index.size == steps.size && index.keys.none(String::isBlank)) { "Playbook step keys must be unique and nonempty" }
        require(cycles.map(PlaybookCycles::name).distinct().size == cycles.size)
        cycles.forEach { require(it.name.isNotBlank() && it.capacity > 0 && it.holder in actors) }
        for (step in steps) {
            require(step.debtor in actors && step.creditor in actors) { "Unknown party on ${step.key}" }
            require(step.action.handler.isNotBlank() && step.signals.none(String::isBlank))
            require(step.observer == null || step.observer in actors)
            require(step.heartbeat > 0 && step.reviewWindow >= 0)
            if (step.action is PlaybookAction.Review || step.action is PlaybookAction.Gate) {
                require(actors[step.creditor] == ActorRole.PERSON && step.creditor != step.debtor) { "A review needs a distinct person as creditor" }
            }
            require(step.cycle == null || cycles.any { it.name == step.cycle && it.holder in setOf(step.debtor, step.creditor) }) {
                "Unknown or inaccessible cycle resource on ${step.key}"
            }
            step.needs?.validate(index)
        }
        val pending = steps.map { it.copy(needs = it.inheritedNeeds(index)) }.toMutableList()
        val ordered = mutableListOf<PlaybookStep>()
        val placed = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            val next = pending.indexOfFirst { step -> step.needs?.references().orEmpty().all { it in placed } }
            require(next != -1) { "Playbook needs contain a cycle; declare a cycle resource for repetition" }
            val step = pending.removeAt(next)
            ordered += step
            placed += step.key
        }
        return ordered
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookStep")
data class PlaybookStep(
    val key: String,
    val action: PlaybookAction,
    val debtor: String,
    val creditor: String,
    val needs: PlaybookNeed? = null,
    val signals: Set<String> = emptySet(),
    val delegate: Boolean = false,
    val heartbeat: Long = NEVER,
    val reviewWindow: Long = NEVER,
    val cycle: String? = null,
    val observer: String? = null,
    val parent: String? = null,
) {
    internal fun inheritedNeeds(index: Map<String, PlaybookStep>): PlaybookNeed? {
        if (parent == null) return needs
        val ancestors = hashSetOf<String>()
        val conditions = mutableListOf<PlaybookNeed>()
        var step: PlaybookStep? = this
        while (step != null) {
            require(ancestors.add(step.key)) { "Parent cycle at $key" }
            step.needs?.let(conditions::add)
            step = step.parent?.let { requireNotNull(index[it]) { "Unknown parent $it" } }
        }
        return conditions.takeIf { it.isNotEmpty() }?.let { PlaybookNeed.All(it) }
    }

    val creditorDecides: Boolean get() = action is PlaybookAction.Review || action is PlaybookAction.Gate || action is PlaybookAction.Decision && action.creditorDecides
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookAction")
sealed interface PlaybookAction {
    val handler: String

    @Serializable
    @SerialName("agent")
    data class Agent(override val handler: String) : PlaybookAction

    @Serializable
    @SerialName("check")
    data class Check(override val handler: String) : PlaybookAction

    @Serializable
    @SerialName("gate")
    data class Gate(override val handler: String) : PlaybookAction

    @Serializable
    @SerialName("decision")
    data class Decision(override val handler: String, val creditorDecides: Boolean = false) : PlaybookAction

    @Serializable
    @SerialName("review")
    data class Review(override val handler: String) : PlaybookAction
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookNeed")
sealed class PlaybookNeed {
    @Serializable
    @SerialName("state")
    data class At(val step: String, val states: Set<State> = setOf(State.DISCHARGED)) : PlaybookNeed()

    @Serializable
    @SerialName("signal")
    data class Signal(val step: String, val name: String) : PlaybookNeed()

    @Serializable
    @SerialName("observed")
    data class Observed(val step: String) : PlaybookNeed()

    @Serializable
    @SerialName("all")
    data class All(val items: List<PlaybookNeed>) : PlaybookNeed()

    @Serializable
    @SerialName("any")
    data class AnyOf(val items: List<PlaybookNeed>) : PlaybookNeed()

    internal fun references(): Set<String> = when (this) {
        is At -> setOf(step)
        is Signal -> setOf(step)
        is Observed -> setOf(step)
        is All -> items.flatMapTo(mutableSetOf()) { it.references() }
        is AnyOf -> items.flatMapTo(mutableSetOf()) { it.references() }
    }

    internal fun validate(steps: Map<String, PlaybookStep>) {
        when (this) {
            is At -> require(step in steps && states.isNotEmpty()) { "Invalid step-state need for $step" }
            is Signal -> require(name in steps[step]?.signals.orEmpty()) { "Unknown signal $step/$name" }
            is Observed -> require(steps[step]?.observer != null) { "No observer on $step" }
            is All -> items.forEach { it.validate(steps) }
            is AnyOf -> items.forEach { it.validate(steps) }
        }
    }

    internal fun query(bindings: Map<String, PlaybookStepBinding>): QueryExpr = when (this) {
        is At -> QueryExpr.CommitmentState(bindings.getValue(step).commitment, states)
        is Signal -> bindings.getValue(step).let {
            playbookAttested(it.signals.getValue(name), ReportBinding(it.commitment))
        }
        is Observed -> bindings.getValue(step).let {
            playbookAttested(requireNotNull(it.observation), ReportBinding(it.commitment, external = true))
        }
        is All -> QueryExpr.All(items.map { it.query(bindings) })
        is AnyOf -> QueryExpr.AnyOf(items.map { it.query(bindings) })
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookCycles")
data class PlaybookCycles(val name: String, val capacity: Long, val holder: String)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookReceipt")
data class PlaybookReceipt(
    val id: String,
    val success: Boolean,
    val data: JsonElement = JsonNull,
    val signals: Set<String> = emptySet(),
    val modality: Modality = Modality.REALISED,
) {
    init { require(id.isNotBlank()) }
}

data class PlaybookInvocation(
    val scope: WorkId,
    val commitment: WorkId,
    val step: PlaybookStep,
    val parameters: Map<String, JsonElement>,
    val attempt: Int,
)

fun interface PlaybookWork {
    suspend fun execute(invocation: PlaybookInvocation): PlaybookReceipt
}

internal fun playbookAttested(id: WorkId, source: ReportBinding = ReportBinding()) =
    QueryExpr.Attested(id, requireFresh = true, report = source)
