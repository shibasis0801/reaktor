package dev.shibasis.dependeasy.model

import kotlinx.serialization.Serializable

@Serializable
enum class ReleaseStage(val rung: Int, val label: String) {
    Develop(1, "Develop"),
    ReleasePrivate(2, "Release, private"),
    Preview(3, "Preview"),
    ProdInternal(4, "Production, internal"),
    ProdPartial(5, "Production, partial"),
    ProdAll(6, "Production, everyone");

    val requiresOwnerGrant: Boolean get() = rung >= 5
    val previous: ReleaseStage? get() = entries.firstOrNull { it.rung == rung - 1 }
    val next: ReleaseStage? get() = entries.firstOrNull { it.rung == rung + 1 }

    companion object {
        fun fromRung(rung: Int): ReleaseStage =
            requireNotNull(entries.firstOrNull { it.rung == rung }) { "Release rung must be between 1 and 6, got $rung" }
    }
}

@Serializable
enum class ReleaseLadder {
    MobileApp,
    Website,
    Worker,
    Server,
    Library,
    Desktop,
}

@Serializable
enum class TargetKind(val ladder: ReleaseLadder, val usesMonotonicBuildNumber: Boolean = false) {
    MobileApp(ReleaseLadder.MobileApp, usesMonotonicBuildNumber = true),
    WebApp(ReleaseLadder.Website),
    Website(ReleaseLadder.Website),
    WorkerFleet(ReleaseLadder.Worker),
    Server(ReleaseLadder.Server),
    DesktopApp(ReleaseLadder.Desktop, usesMonotonicBuildNumber = true),
    Tool(ReleaseLadder.Desktop),
    Library(ReleaseLadder.Library),
}

@Serializable
sealed interface RolloutStrategy {
    @Serializable
    data class Atomic(val reason: String) : RolloutStrategy {
        init { require(reason.isNotBlank()) { "Atomic rollout requires a non-blank reason" } }
    }

    @Serializable
    data class Gradual(
        val steps: List<Int>,
        val minRequests: Int = 100,
        val minErrors: Int = 5,
        val maxErrorDeltaPoints: Double = 0.5,
        val maxExceptionRatio: Double = 2.0,
        val windowMinutes: Int = 5,
    ) : RolloutStrategy {
        init {
            require(steps.isNotEmpty() && steps.all { it in 1..99 } && steps == steps.sorted().distinct()) {
                "Gradual rollout steps must be strictly increasing percentages between 1 and 99"
            }
            require(minRequests >= 1 && minErrors >= 1 && windowMinutes >= 1)
            require(maxErrorDeltaPoints > 0.0 && maxExceptionRatio > 1.0)
        }
    }
}

@Serializable
enum class MigrationPhase { Expand, Contract }

@Serializable
data class MigrationRef(
    val node: NodeId,
    val version: String,
    val phase: MigrationPhase,
    val deletesUserData: Boolean = false,
    val expandsCandidateId: String? = null,
) {
    init {
        require(version.isNotBlank())
        require(phase == MigrationPhase.Contract || !deletesUserData) { "Expand migrations cannot delete user data" }
    }
}

@Serializable
data class ServiceRequirement(
    val target: String,
    val minCommit: String? = null,
    val minSchemaVersion: String? = null,
    val minStage: ReleaseStage = ReleaseStage.ProdAll,
) {
    init {
        require(target.isNotBlank())
        require(minCommit != null || minSchemaVersion != null) { "Service requirement must specify minCommit or minSchemaVersion" }
    }
}

@Serializable
data class ArtifactDigest(
    val role: String,
    val sha256: String,
    val sizeBytes: Long,
    val vaultKey: String? = null,
) {
    init {
        require(role.isNotBlank())
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "Artifact digest must be 64 lowercase hex characters" }
        require(sizeBytes >= 0)
    }
}

