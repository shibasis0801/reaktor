package dev.shibasis.reaktor.conductor.continuity

import dev.shibasis.reaktor.conductor.handoff.HandoffPacket
import dev.shibasis.reaktor.conductor.handoff.HandoffValidation
import dev.shibasis.reaktor.conductor.handoff.OpenRisk
import dev.shibasis.reaktor.conductor.handoff.VerificationReceipt
import dev.shibasis.reaktor.conductor.lane.HarnessLane
import dev.shibasis.reaktor.conductor.lane.HarnessProvider
import dev.shibasis.reaktor.conductor.lane.LanePhase
import dev.shibasis.reaktor.conductor.lane.TranscriptCursor
import kotlinx.serialization.Serializable

@Serializable
enum class PriorTurn {
    Completed,
    Failed,
    Stopped,

    /** The source lost its session mid-turn; whatever it did may already be in the checkout. */
    MayHaveActed,
}

/**
 * Everything the target lane needs to carry the work on, built only from a signed [HandoffPacket] and the source lane.
 * [resumeSession] is the vendor session the target continues in place; null means the target starts a fresh session
 * from this brief alone.
 */
@Serializable
data class ResumeBrief(
    val packetId: String,
    val packetDigest: String,
    val sourceLaneId: String,
    val targetLaneId: String,
    val targetProvider: HarnessProvider,
    val workspaceCommit: String,
    val priorTurn: PriorTurn,
    val priorReason: String? = null,
    val resumeAfter: TranscriptCursor? = null,
    val resumeSession: String? = null,
    val objective: String,
    val allowedPathspecs: List<String>,
    val requiredChecks: List<String>,
    val touchedPathspecs: List<String>,
    val receipts: List<VerificationReceipt>,
    val openRisks: List<OpenRisk>,
) {
    fun render(): String = buildString {
        appendLine("Handoff $packetId from $sourceLaneId (sha256 ${packetDigest.take(DIGEST_PREFIX)})")
        appendLine("Checkout: $workspaceCommit")
        appendLine(priorLine())
        resumeSession?.let { appendLine("Continue vendor session $it past ${resumeAfter?.sequence ?: 0}") }
        appendLine("Objective: $objective")
        appendLine("Allowed paths: ${allowedPathspecs.joinToString(", ")}")
        if (requiredChecks.isNotEmpty()) appendLine("Required checks: ${requiredChecks.joinToString(", ")}")
        appendLine("Touched by $sourceLaneId: ${touchedPathspecs.joinToString(", ")}")
        receipts.forEach { appendLine("Receipt: ${it.command} ${it.verdict} (${it.passedCount}/${it.failedCount})") }
        openRisks.forEach { risk ->
            val mitigation = risk.mitigation.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            appendLine("Risk ${risk.severity}: ${risk.summary}$mitigation")
        }
    }.trimEnd()

    private fun priorLine(): String = when (priorTurn) {
        PriorTurn.Completed -> "Prior turn completed."
        PriorTurn.Failed -> "Prior turn failed: ${priorReason ?: "no reason given"}."
        PriorTurn.Stopped -> "Prior turn was stopped: ${priorReason ?: "no reason given"}."
        PriorTurn.MayHaveActed -> "Prior turn's outcome is unknown (${priorReason ?: "session lost"}); " +
            "it may already have acted. Verify the checkout at $workspaceCommit before repeating any step."
    }
}

private const val DIGEST_PREFIX: Int = 12

sealed interface MigrationPlan {
    /** [source] is settled, [ownership] already moved, and [brief] is what the target receives first. */
    data class Ready(val source: HarnessLane, val ownership: LaneOwnership, val brief: ResumeBrief) : MigrationPlan

    data class Refused(val reasons: List<String>) : MigrationPlan
}

/**
 * Moves a lane's work to another lane through a signed handoff, so only one lane ever acts on it.
 *
 * The source must be settled, lost or paused; a paused source is cancelled by the migration itself. A lost turn is
 * never re-sent: the brief tells the target it may already have acted. The target continues the source's vendor
 * session in place only when it runs the same provider and the session outlives the host; otherwise it starts fresh
 * from the brief.
 */
object ContextMigration {
    fun plan(
        source: HarnessLane,
        target: HarnessLane,
        packet: HandoffPacket,
        ownership: LaneOwnership,
        at: Long,
    ): MigrationPlan {
        val reasons = buildList {
            (packet.validate() as? HandoffValidation.Invalid)?.let { addAll(it.reasons) }
            if (packet.sourceLaneId != source.laneId) {
                add("Packet comes from ${packet.sourceLaneId}, not ${source.laneId}")
            }
            if (packet.targetLaneId != target.laneId) add("Packet is for ${packet.targetLaneId}, not ${target.laneId}")
            if (target.phase != LanePhase.Idle) add("Target ${target.laneId} is ${target.phase}; it must be idle")
            if (!source.isFinished && source.phase != LanePhase.Paused) {
                add("Source ${source.laneId} is ${source.phase}; pause or settle it so only one lane acts")
            }
            LaneOwnership.keysOf(source).firstNotNullOfOrNull { key ->
                ownership.holder(key)?.takeIf { it != source.laneId }?.let { "$key belongs to $it" }
            }?.let { add(it) }
        }
        if (reasons.isNotEmpty()) return MigrationPlan.Refused(reasons)

        val continuity = LaneContinuity.of(source)
        val settled = source.takeIf { it.phase != LanePhase.Paused }
            ?: source.cancel(at, "Handed off to ${target.laneId}")
        val proof = continuity.proof as? DeliveryProof.Observed
        val resumeSession = proof?.address?.takeIf {
            target.provider == source.provider && continuity.boundary.rejoinable &&
                continuity.state !is ContinuityState.Lost
        }
        val moved = if (resumeSession != null) {
            ownership.transfer(source.laneId, target.laneId)
        } else {
            ownership.release(source.laneId)
        }
        val brief = ResumeBrief(
            packetId = packet.packetId,
            packetDigest = packet.signature.digest,
            sourceLaneId = source.laneId,
            targetLaneId = target.laneId,
            targetProvider = target.provider,
            workspaceCommit = packet.workspaceCommit,
            priorTurn = priorTurn(source),
            priorReason = settled.reason,
            resumeAfter = proof?.cursor,
            resumeSession = resumeSession,
            objective = packet.nextStep.objective,
            allowedPathspecs = packet.nextStep.allowedPathspecs,
            requiredChecks = packet.nextStep.requiredChecks,
            touchedPathspecs = packet.touchedPathspecs,
            receipts = packet.receipts,
            openRisks = packet.openRisks,
        )
        return MigrationPlan.Ready(settled, moved, brief)
    }

    private fun priorTurn(source: HarnessLane): PriorTurn = when (source.phase) {
        LanePhase.Completed -> PriorTurn.Completed
        LanePhase.Failed -> PriorTurn.Failed
        LanePhase.OutcomeUnknown -> PriorTurn.MayHaveActed
        else -> PriorTurn.Stopped
    }
}
