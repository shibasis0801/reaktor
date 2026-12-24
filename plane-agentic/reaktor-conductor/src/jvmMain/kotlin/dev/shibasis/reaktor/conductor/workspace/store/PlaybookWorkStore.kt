package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.PlaybookArtifactStore
import dev.shibasis.reaktor.conductor.PlaybookWorkInspection
import dev.shibasis.reaktor.conductor.ProtocolCheckpoint
import dev.shibasis.reaktor.conductor.inspectPlaybookWork
import dev.shibasis.reaktor.conductor.retainedPlaybookWork
import dev.shibasis.reaktor.conductor.workspace.AgentRunRecord
import dev.shibasis.reaktor.conductor.workspace.AgentRunStatus
import dev.shibasis.reaktor.conductor.workspace.HistoricalRunClassification
import dev.shibasis.reaktor.conductor.workspace.HistoricalRunInventoryItem
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import dev.shibasis.reaktor.work.store.ObjectWorkStore
import dev.shibasis.reaktor.work.store.WorkStore
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Properties

/** The workspace's durable Work for playbook steps: every provider turn is admitted here before it starts. */
internal class PlaybookWorkStore(private val directory: Path) : AutoCloseable {
    private val artifactsDir: Path = directory.resolve("playbook-artifacts")
    private val driver = createCachingSqliteDriver("jdbc:sqlite:${directory.resolve("playbook-work.db")}",
        Properties().apply { put("journal_mode", "WAL"); put("synchronous", "FULL"); put("busy_timeout", "10000") })
    val store: WorkStore = ObjectWorkStore(
        SqliteObjectDatabase(driver, "playbook_work", journalStorePrefix = ObjectWorkStore.JOURNAL_PREFIX),
    )

    fun artifactStore(): PlaybookArtifactStore = PlaybookArtifactStore(
        retain = { workId, payload -> retainArtifact(workId, payload) },
        read = { ref -> readArtifact(ref) },
    )

    fun retainArtifact(workId: String, payload: String): String {
        val safe = safeArtifactName(workId)
        val file = artifactsDir.resolve("$safe.json")
        atomicWrite(file, payload)
        return "playbook-artifact:$safe"
    }

    fun readArtifact(ref: String): String? {
        if (!ref.startsWith("playbook-artifact:")) return null
        val name = ref.removePrefix("playbook-artifact:")
        if (!SafeArtifactPattern.matches(name)) return null
        val file = artifactsDir.resolve("$name.json")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        return runCatching { Files.readString(file) }.getOrNull()
    }

    /** The stage keys of [saved] whose provider turn may have run without a stored transcript. */
    suspend fun uncertain(saved: ProtocolCheckpoint, execution: String): Set<String> {
        val prefix = saved.playbookExecutionPrefix ?: execution
        val artifacts = artifactStore()
        val open = saved.unreportedWork.filterKeys { !retainedPlaybookWork(store, prefix, it, artifacts) }.values.toSet()
        return open + (saved.inFlight - saved.unreportedWork.values.toSet())
    }

    /** Read-only inspection of playbook Work rows for a historical run; never modifies or replays work. */
    suspend fun inspect(execution: String, workIds: Collection<String>): Map<String, PlaybookWorkInspection> =
        buildMap {
            for (id in workIds) {
                inspectPlaybookWork(store, execution, id)?.let { put(id, it) }
            }
        }

    /** Classify one historical run read-only by joining run record, checkpoint, participant state and Work rows. */
    suspend fun classify(
        record: AgentRunRecord,
        checkpoint: ProtocolCheckpoint?,
        isActive: Boolean,
    ): HistoricalRunInventoryItem {
        val prefix = checkpoint?.playbookExecutionPrefix ?: record.id
        val workIds = checkpoint?.unreportedWork?.keys.orEmpty().sorted()
        val inspections = inspect(prefix, workIds)
        val participantStatuses = record.participants.mapValues { it.value.status }
        val anyCompleted = participantStatuses.values.any { it == AgentRunStatus.Completed }
        val anyFailed = participantStatuses.values.any { it == AgentRunStatus.Failed }
        val leaseLossText = record.failure.orEmpty().let {
            "Playbook Work did not produce a result" in it || "lease" in it.lowercase()
        }
        val oversizedInspection = inspections.values.firstOrNull { it.oversizedBytes != null }
        val classification = when {
            isActive || record.status == AgentRunStatus.Running -> HistoricalRunClassification.Active
            oversizedInspection != null && oversizedInspection.retainedArtifactRef != null ->
                HistoricalRunClassification.OversizedOutputRetained
            oversizedInspection != null -> HistoricalRunClassification.OversizedOutputDropped
            leaseLossText && anyCompleted -> HistoricalRunClassification.ParticipantCompletedLeaseLost
            leaseLossText && anyFailed -> HistoricalRunClassification.ParticipantFailedLeaseLost
            workIds.isNotEmpty() || checkpoint?.inFlight?.isNotEmpty() == true ->
                HistoricalRunClassification.UnreportedInFlight
            else -> HistoricalRunClassification.Settled
        }
        val hasOutput = record.output.isNotBlank() || record.participants.values.any { it.output.isNotBlank() }
        val uncertain = record.allowWrites && classification !in setOf(
            HistoricalRunClassification.Settled,
            HistoricalRunClassification.Active,
        )
        return HistoricalRunInventoryItem(
            runId = record.id,
            revision = record.revision,
            attempt = record.attempt,
            status = record.status,
            recovery = record.recovery,
            allowWrites = record.allowWrites,
            classification = classification,
            participantStatuses = participantStatuses,
            hasSavedOutput = hasOutput,
            candidateId = record.candidateId,
            workIds = workIds,
            uncertainEffects = uncertain,
            summary = summaryFor(record, classification, uncertain, inspections),
        )
    }