@Serializable
data class ReleaseChannel(
    val product: String,
    val target: String,
    val kind: TargetKind,
    val candidateNode: NodeId? = null,
    val stageNodes: Map<ReleaseStage, NodeId> = emptyMap(),
    val checkNodes: Map<ReleaseStage, List<NodeId>> = emptyMap(),
    val rolloutStrategy: RolloutStrategy = RolloutStrategy.Atomic("Default single-step release"),
    val storeFacingPaths: List<String> = emptyList(),
    val requiresOwnerFromRung4: Boolean = false,
    val externalGroups: List<String> = emptyList(),
    val playTracks: Map<ReleaseStage, String> = emptyMap(),
    val displayName: String? = null,
    val productGroup: String? = null,
    val fleetMembers: List<String> = emptyList(),
) {
    init {
        require(product.isNotBlank() && target.isNotBlank())
    }
}

@Serializable
enum class StageState {
    Locked,
    Blocked,
    Ready,
    Promoting,
    Unknown,
    Soaking,
    AwaitingApproval,
    Approved,
    Halted,
    Rejected,
    Superseded,
    RolledBack,
}

@Serializable
enum class ApprovalMode {
    AutomaticAfterChecks,
    ReleaseApprover,
    OwnerOnly,
}

@Serializable
enum class BuildNumberScope {
    PerTarget,
    PerProduct,
}

@Serializable
data class StageGrant(
    val grantId: String,
    val target: String,
    val stage: ReleaseStage,
    val granted: Boolean,
    val principal: String,
    val reason: String,
    val grantedAtEpochMillis: Long,
) {
    init {
        require(grantId.isNotBlank() && target.isNotBlank() && principal.isNotBlank() && reason.isNotBlank())
        require(stage.requiresOwnerGrant) { "Owner grants apply only to rungs 5 and 6" }
    }
}

@Serializable
enum class GlobalRungSetting {
    Enabled,
    PerTarget,
    Disabled,
}

@Serializable
data class GlobalReleasePolicy(
    val rungSettings: Map<ReleaseStage, GlobalRungSetting> = defaultRungSettings(),
    val approves2To4: ApprovalMode = ApprovalMode.ReleaseApprover,
    val approves5To6: ApprovalMode = ApprovalMode.OwnerOnly,
    val applyApprovalsGlobally: Boolean = false,
    val soakSecondsByStage: Map<ReleaseStage, Long>? = null,
    val useGlobalSettingsOnDrag: Boolean = true,
    val skipDisabledRungsOnDrag: Boolean = true,
    val autoApprovePriorRungsOnDrag: Boolean = true,
    val shortenSoakOnDrag: Boolean = true,
    val updatedBy: String? = null,
    val updatedAtEpochMillis: Long? = null,
    val reason: String? = null,
) {
    fun settingFor(stage: ReleaseStage): GlobalRungSetting =
        rungSettings[stage] ?: defaultRungSetting(stage)

    fun isGloballyDisabled(stage: ReleaseStage): Boolean =
        settingFor(stage) == GlobalRungSetting.Disabled

    fun isGloballyEnabled(stage: ReleaseStage): Boolean =
        settingFor(stage) == GlobalRungSetting.Enabled

    fun isEffectivelyAllowed(stage: ReleaseStage, targetPolicy: ReleasePolicy): Boolean = when (settingFor(stage)) {
        GlobalRungSetting.Disabled -> false
        GlobalRungSetting.Enabled -> true
        GlobalRungSetting.PerTarget -> targetPolicy.isStageAllowed(stage)
    }

    fun effectiveApproves2To4(targetPolicy: ReleasePolicy, useGlobal: Boolean = false): ApprovalMode =
        if (useGlobal || applyApprovalsGlobally) approves2To4 else targetPolicy.approves2To4

    fun effectiveApproves5To6(targetPolicy: ReleasePolicy, useGlobal: Boolean = false): ApprovalMode =
        if (useGlobal || applyApprovalsGlobally) approves5To6 else targetPolicy.approves5To6

    fun effectiveSoakSeconds(stage: ReleaseStage, targetPolicy: ReleasePolicy): Long =
        soakSecondsByStage?.let { it[stage] ?: 0L } ?: (targetPolicy.soakSecondsByStage[stage] ?: 0L)

    companion object {
        fun defaultRungSetting(stage: ReleaseStage): GlobalRungSetting =
            if (stage.requiresOwnerGrant) GlobalRungSetting.PerTarget else GlobalRungSetting.Enabled

        fun defaultRungSettings(): Map<ReleaseStage, GlobalRungSetting> =
            ReleaseStage.entries.associateWith(::defaultRungSetting)
    }
}

