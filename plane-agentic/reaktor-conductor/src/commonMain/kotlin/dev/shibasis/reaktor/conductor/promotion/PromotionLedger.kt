package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.handoff.sha256Hex
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import kotlinx.serialization.Serializable

/** Content address of a promoted workflow: the key, version and step/parameter fingerprint it runs. */
val PromotedWorkflow.contentDigest: String
    get() = sha256Hex("reaktor.conductor.promotion.workflow.v1|$workflowKey|$version|$schemaFingerprint")

/** A person's acceptance of one exact promoted workflow version, pinned by [workflowDigest]. */
@Serializable
data class WorkflowAcceptance(
    val by: BoardActor,
    val acceptedAtEpochMillis: Long,
    val version: Int,
    val workflowDigest: String,
) {
    init {
        require(by.kind == BoardActorKind.Person && by.name.isNotBlank()) { "Only a person accepts a workflow" }
        require(acceptedAtEpochMillis > 0L && version >= 1) { "Acceptance needs a time and a version" }
        require(workflowDigest.matches(HexDigest)) { "workflowDigest must be 64-hex" }
    }

    companion object {
        private val HexDigest = Regex("[a-f0-9]{64}")
    }
}

/**
 * An accepted promoted workflow. It holds no model client: [run] executes the pinned deterministic
 * steps through a plain process runner, so every run costs zero model calls.
 */
data class AcceptedWorkflow(val workflow: PromotedWorkflow, val acceptance: WorkflowAcceptance) {
    init {
        require(acceptance.version == workflow.version && acceptance.workflowDigest == workflow.contentDigest) {
            "Acceptance does not match workflow '${workflow.workflowKey}' v${workflow.version}"
        }
    }

    fun run(
        inputs: Map<String, String>,
        runner: (stepId: String, command: String, args: List<String>) -> StepExecutionReceipt,
    ): WorkflowExecutionOutcome = workflow.execute(inputs, runner)
}

@Serializable
data class PromotionLedgerEntry(
    val workflowKey: String,
    val phase: PromotionPhase,
    val schemaFingerprint: String,
    val verifiedRunIds: List<String>,
    val version: Int,
    val activeWorkflow: PromotedWorkflow? = null,
    val acceptance: WorkflowAcceptance? = null,
) {
    init {
        require(verifiedRunIds.distinct().size == verifiedRunIds.size) { "Duplicate run ids in '$workflowKey'" }
        require(version >= 0) { "Ledger version must not be negative" }
        val promoted = phase == PromotionPhase.Promoted
        require(promoted == (activeWorkflow != null)) { "Only a promoted entry carries an active workflow" }
        activeWorkflow?.let { workflow ->
            require(workflow.workflowKey == workflowKey && workflow.version == version) {
                "Active workflow does not match ledger entry '$workflowKey'"
            }
            require(workflow.schemaFingerprint == schemaFingerprint) { "Active workflow fingerprint drifted" }
        }
        acceptance?.let { accepted ->
            val workflow = requireNotNull(activeWorkflow) { "Acceptance requires an active workflow" }
            AcceptedWorkflow(workflow, accepted)
        }
    }
}

/** Deterministic snapshot of every promotion lane; entries are sorted by key so equal state encodes equally. */
@Serializable
data class PromotionLedger(val entries: List<PromotionLedgerEntry> = emptyList()) {
    init {
        require(entries.map(PromotionLedgerEntry::workflowKey) == entries.map { it.workflowKey }.sorted().distinct()) {
            "Promotion ledger entries must be unique and sorted by workflowKey"
        }
    }
}
