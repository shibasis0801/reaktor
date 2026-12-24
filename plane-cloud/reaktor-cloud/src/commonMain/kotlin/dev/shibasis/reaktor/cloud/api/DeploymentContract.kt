package dev.shibasis.reaktor.cloud.api

import dev.shibasis.reaktor.cloud.inventory.CloudPlatform
import kotlinx.serialization.Serializable

@Serializable
enum class DeploymentEnvironment {
    Development,
    Staging,
    Production,
}

@Serializable
data class DeploymentTarget(
    val platform: CloudPlatform,
    val environment: DeploymentEnvironment,
    val resourceId: String,
    val region: String? = null,
) {
    init {
        require(resourceId.isNotBlank() && resourceId.length <= 256) {
            "DeploymentTarget resourceId must be non-blank (<= 256 chars)"
        }
    }
}

@Serializable
data class DeploymentPlan(
    val planId: String,
    val target: DeploymentTarget,
    val revision: String,
    val planDigest: String,
    val changes: List<FieldChange>,
    val dryRunPassed: Boolean,
    val irreversible: Boolean = false,
) {
    init {
        require(planId.isNotBlank() && planId.length <= 128) { "planId must be non-blank" }
        require(revision.isNotBlank() && revision.length <= 128) { "revision must be non-blank" }
        require(SHA256_REGEX.matches(planDigest)) { "planDigest must be a 64-char lowercase SHA-256 hex digest" }
    }

    val requiresPresenceApproval: Boolean
        get() = target.environment == DeploymentEnvironment.Production && irreversible

    companion object {
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    }
}

sealed interface DeploymentAdmission {
    data object Admitted : DeploymentAdmission

    data class Refused(val code: String, val reason: String) : DeploymentAdmission
}

object DeploymentGate {
    fun evaluate(
        plan: DeploymentPlan,
        approvedDigest: String?,
        presenceVerified: Boolean = false,
    ): DeploymentAdmission = when {
        !plan.dryRunPassed ->
            DeploymentAdmission.Refused("dry_run_required", "Deployment plan requires a passing dry-run")

        approvedDigest == null || approvedDigest != plan.planDigest ->
            DeploymentAdmission.Refused("digest_mismatch", "Approved digest does not match plan digest")

        plan.requiresPresenceApproval && !presenceVerified ->
            DeploymentAdmission.Refused(
                code = "presence_approval_required",
                reason = "Irreversible production deployment requires verified human presence",
            )

        else -> DeploymentAdmission.Admitted
    }
}