@Serializable
data class ReleasePolicy(
    val product: String,
    val target: String,
    val kind: TargetKind,
    val rung5Granted: Boolean = false,
    val rung6Granted: Boolean = false,
    val grant5: StageGrant? = null,
    val grant6: StageGrant? = null,
    val approves2To4: ApprovalMode = ApprovalMode.ReleaseApprover,
    val approves5To6: ApprovalMode = ApprovalMode.OwnerOnly,
    val soakSecondsByStage: Map<ReleaseStage, Long> = defaultSoaks(kind),
    val rolloutStrategy: RolloutStrategy = defaultRolloutStrategy(kind),
    val buildNumberScope: BuildNumberScope = BuildNumberScope.PerTarget,
    val standingAutoApprove5To6: Boolean = false,
) {
    fun isStageAllowed(stage: ReleaseStage): Boolean = when (stage) {
        ReleaseStage.Develop, ReleaseStage.ReleasePrivate, ReleaseStage.Preview, ReleaseStage.ProdInternal -> true
        ReleaseStage.ProdPartial -> rung5Granted
        ReleaseStage.ProdAll -> rung6Granted
    }

    fun activeGrant(stage: ReleaseStage): StageGrant? = when (stage) {
        ReleaseStage.ProdPartial -> grant5?.takeIf { it.granted && rung5Granted }
        ReleaseStage.ProdAll -> grant6?.takeIf { it.granted && rung6Granted }
        else -> null
    }

    companion object {
        fun defaultSoaks(kind: TargetKind): Map<ReleaseStage, Long> = when (kind.ladder) {
            ReleaseLadder.MobileApp -> mapOf(
                ReleaseStage.ReleasePrivate to 1_800L,
                ReleaseStage.Preview to 86_400L,
                ReleaseStage.ProdInternal to 86_400L,
                ReleaseStage.ProdPartial to 259_200L,
            )
            ReleaseLadder.Website, ReleaseLadder.Worker, ReleaseLadder.Server -> mapOf(
                ReleaseStage.Preview to 300L,
                ReleaseStage.ProdInternal to 60L,
                ReleaseStage.ProdPartial to 300L,
            )
            ReleaseLadder.Library, ReleaseLadder.Desktop -> mapOf(
                ReleaseStage.Preview to 3_600L,
                ReleaseStage.ProdInternal to 3_600L,
                ReleaseStage.ProdPartial to 86_400L,
            )
        }

        fun defaultRolloutStrategy(kind: TargetKind): RolloutStrategy = when (kind.ladder) {
            ReleaseLadder.Website -> RolloutStrategy.Gradual(steps = listOf(10, 50))
            ReleaseLadder.Worker -> RolloutStrategy.Gradual(steps = listOf(5, 25, 50))
            ReleaseLadder.Server -> RolloutStrategy.Gradual(steps = listOf(10, 50))
            else -> RolloutStrategy.Atomic("Discrete promotion for ${kind.name}")
        }
    }
}

