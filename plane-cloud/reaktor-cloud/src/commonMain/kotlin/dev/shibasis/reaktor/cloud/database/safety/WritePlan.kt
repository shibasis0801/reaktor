package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.core.digest.Sha256

import kotlinx.serialization.Serializable

@Serializable
enum class StatementClass {
    ReadOnly,
    SingleRowDml,
    BoundedBatchDml,
    UnboundedDml,
    SchemaDdl,
    DestructiveDdl,
    Administrative,
    ClickHouseMutation,
    GraphWrite,
    Unknown,
}

@Serializable
enum class LockSeverity {
    None,
    RowLevel,
    TableShare,
    TableExclusive,
    DatabaseExclusive,
    NonTransactional,
}

@Serializable
enum class DataMaskingMode {
    Live,
    Masked,
}

/**
 * Copy-on-Write agent branch scope (`branch:<id>`, [DataMaskingMode.Masked], max 24h TTL).
 * Plans created against a CoW branch MUST NEVER be replayed onto a live/production store.
 */
@Serializable
data class CopyOnWriteBranchScope(
    val branchId: String,
    val masking: DataMaskingMode = DataMaskingMode.Masked,
    val createdAtEpochMillis: Long,
    val ttlMillis: Long = MAX_TTL_MILLIS,
) {
    init {
        require(Regex("branch:[A-Za-z0-9][A-Za-z0-9._-]{0,63}").matches(branchId)) {
            "branchId must use canonical 'branch:<id>' format"
        }
        require(masking == DataMaskingMode.Masked) { "A rehearsal cannot expose live data" }
        require(ttlMillis in 1L..MAX_TTL_MILLIS) {
            "CoW branch TTL must be between 1ms and 24h ($MAX_TTL_MILLIS ms)"
        }
        require(createdAtEpochMillis <= Long.MAX_VALUE - ttlMillis) { "Branch expiry overflow" }
    }

    val expiresAtEpochMillis: Long get() = createdAtEpochMillis + ttlMillis

    fun isExpired(nowMillis: Long): Boolean = nowMillis >= expiresAtEpochMillis

    companion object {
        const val MAX_TTL_MILLIS: Long = 24L * 60L * 60L * 1000L

        fun maskedAgentBranch(
            id: String,
            createdAtEpochMillis: Long,
            ttlMillis: Long = MAX_TTL_MILLIS,
        ): CopyOnWriteBranchScope {
            val normalized = if (id.startsWith("branch:")) id else "branch:$id"
            return CopyOnWriteBranchScope(
                branchId = normalized,
                masking = DataMaskingMode.Masked,
                createdAtEpochMillis = createdAtEpochMillis,
                ttlMillis = ttlMillis,
            )
        }
    }
}

@Serializable
data class ImpactEstimate(
    val estimatedRows: Long,
    val lockSeverity: LockSeverity,
    val estimatedDurationMillis: Long,
) {
    init {
        require(estimatedRows >= 0L) { "estimatedRows must be non-negative" }
        require(estimatedDurationMillis >= 0L) { "estimatedDurationMillis must be non-negative" }
    }
}

@Serializable
data class BeforeImageDigest(
    val sha256Hex: String,
    val capturedRows: Int,
    val maxCappedRows: Int = DEFAULT_MAX_ROWS,
    val byteSize: Int,
    val maxCappedBytes: Int = DEFAULT_MAX_BYTES,
    val truncated: Boolean,
) {
    init {
        require(sha256Hex.length == 64) { "Before-image digest must be 64-hex SHA-256" }
        require(capturedRows in 0..maxCappedRows) { "capturedRows exceeds before-image cap" }
        require(byteSize in 0..maxCappedBytes) { "byteSize exceeds before-image cap" }
    }

    companion object {
        const val DEFAULT_MAX_ROWS: Int = 100
        const val DEFAULT_MAX_BYTES: Int = 65_536

        fun capture(
            rows: List<String>,
            maxRows: Int = DEFAULT_MAX_ROWS,
            maxBytes: Int = DEFAULT_MAX_BYTES,
        ): BeforeImageDigest {
            val buffer = StringBuilder()
            var count = 0
            var bytes = 0
            var truncated = false
            for (row in rows) {
                val encodedSize = (row + "\n").encodeToByteArray().size
                if (count >= maxRows || bytes + encodedSize > maxBytes) {
                    truncated = true
                    break
                }
                buffer.append(row).append('\n')
                bytes += encodedSize
                count++
            }
            val digest = PlanSha256.digestHex(buffer.toString().encodeToByteArray())
            return BeforeImageDigest(
                sha256Hex = digest,
                capturedRows = count,
                maxCappedRows = maxRows,
                byteSize = bytes,
                maxCappedBytes = maxBytes,
                truncated = truncated,
            )
        }
    }
}