    override fun close() = driver.close()

    companion object {
        private val SafeArtifactPattern = Regex("[A-Za-z0-9._-]{1,200}")

        internal fun safeArtifactName(workId: String): String {
            val sanitized = workId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(180)
            return sanitized.ifBlank { "work" }
        }

        internal fun applyReconciliation(
            record: AgentRunRecord,
            item: HistoricalRunInventoryItem,
            nowMillis: Long,
        ): AgentRunRecord? {
            require(item.classification != HistoricalRunClassification.Active) {
                "Cannot reconcile an active run; wait for it to settle or stop it first"
            }
            if (item.classification == HistoricalRunClassification.Settled) return null
            val desiredRecovery = AgentRecovery.NeedsReview
            val desiredStop = when (item.classification) {
                HistoricalRunClassification.ParticipantCompletedLeaseLost,
                HistoricalRunClassification.ParticipantFailedLeaseLost,
                -> "lease_lost"
                HistoricalRunClassification.OversizedOutputRetained,
                HistoricalRunClassification.OversizedOutputDropped,
                -> "oversized_output"
                HistoricalRunClassification.UnreportedInFlight -> "unknown_effect"
                HistoricalRunClassification.Active,
                HistoricalRunClassification.Settled,
                -> record.stopReason
            }
            val desiredCommit = when (item.classification) {
                HistoricalRunClassification.ParticipantCompletedLeaseLost,
                HistoricalRunClassification.ParticipantFailedLeaseLost,
                -> "lease_lost"
                HistoricalRunClassification.OversizedOutputRetained -> "oversized_retained"
                HistoricalRunClassification.OversizedOutputDropped -> "oversized_dropped"
                HistoricalRunClassification.UnreportedInFlight -> "uncommitted"
                HistoricalRunClassification.Active,
                HistoricalRunClassification.Settled,
                -> record.commitOutcome
            }
            val preservedOutput = if (record.output.isBlank() &&
                item.classification == HistoricalRunClassification.ParticipantCompletedLeaseLost
            ) {
                record.participants.values.firstOrNull { it.status == AgentRunStatus.Completed && it.output.isNotBlank() }
                    ?.output.orEmpty()
            } else {
                record.output
            }
            if (record.recovery == desiredRecovery &&
                record.recoveryReason == item.summary &&
                record.stopReason == desiredStop &&
                record.commitOutcome == desiredCommit &&
                record.output == preservedOutput
            ) {
                return null
            }
            return record.copy(
                recovery = desiredRecovery,
                recoveryReason = item.summary,
                stopReason = desiredStop,
                commitOutcome = desiredCommit,
                output = preservedOutput,
                revision = record.revision + 1,
                updatedAt = nowMillis,
            )
        }

        private fun summaryFor(
            record: AgentRunRecord,
            classification: HistoricalRunClassification,
            uncertain: Boolean,
            inspections: Map<String, PlaybookWorkInspection>,
        ): String {
            val writeNote = if (uncertain) " Write-enabled run: inspect workspace changes before any retry." else ""
            val workSuffix = inspections.keys.takeIf { it.isNotEmpty() }
                ?.joinToString(prefix = " Work: ", separator = ", ").orEmpty()
            return when (classification) {
                HistoricalRunClassification.Active -> "Run is still active."
                HistoricalRunClassification.Settled -> "Settled (${record.status.name})."
                HistoricalRunClassification.ParticipantCompletedLeaseLost ->
                    "Participant completed, but outer Playbook Work commit lost its lease; reconciled read-only without replay.$writeNote$workSuffix"
                HistoricalRunClassification.ParticipantFailedLeaseLost ->
                    "Participant failed and outer Playbook Work commit lost its lease; reconciled read-only without replay.$writeNote$workSuffix"
                HistoricalRunClassification.OversizedOutputRetained ->
                    "Step output exceeded inline Playbook limit and was retained as an artifact.$writeNote$workSuffix"
                HistoricalRunClassification.OversizedOutputDropped ->
                    "Step output exceeded inline Playbook limit without a retained artifact; inspect native transcript.$writeNote$workSuffix"
                HistoricalRunClassification.UnreportedInFlight ->
                    "Step ended without a durable Playbook transcript; effects are uncertain.$writeNote$workSuffix"
            }
        }
    }
}