@Serializable
data class Candidate(
    val id: String,
    val product: String,
    val target: String,
    val kind: TargetKind,
    val version: String,
    val buildNumber: Int? = null,
    val commitSha: String,
    val artifacts: Map<String, ArtifactDigest>,
    val migrations: List<MigrationRef> = emptyList(),
    val requires: List<ServiceRequirement> = emptyList(),
    val storeFacingChanged: Boolean = false,
    val unverifiedStoreFloor: Boolean = false,
    val createdAtEpochMillis: Long,
) {
    init {
        require(id.isNotBlank() && product.isNotBlank() && target.isNotBlank() && version.isNotBlank())
        require(commitSha.matches(Regex("[0-9a-f]{7,40}"))) { "Candidate commit must be a lowercase hex Git SHA" }
        require(buildNumber == null || buildNumber > 0) { "Build number must be positive" }
        require(artifacts.isNotEmpty()) { "Candidate must bind at least one artifact digest" }
    }

    val digestMap: Map<String, String> get() = artifacts.mapValues { it.value.sha256 }.toSortedMap()

    val hasDestructiveContractMigration: Boolean
        get() = migrations.any { it.phase == MigrationPhase.Contract && it.deletesUserData }

    val hasContractMigration: Boolean
        get() = migrations.any { it.phase == MigrationPhase.Contract }
}

@Serializable
data class CheckEvidence(
    val name: String,
    val passed: Boolean,
    val detail: String,
    val observedAtEpochMillis: Long,
)

@Serializable
data class StageApproval(
    val approvalId: String,
    val principal: String,
    val approved: Boolean,
    val reason: String? = null,
    val shortenedSoakReason: String? = null,
    val candidateDigests: Map<String, String>,
    val decidedAtEpochMillis: Long,
)

@Serializable
data class StageRecord(
    val candidateId: String,
    val stage: ReleaseStage,
    val state: StageState,
    val runId: String? = null,
    val ticketId: String? = null,
    val remoteVersion: String? = null,
    val rollbackTarget: String? = null,
    val currentPercent: Int? = null,
    val checks: List<CheckEvidence> = emptyList(),
    val soakStartedAtEpochMillis: Long? = null,
    val soakDurationSeconds: Long = 0,
    val shortenedReason: String? = null,
    val approval: StageApproval? = null,
    val haltReason: String? = null,
    val updatedAtEpochMillis: Long,
) {
    fun soakRemainingSeconds(nowEpochMillis: Long): Long {
        if (soakDurationSeconds <= 0L || shortenedReason != null) return 0L
        val started = soakStartedAtEpochMillis ?: return soakDurationSeconds
        val elapsed = ((nowEpochMillis - started) / 1000L).coerceAtLeast(0L)
        return (soakDurationSeconds - elapsed).coerceAtLeast(0L)
    }
}

@Serializable
data class ReleaseTicket(
    val ticketId: String,
    val candidateId: String,
    val product: String,
    val target: String,
    val fromStage: ReleaseStage? = null,
    val toStage: ReleaseStage,
    val stepPercent: Int? = null,
    val runnerNode: String,
    val planDigest: String,
    val artifactDigests: Map<String, String>,
    val approverPrincipal: String,
    val grantId: String? = null,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val signature: String = "",
) {
    init {
        require(ticketId.isNotBlank() && candidateId.isNotBlank() && runnerNode.isNotBlank() && planDigest.isNotBlank())
        require(listOf(ticketId, candidateId, product, target, runnerNode, planDigest, approverPrincipal, grantId.orEmpty())
            .all { value -> value.none(Char::isISOControl) }) {
            "ReleaseTicket identifier fields cannot contain control characters"
        }
        require(artifactDigests.isNotEmpty() && artifactDigests.keys.all { key -> key.isNotBlank() && key.none(Char::isISOControl) })
        require(artifactDigests.values.all { it.matches(Regex("[0-9a-f]{64}")) })
        require(expiresAtEpochMillis > issuedAtEpochMillis)
        require(stepPercent == null || stepPercent in 0..100)
    }

    /** Deterministic canonical length-prefixed payload signed by Ed25519 (excludes [signature]). */
    fun signingPayload(): String {
        val parts = buildList {
            add("v2")
            add(ticketId)
            add(candidateId)
            add(product)
            add(target)
            add(fromStage?.name.orEmpty())
            add(toStage.name)
            add(stepPercent?.toString().orEmpty())
            add(runnerNode)
            add(planDigest)
            add(artifactDigests.size.toString())
            artifactDigests.toSortedMap().forEach { (role, digest) ->
                add(role)
                add(digest)
            }
            add(approverPrincipal)
            add(grantId.orEmpty())
            add(issuedAtEpochMillis.toString())
            add(expiresAtEpochMillis.toString())
        }
        return encodeCanonicalParts(parts)
    }
}

