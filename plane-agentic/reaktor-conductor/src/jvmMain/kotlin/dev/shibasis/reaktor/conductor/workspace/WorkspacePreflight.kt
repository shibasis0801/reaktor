package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.AgentUsageLimit
import dev.shibasis.reaktor.conductor.InteractiveAgentRuntime
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.placement.ExecutionPreflight
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementContext
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.placement.PreflightCheck
import dev.shibasis.reaktor.conductor.placement.PreflightVerdict
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceFolder
import dev.shibasis.reaktor.conductor.workspace.target.WorkspaceTargets
import java.io.File
import java.nio.file.Path

/**
 * Pure preflight and submission validation checks extracted from [AgentWorkspace].
 */
internal object WorkspacePreflight {
    private const val BatchUnconfigured = "Batch transport is not configured"
    private const val InteractiveUnconfigured =
        "Interactive transport is not configured for this provider; use Automatic or Batch"

    fun folderRefusal(root: File, request: AgentSubmission): String? {
        val folder = request.folder ?: return null
        if (request.collaboration != AgentCollaboration.Single || request.workflow != null) {
            return "A folder scopes one agent's turn; collaborations and workflows run from the workspace root"
        }
        return runCatching { AgentWorkspaceFolder.resolve(folder, listOf(root)) }.exceptionOrNull()
            ?.let { it.message ?: "The requested folder cannot be used" }
    }

    fun transportRefusal(
        runtimes: Map<RuntimeKind, AgentRuntime>,
        batchRuntimes: Map<RuntimeKind, AgentRuntime>,
        request: AgentSubmission,
    ): String? {
        val session = runtimes[request.provider] as? InteractiveAgentRuntime
        return when (request.transport) {
            AgentTransport.Automatic -> null
            AgentTransport.Batch -> BatchUnconfigured.takeIf { batchRuntimes.isEmpty() && session != null }
            AgentTransport.Interactive -> InteractiveUnconfigured.takeUnless { session?.interactive?.usable == true }
        }
    }

    fun collaborationRefusal(
        collaborations: List<AgentCollaboration>,
        request: AgentSubmission,
    ): String? = "Collaboration is not available in this workspace".takeUnless { request.collaboration in collaborations }

    fun placementContext(
        root: File,
        directory: Path,
        request: AgentSubmission,
        latest: (String) -> AgentRunRecord?,
    ): PlacementContext {
        val managedContinuation = request.continues == null &&
            request.threadId?.let { latest(it)?.placement?.surface == PlacementSurface.Managed } == true
        val workingDirectory = when (request.isolation) {
            AgentIsolation.Worktree -> directory.resolve("worktrees").toAbsolutePath().normalize().toString()
            AgentIsolation.Shared -> request.folder ?: root.canonicalPath
        }
        return PlacementContext(workingDirectory = workingDirectory, managedContinuation = managedContinuation)
    }

    fun evaluate(
        root: File,
        directory: Path,
        runtimes: Map<RuntimeKind, AgentRuntime>,
        batchRuntimes: Map<RuntimeKind, AgentRuntime>,
        collaborations: List<AgentCollaboration>,
        request: AgentSubmission,
        runtimeFor: (AgentSubmission) -> AgentRuntime?,
        latest: (String) -> AgentRunRecord?,
        requireSupportedEffort: () -> Unit,
        requireEntitlements: () -> Unit,
        providerLimit: () -> AgentUsageLimit?,
    ): ExecutionPreflight {
        if (request.provider !in runtimes) {
            val missing = listOf(PreflightCheck.of("provider", "Provider is not configured"))
            return ExecutionPreflight(request.provider, request.target, null, missing)
        }
        fun refusal(check: () -> Unit): String? = runCatching(check).exceptionOrNull()?.let { it.message ?: "Refused" }
        val decided = WorkspaceTargets.place(request, runtimeFor(request), placementContext(root, directory, request, latest))
        val checks = listOf(
            PreflightCheck.of("provider", null),
            PreflightCheck.of("folder", folderRefusal(root, request), request.folder ?: "Workspace root"),
            PreflightCheck.of("collaboration", collaborationRefusal(collaborations, request)),
            PreflightCheck.of("transport", transportRefusal(runtimes, batchRuntimes, request)),
            when (decided) {
                is Placement.Placed -> PreflightCheck("target", PreflightVerdict.Pass, decided.placement.runtime)
                is Placement.Refused -> PreflightCheck("target", PreflightVerdict.Refuse, decided.message, decided.alternatives)
            },
            PreflightCheck.of("effort", refusal(requireSupportedEffort)),
            PreflightCheck.of("entitlement", refusal(requireEntitlements)),
            quotaCheck(providerLimit()),
        )
        return ExecutionPreflight(request.provider, request.target, (decided as? Placement.Placed)?.placement, checks)
    }

    private fun quotaCheck(limit: AgentUsageLimit?): PreflightCheck = when (limit) {
        null -> PreflightCheck("quota", PreflightVerdict.Pass, "No provider usage limit reported")
        else -> PreflightCheck("quota", PreflightVerdict.Warn, "Provider reported ${limit.code}" + limit.resetSuffix())
    }

    private fun AgentUsageLimit.resetSuffix(): String = resetsAtEpochMillis?.let { "; resets at $it" }.orEmpty()
}