@Serializable
data class RecoveryPoint(
    val kind: String,
    val reference: String,
    val supportsTransactionalRollback: Boolean,
    val notes: String = "",
) {
    init {
        require(kind.isNotBlank()) { "RecoveryPoint kind must not be blank" }
        require(reference.isNotBlank()) { "RecoveryPoint reference must not be blank" }
    }
}

@Serializable
data class DryRunEvidence(
    val engineExplainDigest: String,
    val verifiedAtEpochMillis: Long,
    val rollbackVerified: Boolean,
    val summary: String,
) {
    init {
        require(engineExplainDigest.isNotBlank()) { "engineExplainDigest must not be blank" }
    }
}

sealed interface PlanVerification {
    data object Valid : PlanVerification
    data class Rejected(val code: String, val detail: String) : PlanVerification
}

/**
 * WritePlan v2: SHA-256 tamper-evident binding of statement class, engine-side classification,
 * row/lock/duration estimate, capped before-image digest, recovery point, dry-run evidence,
 * optional CoW branch scope, and hard 15-minute expiry.
 */
@Serializable
data class WritePlan(
    val version: Int = VERSION,
    val planId: String,
    val engine: StoreEngine,
    val targetStore: StoreRef,
    val branchScope: CopyOnWriteBranchScope? = null,
    val normalizedStatement: String,
    val statementClass: StatementClass,
    val engineClassification: String,
    val impactEstimate: ImpactEstimate,
    val beforeImage: BeforeImageDigest,
    val recoveryPoint: RecoveryPoint,
    val dryRunEvidence: DryRunEvidence,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val bindingDigest: String,
) {
    fun computeBindingDigest(): String {
        val branchDigest = listOf(
            branchScope?.branchId.orEmpty(),
            branchScope?.masking?.name.orEmpty(),
            (branchScope?.expiresAtEpochMillis ?: 0L).toString(),
        ).joinToString(":")
        val branchWindow = branchScope?.let { ":${it.createdAtEpochMillis}:${it.ttlMillis}" }.orEmpty()
        val impactDigest = listOf(
            impactEstimate.estimatedRows,
            impactEstimate.lockSeverity.name,
            impactEstimate.estimatedDurationMillis,
        ).joinToString(":")
        val beforeDigest =
            "${beforeImage.sha256Hex}:${beforeImage.capturedRows}:${beforeImage.byteSize}:${beforeImage.truncated}"
        val dryRunDigest = listOf(
            dryRunEvidence.engineExplainDigest,
            dryRunEvidence.verifiedAtEpochMillis,
            dryRunEvidence.rollbackVerified,
        ).joinToString(":")
        val canonical = listOf(
            "v=$version",
            "id=$planId",
            "engine=${engine.name}",
            "store=${targetStore.capabilityPath}",
            "branch=$branchDigest$branchWindow",
            "stmt=$normalizedStatement",
            "class=${statementClass.name}",
            "engineClass=$engineClassification",
            "impact=$impactDigest",
            "before=$beforeDigest",
            "recovery=${recoveryPoint.kind}:${recoveryPoint.reference}:${recoveryPoint.supportsTransactionalRollback}",
            "dryrun=$dryRunDigest",
            "window=$createdAtEpochMillis:$expiresAtEpochMillis",
        ).joinToString("\n")
        return PlanSha256.digestHex(canonical.encodeToByteArray())
    }

    fun verifyForApply(
        statement: String,
        applyTarget: StoreRef,
        nowMillis: Long,
    ): PlanVerification {
        if (version != VERSION) {
            return PlanVerification.Rejected("unsupported_version", "Expected WritePlan v$VERSION, got v$version")
        }
        val ttl = expiresAtEpochMillis - createdAtEpochMillis
        if (ttl <= 0L || ttl > MAX_EXPIRY_MILLIS) {
            return PlanVerification.Rejected("invalid_expiry_window", "WritePlan TTL must be within 15 minutes")
        }
        if (nowMillis > expiresAtEpochMillis) {
            return PlanVerification.Rejected("plan_expired", "WritePlan expired at $expiresAtEpochMillis")
        }
        if (bindingDigest != computeBindingDigest()) {
            return PlanVerification.Rejected("digest_drift", "WritePlan SHA-256 binding digest does not match contents")
        }
        if (statement.trim() != normalizedStatement) {
            return PlanVerification.Rejected("statement_drift", "Statement differs from planned normalizedStatement")
        }
        branchRefusal(applyTarget, nowMillis)?.let { return it }
        if (applyTarget != targetStore) {
            return PlanVerification.Rejected(
                "store_drift",
                "Apply target ${applyTarget.capabilityPath} differs from planned ${targetStore.capabilityPath}",
            )
        }
        return PlanVerification.Valid
    }

    private fun branchRefusal(applyTarget: StoreRef, nowMillis: Long): PlanVerification.Rejected? {
        if (branchScope == null) {
            if (targetStore.branchId == null) return null
            return PlanVerification.Rejected("branch_scope_required", "A branch plan requires a masked scope")
        }
        if (applyTarget.normalizedBranchSegment != branchScope.branchId ||
            targetStore.normalizedBranchSegment != branchScope.branchId
        ) {
            return PlanVerification.Rejected(
                "branch_plan_replay_forbidden",
                "Re-plan against the live store before requesting production approval",
            )
        }
        if (branchScope.isExpired(nowMillis)) {
            return PlanVerification.Rejected("branch_expired", "The rehearsal branch has expired")
        }
        if (createdAtEpochMillis < branchScope.createdAtEpochMillis || nowMillis < createdAtEpochMillis ||
            expiresAtEpochMillis > branchScope.expiresAtEpochMillis || nowMillis >= expiresAtEpochMillis
        ) {
            return PlanVerification.Rejected("branch_window_invalid", "Plan is outside its rehearsal window")
        }
        return null
    }

    companion object {
        const val VERSION: Int = 2
        const val MAX_EXPIRY_MILLIS: Long = 15L * 60L * 1000L

        fun seal(
            planId: String,
            engine: StoreEngine,
            targetStore: StoreRef,
            normalizedStatement: String,
            statementClass: StatementClass,
            engineClassification: String,
            impactEstimate: ImpactEstimate,
            beforeImage: BeforeImageDigest,
            recoveryPoint: RecoveryPoint,
            dryRunEvidence: DryRunEvidence,
            createdAtEpochMillis: Long,
            expiryMillis: Long = MAX_EXPIRY_MILLIS,
            branchScope: CopyOnWriteBranchScope? = null,
        ): WritePlan {
            require(expiryMillis in 1L..MAX_EXPIRY_MILLIS) {
                "WritePlan expiry must be in 1..$MAX_EXPIRY_MILLIS ms (15 minutes max)"
            }
            require(targetStore.normalizedBranchSegment == branchScope?.branchId) {
                "A branch target requires its matching masked scope"
            }
            require(createdAtEpochMillis <= Long.MAX_VALUE - expiryMillis) { "WritePlan expiry overflow" }
            if (branchScope != null) {
                require(createdAtEpochMillis in branchScope.createdAtEpochMillis..<branchScope.expiresAtEpochMillis)
                require(engine == targetStore.engine)
                require(EngineSafetyRegistry.forEngine(engine).supportsCopyOnWriteBranch)
            }
            val draft = WritePlan(
                version = VERSION,
                planId = planId,
                engine = engine,
                targetStore = targetStore,
                branchScope = branchScope,
                normalizedStatement = normalizedStatement.trim(),
                statementClass = statementClass,
                engineClassification = engineClassification,
                impactEstimate = impactEstimate,
                beforeImage = beforeImage,
                recoveryPoint = recoveryPoint,
                dryRunEvidence = dryRunEvidence,
                createdAtEpochMillis = createdAtEpochMillis,
                expiresAtEpochMillis = minOf(
                    createdAtEpochMillis + expiryMillis,
                    branchScope?.expiresAtEpochMillis ?: Long.MAX_VALUE,
                ),
                bindingDigest = "",
            )
            return draft.copy(bindingDigest = draft.computeBindingDigest())
        }
    }
}

internal object PlanSha256 {
    fun digestHex(input: ByteArray): String = Sha256.hex(input)
}