@Serializable
enum class ReleaseTruth {
    Observed,
    Recorded,
    Unavailable,
}

@Serializable
enum class DriftKind {
    OutOfBandRelease,
    MissingPrerequisite,
    StaleLedger,
    SplitMismatch,
    SchemaDrift,
}

@Serializable
data class DriftFinding(
    val target: String,
    val stage: ReleaseStage,
    val kind: DriftKind,
    val detail: String,
    val expectedVersion: String? = null,
    val observedVersion: String? = null,
    val observedAtEpochMillis: Long,
)

@Serializable
data class ObservedStageState(
    val target: String,
    val stage: ReleaseStage,
    val truth: ReleaseTruth,
    val source: String,
    val observedVersion: String? = null,
    val observedCommit: String? = null,
    val observedSchemaVersion: String? = null,
    val observedPercent: Int? = null,
    val storeStatus: String? = null,
    val detail: String? = null,
    val observedAtEpochMillis: Long,
    val state: StageState? = null,
    val link: String? = null,
)

@Serializable
data class ReleaseSighting(
    val stage: ReleaseStage,
    val status: String,
    val state: StageState,
    val atEpochMillis: Long? = null,
    val detail: String? = null,
    val percent: Int? = null,
    val link: String? = null,
)

@Serializable
data class ReleaseVersion(
    val label: String,
    val buildNumber: Int? = null,
    val commitSha: String? = null,
    val builtAtEpochMillis: Long? = null,
    val sizeBytes: Long? = null,
    val artifactPath: String? = null,
    val sightings: List<ReleaseSighting> = emptyList(),
)

@Serializable
data class ReleaseAttention(
    val target: String,
    val stage: ReleaseStage,
    val title: String,
    val detail: String,
    val version: String? = null,
    val actionLabel: String? = null,
    val link: String? = null,
    val ownerOnly: Boolean = false,
)

@Serializable
data class ReleaseSource(
    val id: String,
    val label: String,
    val ok: Boolean,
    val detail: String,
    val readAtEpochMillis: Long,
)

@Serializable
data class GateLineItem(
    val check: String,
    val passed: Boolean,
    val detail: String,
)

@Serializable
enum class ReadinessStatus {
    Passed,
    Missing,
    Pending,
}

@Serializable
data class ReadinessCheckItem(
    val id: String,
    val label: String,
    val status: ReadinessStatus,
    val detail: String = "",
    val linkUrl: String? = null,
)

@Serializable
data class StageHistoryItem(
    val seq: Long,
    val type: String,
    val summary: String,
    val principal: String,
    val occurredAtEpochMillis: Long,
    val target: String? = null,
    val stage: ReleaseStage? = null,
    val candidateId: String? = null,
)

@Serializable
data class CandidateStageSummary(
    val stage: ReleaseStage,
    val state: StageState,
    val detail: String? = null,
    val currentPercent: Int? = null,
    val hasDrift: Boolean = false,
    val canPromoteHere: Boolean = false,
)

