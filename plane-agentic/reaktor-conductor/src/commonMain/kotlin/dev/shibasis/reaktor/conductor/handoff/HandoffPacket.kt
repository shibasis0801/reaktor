package dev.shibasis.reaktor.conductor.handoff

import kotlinx.serialization.Serializable

@Serializable
enum class ReceiptVerdict {
    Passed,
    Failed,
    Skipped,
}

@Serializable
data class VerificationReceipt(
    val command: String,
    val exitCode: Int,
    val verdict: ReceiptVerdict,
    val digest: String,
    val passedCount: Int = 0,
    val failedCount: Int = 0,
) {
    init {
        require(command.isNotBlank() && command.length <= MAX_COMMAND_LENGTH) { "Receipt command must be non-blank" }
        require(digest.matches(DigestRegex)) { "Receipt digest must be 64-hex or sha256:<64-hex>" }
        require(passedCount >= 0 && failedCount >= 0) { "Test counts must be non-negative" }
        require(verdict != ReceiptVerdict.Passed || (exitCode == 0 && failedCount == 0)) {
            "Passed verification receipt requires exitCode=0 and failedCount=0"
        }
    }

    companion object {
        private const val MAX_COMMAND_LENGTH: Int = 512
        private val DigestRegex = Regex("^(?:sha256:)?[a-f0-9]{64}$")
    }
}

@Serializable
enum class RiskSeverity {
    Low,
    Medium,
    High,
    Blocker,
}

@Serializable
data class OpenRisk(
    val id: String,
    val severity: RiskSeverity,
    val summary: String,
    val mitigation: String = "",
) {
    init {
        require(id.isNotBlank() && id.length <= MAX_ID_LENGTH) { "Risk id must be non-blank" }
        require(summary.isNotBlank() && summary.length <= MAX_SUMMARY_LENGTH) { "Risk summary must be non-blank" }
    }

    companion object {
        private const val MAX_ID_LENGTH: Int = 64
        private const val MAX_SUMMARY_LENGTH: Int = 500
    }
}

@Serializable
data class NextStepContract(
    val targetLaneId: String,
    val objective: String,
    val allowedPathspecs: List<String>,
    val requiredChecks: List<String> = emptyList(),
) {
    init {
        require(targetLaneId.matches(LaneIdRegex)) { "Invalid targetLaneId '$targetLaneId'" }
        require(objective.isNotBlank() && objective.length <= MAX_OBJECTIVE_LENGTH) { "Objective must be non-blank" }
        require(allowedPathspecs.isNotEmpty()) { "NextStepContract requires at least one allowed pathspec" }
        allowedPathspecs.forEach(::requireSafePathspec)
        require(requiredChecks.all(String::isNotBlank)) { "Required check entries must be non-blank" }
    }

    companion object {
        private val LaneIdRegex = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private const val MAX_OBJECTIVE_LENGTH: Int = 1_000
    }
}

@Serializable
data class HandoffSignature(
    val signerLaneId: String,
    val algorithm: String = ALGORITHM_SHA256,
    val digest: String,
) {
    init {
        require(signerLaneId.matches(LaneIdRegex)) { "Invalid signerLaneId '$signerLaneId'" }
        require(algorithm == ALGORITHM_SHA256) { "Unsupported handoff signature algorithm '$algorithm'" }
        require(digest.matches(Hex64Regex)) { "Signature digest must be 64 lowercase hex characters" }
    }

    companion object {
        const val ALGORITHM_SHA256: String = "sha256"
        private val LaneIdRegex = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private val Hex64Regex = Regex("^[a-f0-9]{64}$")
    }
}

sealed interface HandoffValidation {
    data class Valid(val packet: HandoffPacket) : HandoffValidation

    data class Invalid(val reasons: List<String>) : HandoffValidation
}

@Serializable
data class HandoffDraft(
    val packetId: String,
    val sourceLaneId: String,
    val targetLaneId: String,
    val workspaceCommit: String,
    val touchedPathspecs: List<String>,
    val receipts: List<VerificationReceipt>,
    val nextStep: NextStepContract,
    val createdAtEpochMillis: Long,
    val openRisks: List<OpenRisk> = emptyList(),
)

/**
 * Immutable, signed handoff contract passed between agent lanes. Rejects unsigned, tampered,
 * empty, or path-escaping (`..`) payloads.
 */
