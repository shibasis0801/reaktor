package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.taskgraph.ActorLabel

object PlanPeople {
    const val Person = "person:"
    const val Agent = "agent:"

    fun ref(actor: BoardActor): String = (if (actor.kind == BoardActorKind.Agent) Agent else Person) + actor.name.trim()

    fun actor(ref: String): BoardActor? = when {
        ref.startsWith(Person) -> ref.removePrefix(Person).trim().takeIf(String::isNotEmpty)?.let { BoardActor(BoardActorKind.Person, it) }
        ref.startsWith(Agent) -> ref.removePrefix(Agent).trim().takeIf(String::isNotEmpty)?.let { BoardActor(BoardActorKind.Agent, it) }
        else -> null
    }

    fun of(item: PlanItem): List<BoardActor> = item.refs.mapNotNull(::actor)

    fun assignee(item: PlanItem, items: Map<String, PlanItem>): String? =
        generateSequence(item) { it.parent?.let(items::get) }.take(items.size)
            .mapNotNull { part -> part.refs.firstOrNull { it.startsWith(Agent) }?.removePrefix(Agent)?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull()

    fun statedName(actor: BoardActor): String? = actor.takeIf {
        it.kind == BoardActorKind.Agent && it.profile != null && !it.profile.startsWith("native-")
    }?.name?.let(ActorLabel::name)

    fun with(item: PlanItem, actor: BoardActor): List<String> = item.refs.filterNot { it == ref(actor) } + ref(actor)

    fun without(item: PlanItem, actor: BoardActor): List<String> = item.refs.filterNot { it == ref(actor) }

    fun everyone(plan: WorkPlan): List<BoardActor> = plan.items.flatMap(::of).distinctBy(::ref)

    fun names(people: List<BoardActor>): String? = people.takeIf { it.isNotEmpty() }
        ?.joinToString(", ") { if (it.kind == BoardActorKind.Agent) "${it.name} (agent)" else it.name }
}
