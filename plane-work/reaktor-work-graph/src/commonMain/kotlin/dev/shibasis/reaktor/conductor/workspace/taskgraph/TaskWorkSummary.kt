package dev.shibasis.reaktor.conductor.workspace.taskgraph

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.worklog.PlanItem
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidateCheck
import dev.shibasis.reaktor.conductor.workspace.board.AgentFinding
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskWorkSummary")
data class TaskWorkSummary(
    val attempt: Int,
    val candidate: String?,
    val plan: List<PlanItem> = emptyList(),
    val files: List<String> = emptyList(),
    val added: Int? = null,
    val removed: Int? = null,
    val checks: List<AgentCandidateCheck> = emptyList(),
    val findings: List<AgentFinding> = emptyList(),
    val missingChecks: List<String> = emptyList(),
    val limitations: List<String> = emptyList(),
) {
    fun text(): String = buildString {
        appendLine("Recorded task summary · attempt $attempt · candidate ${candidate ?: "unknown"}")
        limitations.forEach { appendLine("Evidence limit: $it") }
        appendLine("Plan (provider reported):")
        if (plan.isEmpty()) appendLine("  No recorded plan")
        plan.take(20).forEach { appendLine("  ${it.state}: ${it.text}") }
        if (plan.size > 20) appendLine("  Showing 20 of ${plan.size} recorded steps")
        appendLine("Diff: ${files.size} files · ${added?.let { "+$it" } ?: "unknown additions"} / ${removed?.let { "−$it" } ?: "unknown removals"}")
        files.take(12).forEach { appendLine("  $it") }
        appendLine("Checks: ${checks.count { it.result.outcome == CheckOutcome.Passed }} passed · ${checks.count { it.result.outcome in listOf(CheckOutcome.Failed, CheckOutcome.Errored) }} failed · ${checks.count { it.result.outcome == CheckOutcome.Unknown }} unknown · ${missingChecks.size} missing")
        checks.take(20).forEach { appendLine("  ${it.result.command.joinToString(" ")}: ${it.result.outcome} · receipt ${it.id}") }
        missingChecks.take(20).forEach { appendLine("  Missing: $it") }
        appendLine("Open findings: ${findings.size}")
        findings.take(10).forEach { appendLine("  ${it.severity}: ${it.title} · ${it.id}") }
    }.trim().let { if (it.length <= 8000) it else it.take(7900) + "\nSummary cut; read the linked plan, diff, check receipts and findings for full evidence." }
}

@InternalWorkGraphApi
fun TaskOutcome.finishRefusal(summary: TaskWorkSummary?): String? {
    if (summary == null || candidateId == null || summary.candidate != candidateId || summary.attempt != attempt)
        return "Capture this writing attempt's candidate before reporting success."
    if (unverified.size > 10 || unverified.any { it.isBlank() || it.length > 1000 })
        return "Unverified work must name at most ten specific gaps, each within 1,000 characters."
    if (summary.findings.any { it.producerRunId == "kernel:compiler-warning" && it.participant == "compiler-warning-coverage" })
        return "Finish gate: compiler-warning coverage is incomplete. Read the linked check log and reduce warnings before finishing."
    val unexplained = summary.findings.filter { warning -> warning.producerRunId == "kernel:compiler-warning" && warning.participant == "compiler-warning" &&
        unverified.none { gap -> gap.lineSequence().any { line -> line.startsWith("${warning.id}:") && line.substringAfter(':').isNotBlank() } } }
    if (unexplained.isNotEmpty()) return "Finish gate: fix or explain each compiler warning in unverified as 'finding-id: reason': " +
        unexplained.take(10).joinToString { "${it.id} (${it.sourcePath}:${it.line})" }
    if (summary.checks.any { it.source == "kernel" && it.candidateId == candidateId && it.result.revision == candidateId &&
            it.result.outcome == CheckOutcome.Passed && it.result.coverage == CheckCoverage.Complete } || unverified.isNotEmpty()) return null
    return "Finish gate: no complete passing kernel check for this candidate. Run its check or explicitly list what could not be verified."
}