@Serializable
data class CandidateLadderRow(
    val candidateId: String,
    val version: String,
    val buildNumber: Int? = null,
    val commitSha: String,
    val createdAtEpochMillis: Long,
    val artifactDigests: Map<String, String> = emptyMap(),
    val stages: List<CandidateStageSummary> = emptyList(),
)

@Serializable
data class ReleasePlanPreview(
    val candidateId: String,
    val product: String,
    val target: String,
    val fromStage: ReleaseStage?,
    val toStage: ReleaseStage,
    val stepPercent: Int? = null,
    val runnerNode: String,
    val dispatchOperation: String,
    val allowed: Boolean,
    val requiresOwner: Boolean,
    val requiresPerson: Boolean,
    val gateChecks: List<GateLineItem>,
    val actions: List<String>,
    val rollbackSummary: String,
    val rollbackTarget: String? = null,
    val artifactDigests: Map<String, String>,
    val planDigest: String,
    val expectedRevision: Long,
    val supportsReleaseNotes: Boolean = false,
    val defaultReleaseNotes: String = "",
    val confirmButtonLabel: String = "",
)

@Serializable
data class ReleaseEvent(
    val seq: Long,
    val eventId: String,
    val prevDigest: String,
    val type: String,
    val payload: String,
    val principal: String,
    val occurredAtEpochMillis: Long,
    val signature: String? = null,
) {
    init {
        require(listOf(eventId, prevDigest, type, principal).all { it.none(Char::isISOControl) }) {
            "ReleaseEvent header fields cannot contain control characters"
        }
    }

    fun eventDigest(): String = BuildModelReader.digest(
        encodeCanonicalParts(listOf(seq.toString(), eventId, prevDigest, type, payload, principal, occurredAtEpochMillis.toString())),
    )
}

internal fun encodeCanonicalParts(parts: List<String>): String =
    parts.joinToString("") { value -> "${value.length}:$value;" }

@Serializable
data class ReleaseMatrixCell(
    val stage: ReleaseStage,
    val state: StageState,
    val candidateId: String? = null,
    val version: String? = null,
    val detail: String? = null,
    val truth: ReleaseTruth,
    val observedAtEpochMillis: Long? = null,
    val drift: DriftFinding? = null,
    val needsHuman: Boolean = false,
    val needsOwner: Boolean = false,
    val currentPercent: Int? = null,
    val commitSha: String? = null,
    val artifactDigests: Map<String, String> = emptyMap(),
    val checks: List<CheckEvidence> = emptyList(),
    val soakRemainingSeconds: Long? = null,
    val shortenedSoakReason: String? = null,
    val approvalPrincipal: String? = null,
    val approvalAtEpochMillis: Long? = null,
    val nextStageHint: String? = null,
    val blockedActionReason: String? = null,
    val telemetry: RolloutTelemetrySample? = null,
    val baselineVersion: String? = null,
    val history: List<StageHistoryItem> = emptyList(),
    val link: String? = null,
    val note: String? = null,
    val globallyDisabled: Boolean = false,
)

@Serializable
data class ReleaseMatrixRow(
    val product: String,
    val target: String,
    val kind: TargetKind,
    val rung5Granted: Boolean,
    val rung6Granted: Boolean,
    val cells: List<ReleaseMatrixCell>,
    val displayName: String = "",
    val productGroup: String = "",
    val policy: ReleasePolicy? = null,
    val fleetSize: Int? = null,
    val fleetMembers: List<String> = emptyList(),
    val candidates: List<CandidateLadderRow> = emptyList(),
    val readiness: List<ReadinessCheckItem> = emptyList(),
    val versions: List<ReleaseVersion> = emptyList(),
)

@Serializable
data class ReleaseMatrix(
    val revision: Long,
    val generatedAtEpochMillis: Long,
    val rows: List<ReleaseMatrixRow>,
    val drifts: List<DriftFinding>,
    val needsMeCount: Int,
    val lastReconciledAtEpochMillis: Long? = null,
    val recentEvents: List<StageHistoryItem> = emptyList(),
    val attention: List<ReleaseAttention> = emptyList(),
    val sources: List<ReleaseSource> = emptyList(),
    val globalPolicy: GlobalReleasePolicy = GlobalReleasePolicy(),
)

