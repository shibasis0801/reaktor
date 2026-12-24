package dev.shibasis.reaktor.conductor.workspace.target

import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.AgentSpec
import dev.shibasis.reaktor.conductor.ToolPolicy
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.ManagedAlternatives
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementContext
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.place
import dev.shibasis.reaktor.conductor.placement.refused
import dev.shibasis.reaktor.conductor.workspace.AgentCollaboration
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.AgentTransport

object WorkspaceTargets {
    fun demand(request: AgentSubmission): PlacementDemand = PlacementDemand(
        resume = request.continues,
        structuredOutput = request.task?.let { request.allowWrites || it.candidate != null } == true,
        tools = (request.resolvedSeat?.tools ?: ToolPolicy()).copy(allowWrites = request.allowWrites),
        promptBytes = request.prompt.encodeToByteArray().size,
    )

    fun desktopRefusal(request: AgentSubmission): String? = when {
        request.target != ExecutionTarget.Desktop -> null
        request.collaboration != AgentCollaboration.Single -> "Desktop places one agent in its app; use Single"
        request.workflow != null || request.councilHybrid -> "Workflows and councils run as managed stages"
        request.transport == AgentTransport.Batch -> "Batch transport is managed; use Interactive or Automatic"
        else -> null
    }

    fun place(
        request: AgentSubmission,
        runtime: AgentRuntime?,
        context: PlacementContext = PlacementContext.Empty,
    ): Placement {
        desktopRefusal(request)?.let { return request.target.refused(it, ManagedAlternatives) }
        return runtime?.place(request.target, demand(request), context)
            ?: request.target.refused("Provider is not configured")
    }

    fun stamp(agent: AgentSpec, target: ExecutionTarget): AgentSpec = when (target) {
        ExecutionTarget.Auto -> agent
        else -> agent.copy(attributes = agent.attributes + (ExecutionTarget.Attribute to target.name))
    }
}
