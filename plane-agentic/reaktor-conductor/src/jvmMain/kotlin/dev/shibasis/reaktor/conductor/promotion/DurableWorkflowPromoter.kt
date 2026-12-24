package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.io.files.DurableFiles
import dev.shibasis.reaktor.io.files.Sync
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Atomic JSON file holding one [PromotionLedger]; equal ledgers always encode to equal bytes. */
class PromotionLedgerFile(private val path: Path) {
    init {
        require(path.isAbsolute && path.fileName.toString().endsWith(".json")) {
            "Ledger path must be an absolute .json"
        }
    }

    fun read(): PromotionLedger {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return PromotionLedger()
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES) {
            "Promotion ledger is not a regular file under ${MAX_BYTES / 1024} KiB"
        }
        return ConductorJson.decodeFromString(PromotionLedger.serializer(), Files.readString(path))
    }

    fun write(ledger: PromotionLedger) {
        val text = ConductorJson.encodeToString(PromotionLedger.serializer(), ledger)
        require(text.encodeToByteArray().size <= MAX_BYTES) { "Promotion ledger exceeds ${MAX_BYTES / 1024} KiB" }
        require(!Files.isSymbolicLink(path)) { "Promotion ledger must not be a symbolic link" }
        DurableFiles.replace(path, text, sync = Sync.File)
    }

    private companion object {
        const val MAX_BYTES: Long = 4L * 1024 * 1024
    }
}

/**
 * [WorkflowPromoter] whose every state change is written to a [PromotionLedgerFile] before the decision
 * is returned. A failed write rolls the in-memory state back to the last durable ledger.
 */
class DurableWorkflowPromoter(
    private val file: PromotionLedgerFile,
    private val policy: PromotionPolicy = PromotionPolicy(),
) {
    private var promoter = WorkflowPromoter(policy, file.read())

    @Synchronized fun phaseOf(workflowKey: String): PromotionPhase? = promoter.phaseOf(workflowKey)

    @Synchronized fun acceptedWorkflow(workflowKey: String): AcceptedWorkflow? = promoter.acceptedWorkflow(workflowKey)

    @Synchronized fun activeWorkflow(workflowKey: String): PromotedWorkflow? = promoter.activeWorkflow(workflowKey)

    @Synchronized fun snapshot(): PromotionLedger = promoter.snapshot()

    fun observe(observation: WorkflowObservation): PromotionDecision = durably { it.observe(observation) }

    fun recordRuntimeDrift(workflowKey: String, reason: String): PromotionDecision =
        durably { it.recordRuntimeDrift(workflowKey, reason) }

    fun accept(workflowKey: String, by: BoardActor, atEpochMillis: Long, expectedDigest: String): PromotionDecision =
        durably { it.accept(workflowKey, by, atEpochMillis, expectedDigest) }

    @Synchronized private fun durably(change: (WorkflowPromoter) -> PromotionDecision): PromotionDecision {
        val before = promoter.snapshot()
        val decision = change(promoter)
        val after = promoter.snapshot()
        if (after != before) {
            try {
                file.write(after)
            } catch (error: Exception) {
                promoter = WorkflowPromoter(policy, before)
                throw error
            }
        }
        return decision
    }
}