@Serializable
data class HandoffPacket(
    val packetId: String,
    val sourceLaneId: String,
    val targetLaneId: String,
    val workspaceCommit: String,
    val touchedPathspecs: List<String>,
    val receipts: List<VerificationReceipt>,
    val openRisks: List<OpenRisk> = emptyList(),
    val nextStep: NextStepContract,
    val signature: HandoffSignature,
    val createdAtEpochMillis: Long,
) {
    init {
        require(packetId.matches(PacketIdRegex)) { "Invalid packetId '$packetId'" }
        require(sourceLaneId.matches(LaneIdRegex)) { "Invalid sourceLaneId '$sourceLaneId'" }
        require(targetLaneId.matches(LaneIdRegex)) { "Invalid targetLaneId '$targetLaneId'" }
        require(sourceLaneId != targetLaneId) { "Handoff source and target lanes must differ" }
        require(workspaceCommit.matches(CommitOrDigestRegex)) {
            "workspaceCommit must be a canonical git SHA or sha256:<64-hex> digest"
        }
        require(touchedPathspecs.isNotEmpty()) { "HandoffPacket must list at least one touched pathspec" }
        require(touchedPathspecs.distinct().size == touchedPathspecs.size) { "Duplicate pathspecs are not allowed" }
        touchedPathspecs.forEach(::requireSafePathspec)
        require(receipts.isNotEmpty()) { "HandoffPacket must include at least one verification receipt" }
        require(nextStep.targetLaneId == targetLaneId) { "NextStepContract targetLaneId must match targetLaneId" }
        require(signature.signerLaneId == sourceLaneId) { "HandoffSignature signer must match sourceLaneId" }
        require(createdAtEpochMillis > 0L) { "createdAtEpochMillis must be positive" }
    }

    fun canonicalDigest(): String = canonicalPayloadDigest(this)

    fun verifySignature(): Boolean = constantTimeEquals(signature.digest, canonicalDigest())

    fun validate(): HandoffValidation {
        val reasons = buildList {
            if (!verifySignature()) add("Handoff signature does not match canonical payload digest")
            if (openRisks.any { it.severity == RiskSeverity.Blocker && it.mitigation.isBlank() }) {
                add("Blocker risks require a non-blank mitigation before handoff")
            }
        }
        return if (reasons.isEmpty()) HandoffValidation.Valid(this) else HandoffValidation.Invalid(reasons)
    }

    companion object {
        private val PacketIdRegex = Regex("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,95}")
        private val LaneIdRegex = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        private val CommitOrDigestRegex = Regex("^(?:[a-f0-9]{7,64}|sha256:[a-f0-9]{64})$")

        fun createSigned(draft: HandoffDraft): HandoffPacket {
            val placeholder = HandoffSignature(draft.sourceLaneId, HandoffSignature.ALGORITHM_SHA256, "0".repeat(64))
            val unsigned = HandoffPacket(
                packetId = draft.packetId,
                sourceLaneId = draft.sourceLaneId,
                targetLaneId = draft.targetLaneId,
                workspaceCommit = draft.workspaceCommit,
                touchedPathspecs = draft.touchedPathspecs,
                receipts = draft.receipts,
                openRisks = draft.openRisks,
                nextStep = draft.nextStep,
                signature = placeholder,
                createdAtEpochMillis = draft.createdAtEpochMillis,
            )
            val digest = canonicalPayloadDigest(unsigned)
            val signed = HandoffSignature(
                signerLaneId = draft.sourceLaneId,
                algorithm = HandoffSignature.ALGORITHM_SHA256,
                digest = digest,
            )
            return unsigned.copy(signature = signed)
        }

        private fun canonicalPayloadDigest(packet: HandoffPacket): String {
            val payload = buildString {
                append("reaktor.conductor.handoff.v1|")
                append(packet.packetId).append('|')
                append(packet.sourceLaneId).append('|')
                append(packet.targetLaneId).append('|')
                append(packet.workspaceCommit).append('|')
                append(packet.createdAtEpochMillis).append('\n')
                append("paths=").append(packet.touchedPathspecs.joinToString(",")).append('\n')
                append("receipts=").append(
                    packet.receipts.joinToString(";") { r ->
                        "${r.command}:${r.exitCode}:${r.verdict.name}:${r.digest}:${r.passedCount}:${r.failedCount}"
                    },
                ).append('\n')
                append("risks=").append(
                    packet.openRisks.joinToString(";") { r ->
                        "${r.id}:${r.severity.name}:${r.summary}:${r.mitigation}"
                    },
                ).append('\n')
                append("next=").append(packet.nextStep.targetLaneId).append('|')
                append(packet.nextStep.objective).append('|')
                append(packet.nextStep.allowedPathspecs.joinToString(",")).append('|')
                append(packet.nextStep.requiredChecks.joinToString(","))
            }
            return sha256Hex(payload)
        }
    }
}

internal fun requireSafePathspec(pathspec: String) {
    require(pathspec.isNotBlank() && pathspec.length <= 512) { "Pathspec must be non-blank (<= 512 chars)" }
    require(!pathspec.startsWith("/") && !pathspec.startsWith("~")) { "Pathspec must be workspace-relative: $pathspec" }
    require('\\' !in pathspec && '\u0000' !in pathspec) { "Pathspec contains forbidden characters: $pathspec" }
    require(pathspec.split('/').none { segment -> segment == ".." }) { "Pathspec cannot escape workspace: $pathspec" }
}

private fun constantTimeEquals(left: String, right: String): Boolean {
    if (left.length != right.length) return false
    var diff = 0
    for (index in left.indices) {
        diff = diff or (left[index].code xor right[index].code)
    }
    return diff == 0
}
