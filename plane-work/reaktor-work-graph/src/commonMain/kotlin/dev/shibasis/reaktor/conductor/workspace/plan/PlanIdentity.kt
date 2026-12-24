@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi

object PlanIdentity {
    fun agent(actor: BoardActor): String? = actor.agent ?: actor.takeIf { it.kind == BoardActorKind.Agent }?.session?.let(::native)

    fun history(actor: BoardActor): BoardActor =
        if (actor.agent != null && actor.agent == actor.session?.let(::native)) actor.copy(agent = null) else actor

    @InternalWorkGraphApi fun native(session: String): String? {
        val vendor = nativeVendor(session) ?: return null
        return session.takeIf { BoardRefs.pattern.matches(it) }?.let { "agent:$vendor:${it.substringAfter(':')}" }
    }

    @InternalWorkGraphApi fun nativeVendor(session: String): String? = when (session.substringBefore(':')) {
        "claude" -> "claude"
        "codex" -> "codex"
        "agy" -> "agy"
        else -> null
    }
}
