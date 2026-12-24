package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.SourceSite
import dev.shibasis.dependeasy.model.TaskOutcome
import dev.shibasis.dependeasy.model.WorkerDeployPlan
import dev.shibasis.dependeasy.model.argument
import dev.shibasis.dependeasy.model.deploy.InfrastructurePlan
import dev.shibasis.dependeasy.model.deploy.ServerPublicationPlan
import dev.shibasis.dependeasy.model.deploy.ServerRolloutPlan
import dev.shibasis.dependeasy.model.migrations.MigrationPlan
import dev.shibasis.dependeasy.model.workers.WorkerSecretsPlan
import kotlinx.serialization.Serializable

@Serializable
data class GradlePlan(
    val schema: Int = 1,
    val node: NodeId,
    val modelDigest: String,
    val requestDigest: String,
    val contextDigest: String,
    val invocation: List<String>,
    val configuredMillis: Long,
    val tasks: List<PlannedGradleTask>,
    val preparationTasks: List<NodeId> = emptyList(),
    val deployments: List<WorkerDeployPlan> = emptyList(),
    val serverDeployments: List<ServerRolloutPlan> = emptyList(),
    val secrets: List<WorkerSecretsPlan> = emptyList(),
    val migrations: List<MigrationPlan> = emptyList(),
    val publications: List<ServerPublicationPlan> = emptyList(),
    val infrastructure: List<InfrastructurePlan> = emptyList(),
) {
    fun isSingleDeployment(target: NodeId, action: String): Boolean {
        if (node != target || deployments.size + serverDeployments.size + secrets.size + migrations.size +
            publications.size + infrastructure.size != 1) return false
        return deployments.singleOrNull()?.let { it.spec.node == target && (it.action == "rollback") == (action == "rollback") } == true ||
            serverDeployments.singleOrNull()?.let { it.spec.node == target && it.action == action } == true ||
            infrastructure.singleOrNull()?.let { it.spec.node == target && it.action == action } == true
    }
}

@Serializable data class PlannedGradleTask(val id: NodeId, val dependencies: List<NodeId>, val dependenciesOutsideSelection: List<NodeId> = emptyList())

@Serializable
data class GradleRequest(
    val schema: Int = 1,
    val node: NodeId,
    val declaredAt: SourceSite?,
    val modelDigest: String,
    val arguments: List<String> = emptyList(),
    val expectedContextDigest: String? = null,
    val deployments: List<WorkerDeployPlan> = emptyList(),
    val serverDeployments: List<ServerRolloutPlan> = emptyList(),
    val secrets: List<WorkerSecretsPlan> = emptyList(),
    val migrations: List<MigrationPlan> = emptyList(),
    val publications: List<ServerPublicationPlan> = emptyList(),
    val infrastructure: List<InfrastructurePlan> = emptyList(),
) {
    fun shipOption(node: NodeId, option: String, default: String): String {
        if (this.node != node) return default
        val prefix = "--$option="
        val matching = arguments.mapIndexedNotNull { index, argument ->
            when {
                argument.startsWith(prefix) -> argument.removePrefix(prefix)
                argument == "--$option" -> arguments.getOrNull(index + 1) ?: error("Missing value for $option")
                else -> null
            }
        }
        require(matching.size <= 1) { "Select $option once" }
        return matching.singleOrNull() ?: default
    }
}

@Serializable data class GradleRunResult(val schema: Int = 1, val requestDigest: String, val receipts: List<String>, val operationRunId: String? = null)
@Serializable data class GradleTaskProgress(val schema: Int = 1, val task: String, val outcome: TaskOutcome? = null)

object GradleProtocol {
    const val EnvironmentOption = "dependeasy.environment"
    const val RequestOption = "dependeasy.gradleRequest"
    const val CorrelationOption = "dependeasy.requestDigest"
    const val DeployActionOption = "dependeasy.deployAction"
    const val DeployRequestOption = "dependeasy.deployRequest"
    const val ExportTask = "exportBuildModel"
    const val PlanTask = "planBuildNode"
    const val RunTask = "runBuildNode"
    const val RequestDirectory = "build/dependeasy/contracts/gradle/requests"
    const val PlanDirectory = "build/dependeasy/plans"
    const val ReceiptDirectory = "build/dependeasy/receipts"
    const val ResultDirectory = "build/dependeasy/runs"
    const val OperationRunVariable = "DEPENDEASY_OPERATION_RUN_ID"
    const val ProgressPrefix = "@dependeasy-task "
    const val AdmissionPrefix = "@reaktor-build "
}
