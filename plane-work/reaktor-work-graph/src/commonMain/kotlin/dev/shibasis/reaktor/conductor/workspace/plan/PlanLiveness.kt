@file:OptIn(InternalWorkGraphApi::class, InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.facets.PlanRows
import dev.shibasis.reaktor.conductor.workspace.resolvePlanMember
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.LIVE
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.requireAdmitted

internal fun BoardActor.leaseSession(): String? =
    session?.takeIf { kind == BoardActorKind.Agent && principal == it && BoardRefs.pattern.matches(it) }

internal fun PlanLease.renewableBy(session: String, now: Long, window: Long): Boolean =
    by.session == session && (by.principal == null || by.principal == session) && expiresAt - now in 1 until window

internal suspend fun WorkspaceGraph.renewPlanLeases(by: BoardActor, session: String, now: Long, window: Long): Int {
    return editInTransaction { graph ->
        val members = PlanData.memberRows(snapshot).toList()
        val member = members.map { it.second }.resolvePlanMember(by) ?: return@editInTransaction 0
        var renewed = 0
        for ((row, scope, document) in PlanData.documents(snapshot)) {
            val items = document.metadata.items.map { item ->
                val lease = item.lease ?: return@map item
                if (!lease.renewableBy(session, now, window)) return@map item
                val commitment = document.entries.getValue(item.id).commitment
                val owed = snapshot[commitment] as Commits
                if (owed.state !in LIVE || owed.inReview || owed.debtor != member.id) return@map item
                graph.party(member.id, member.grant).heartbeat(commitment, now).requireAdmitted()
                renewed++
                item.copy(lease = lease.copy(expiresAt = now + PlanLease.DurationMillis))
            }
            if (items != document.metadata.items) {
                val writes = PlanRows(graph, scope).renew(row, document, items)
                graph.party(member.id, member.grant).submit(now) {
                    Patch("plan.renew-lease", writes)
                }.requireAdmitted()
            }
        }
        if (renewed > 0 && member.principal == null) {
            val row = members.first { it.second.id == member.id }.first
            val bound = member.copy(principal = by.principal)
            val parent = requireNotNull(PlanData.root(snapshot))
            graph.engine.submit(now) { Patch("plan.bind-principal", mapOf(row to PlanData.member(parent, bound))) }.requireAdmitted()
        }
        renewed
    }
}
