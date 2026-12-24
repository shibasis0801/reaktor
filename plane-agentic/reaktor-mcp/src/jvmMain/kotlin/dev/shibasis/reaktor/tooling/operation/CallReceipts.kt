package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.code.planFingerprint
import dev.shibasis.reaktor.tooling.ArtifactId
import dev.shibasis.reaktor.tooling.ArtifactReference
import dev.shibasis.reaktor.tooling.PlanId
import dev.shibasis.reaktor.tooling.RunEvent
import dev.shibasis.reaktor.tooling.RunFailure
import dev.shibasis.reaktor.tooling.RunId
import dev.shibasis.reaktor.tooling.RunStatus
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.SafetyPolicy
import dev.shibasis.reaktor.tooling.TaskId
import dev.shibasis.reaktor.tooling.TaskInvocation
import dev.shibasis.reaktor.tooling.TaskPlan
import dev.shibasis.reaktor.tooling.TaskRun
import dev.shibasis.reaktor.tooling.WorkspaceId
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval
import java.util.UUID

internal class CallReceipts(
    private val authority: OperationAuthority,
    private val call: BoundCall,
    private val catalog: CatalogEntry,
    private val track: (RunId) -> Unit,
) {
    private val sink = authority.runs.takeUnless { call.effect in setOf(SafetyClass.ReadOnly, SafetyClass.LiveRead) }
    private var started: RunEvent.Started? = null
    var tracked: RunId? = null
        private set
    val runId: RunId? get() = started?.runId

    fun approvalStart(): ((DoorApproval) -> RunEvent.Started)? = sink?.let { (workspace, _) ->
        { granted -> start(workspace, granted).also { started = it } }
    }

    suspend fun begin() {
        val (workspace, events) = sink ?: return
        val event = start(workspace, null)
        events.append(event)
        started = event
    }

    fun logStart() {
        started?.let { authority.log?.append(it, call.invocation.caller) }
    }

    suspend fun finish(status: RunStatus, failure: RunFailure? = null) {
        val run = started?.run ?: return
        val now = System.currentTimeMillis()
        val exit = when (status) {
            RunStatus.Succeeded -> 0
            RunStatus.Cancelled -> 130
            else -> 1
        }
        val completed = run.copy(status = status, finishedAtEpochMillis = now, failure = failure, exitCode = exit)
        val event = RunEvent.Completed(run.id, 1, now, completed)
        requireNotNull(sink).second.append(event)
        authority.log?.append(event, call.invocation.caller)
    }

    private fun start(workspace: WorkspaceId, approval: DoorApproval?): RunEvent.Started {
        val caller = call.invocation.caller
        val now = System.currentTimeMillis()
        val fingerprint = planFingerprint(
            listOf(
                catalog.provider, catalog.id.value, caller.seat.orEmpty(), caller.runId.orEmpty(),
                call.invocation.arguments.toString(),
            )
        )
        val id = RunId("kernel-${UUID.randomUUID()}")
        val references = listOfNotNull(
            approval?.let { ArtifactReference(ArtifactId("approval-${it.id}"), "approval", it.id) },
            caller.runId?.let { ArtifactReference(ArtifactId("parent-$it"), "parent-run", it) },
        )
        val task = TaskId(catalog.id.value)
        val run = TaskRun(
            id, workspace, task, PlanId(fingerprint), RunStatus.Running, now,
            startedAtEpochMillis = now, artifacts = references
        )
        val plan = TaskPlan(
            run.planId, workspace, task, TaskInvocation(task), SafetyPolicy(call.effect),
            listOf(catalog.id.value), "", fingerprint, now
        )
        tracked = id
        track(id)
        return RunEvent.Started(id, 0, now, run, plan)
    }
}
