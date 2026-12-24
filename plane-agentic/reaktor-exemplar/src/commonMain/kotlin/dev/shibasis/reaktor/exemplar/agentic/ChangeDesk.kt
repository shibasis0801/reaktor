package dev.shibasis.reaktor.exemplar.agentic

import dev.shibasis.reaktor.actor.ActorKey
import dev.shibasis.reaktor.actor.MachineActor
import dev.shibasis.reaktor.actor.actorKey
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.portgraph.port.consumesAll
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import dev.shibasis.reaktor.tooling.mcp.door.TrustedLocalAgent
import dev.shibasis.reaktor.tooling.operation.Access

val ChangeDeskKey: ActorKey<DeskCommand> = actorKey("change-desk", namespace = "exemplar")

/** A host with no enrolled presence hardware: red-list changes wait for presence, then lapse. */
val NoEnrolledPresence = PresenceVerifier { _, _ -> false }

sealed interface DeskCommand {
    data class Propose(val change: ProposedChange) : DeskCommand
    data class Confirm(val proof: CallerProof) : DeskCommand
}

/** How a proposed change left the desk. */
sealed interface Settlement {
    val changeId: String

    data class Applied(override val changeId: String, val withPresence: Boolean = false) : Settlement
    data class Rejected(override val changeId: String, val finding: String) : Settlement
    data class Lapsed(override val changeId: String) : Settlement
    data class TurnedAway(override val changeId: String, val heldId: String) : Settlement
}

data class DeskLog(
    val inReview: ProposedChange? = null,
    val settlements: List<Settlement> = emptyList(),
) {
    fun closing(settlement: Settlement): DeskLog = DeskLog(inReview = null, settlements = settlements + settlement)
}

/**
 * Runs one agent change at a time through every release [CheckPack], then through the seat's gate.
 *
 * The seat is UX-first: a trusted local agent holds `FullAccess`, so ordinary changes apply
 * without a prompt. A production action on the mandatory red-list still waits for verified
 * hardware presence bound to the change, and lapses when nobody confirms it in time.
 */
class ChangeDesk(
    graph: Graph,
    private val presence: PresenceVerifier,
    private val seat: OperationSeatPolicy = OperationSeatPolicy.forLocal(TrustedLocalAgent.Claude),
) : MachineActor<DeskCommand, RunPhase, DeskLog>(graph, ChangeDeskKey, ChangeRun, initialData = DeskLog()) {
    val packs by consumesAll<CheckPack>(partition = RELEASE_CHECKS)

    override suspend fun receive(message: DeskCommand) {
        when (message) {
            is DeskCommand.Propose -> propose(message.change)
            is DeskCommand.Confirm -> confirm(message.proof)
        }
    }

    override suspend fun onMoved(from: RunPhase, move: Move<RunPhase>, to: RunPhase) {
        val lapsed = data.inReview?.takeIf { move == ChangeRun.lapse } ?: return
        update(data.closing(Settlement.Lapsed(lapsed.id)))
    }

    private suspend fun propose(change: ProposedChange) {
        if (!ChangeRun.isOpen(state, ChangeRun.verify)) return turnAway(change)
        fire(ChangeRun.verify, data.copy(inReview = change))
        val finding = packs.all().firstNotNullOfOrNull { pack -> pack.findingFor(change) }
        if (finding == null) return gate(change)
        fire(ChangeRun.reject, data.closing(Settlement.Rejected(change.id, finding)))
    }

    private suspend fun gate(change: ProposedChange) {
        when (seat.authorize(change.request)) {
            Access.Allowed -> fire(ChangeRun.apply, data.closing(Settlement.Applied(change.id)))
            Access.Ask -> fire(ChangeRun.hold)
            Access.Refused -> fire(ChangeRun.reject, data.closing(Settlement.Rejected(change.id, "seat refused")))
        }
    }

    private suspend fun confirm(proof: CallerProof) {
        val held = data.inReview ?: return
        if (seat.authorize(held.request, proof, presence) != Access.Allowed) return
        fire(ChangeRun.confirm, data.closing(Settlement.Applied(held.id, withPresence = true)))
    }

    private fun turnAway(change: ProposedChange) {
        val held = requireNotNull(data.inReview) { "${ChangeRun.machineName} is busy without a change in review" }
        update(data.copy(settlements = data.settlements + Settlement.TurnedAway(change.id, held.id)))
    }
}