@Serializable
data class RolloutTelemetrySample(
    val baselineRequests: Int,
    val candidateRequests: Int,
    val baselineErrorRatePercent: Double,
    val candidateErrorRatePercent: Double,
    val baselineExceptions: Int,
    val candidateExceptions: Int,
    val baselineP95LatencyMs: Double? = null,
    val candidateP95LatencyMs: Double? = null,
    val baselineCpuP95Ms: Double? = null,
    val candidateCpuP95Ms: Double? = null,
    val observedAtEpochMillis: Long,
)

@Serializable
enum class RolloutVerdictKind {
    Healthy,
    InsufficientTraffic,
    StaleTelemetry,
    AutoHalt,
}

@Serializable
data class RolloutVerdict(
    val kind: RolloutVerdictKind,
    val reason: String,
)

object RolloutHealthEvaluator {
    fun evaluate(
        strategy: RolloutStrategy.Gradual,
        sample: RolloutTelemetrySample?,
        nowEpochMillis: Long,
        maxTelemetryAgeMillis: Long = 180_000L,
    ): RolloutVerdict {
        if (sample == null) return RolloutVerdict(RolloutVerdictKind.StaleTelemetry, "No telemetry sample available; holding rollout")
        if (nowEpochMillis - sample.observedAtEpochMillis > maxTelemetryAgeMillis) {
            return RolloutVerdict(RolloutVerdictKind.StaleTelemetry, "Telemetry sample is stale; holding rollout")
        }
        val candidateErrors = kotlin.math.round((sample.candidateErrorRatePercent / 100.0) * sample.candidateRequests).toInt()
        if (sample.candidateRequests < strategy.minRequests && candidateErrors < strategy.minErrors && sample.candidateExceptions < strategy.minErrors) {
            return RolloutVerdict(
                RolloutVerdictKind.InsufficientTraffic,
                "Below minimum sample floor (${sample.candidateRequests}/${strategy.minRequests} requests, $candidateErrors/${strategy.minErrors} errors)",
            )
        }
        val delta = sample.candidateErrorRatePercent - sample.baselineErrorRatePercent
        if (delta > strategy.maxErrorDeltaPoints && candidateErrors >= strategy.minErrors) {
            return RolloutVerdict(
                RolloutVerdictKind.AutoHalt,
                "5xx error rate exceeded baseline by ${"%.2f".format(delta)} points (limit ${strategy.maxErrorDeltaPoints}, errors=$candidateErrors)",
            )
        }
        val baselineExceptionRate = if (sample.baselineRequests > 0) sample.baselineExceptions.toDouble() / sample.baselineRequests else 0.0
        val candidateExceptionRate = if (sample.candidateRequests > 0) sample.candidateExceptions.toDouble() / sample.candidateRequests else 0.0
        if (sample.candidateExceptions >= strategy.minErrors && baselineExceptionRate > 0.0 && candidateExceptionRate > baselineExceptionRate * strategy.maxExceptionRatio) {
            return RolloutVerdict(
                RolloutVerdictKind.AutoHalt,
                "Exception rate ${"%.2f".format(candidateExceptionRate / baselineExceptionRate)}x baseline (limit ${strategy.maxExceptionRatio}x)",
            )
        }
        if (sample.candidateExceptions >= strategy.minErrors && baselineExceptionRate == 0.0) {
            return RolloutVerdict(
                RolloutVerdictKind.AutoHalt,
                "Candidate recorded ${sample.candidateExceptions} exceptions against zero baseline exceptions",
            )
        }
        return RolloutVerdict(RolloutVerdictKind.Healthy, "Candidate within error and exception margins")
    }
}
