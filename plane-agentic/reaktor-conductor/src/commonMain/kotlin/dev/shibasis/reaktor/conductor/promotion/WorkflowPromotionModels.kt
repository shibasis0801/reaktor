package dev.shibasis.reaktor.conductor.promotion

import dev.shibasis.reaktor.conductor.handoff.sha256Hex
import kotlinx.serialization.Serializable

@Serializable
enum class ParameterType {
    StringValue,
    IntValue,
    BooleanValue,
    PathValue,
}

@Serializable
data class ParameterSchema(
    val name: String,
    val type: ParameterType,
    val required: Boolean = true,
    val pattern: String? = null,
) {
    init {
        require(name.matches(NameRegex)) { "Invalid parameter name '$name'" }
        if (pattern != null) Regex(pattern)
    }

    fun validateValue(raw: String?): String? {
        if (raw == null) return if (required) "Missing required parameter '$name'" else null
        val typeError = checkType(raw)
        if (typeError != null) return typeError
        if (pattern != null && !Regex(pattern).matches(raw)) {
            return "Parameter '$name' value '$raw' does not match pattern '$pattern'"
        }
        return null
    }

    private fun checkType(raw: String): String? = when (type) {
        ParameterType.StringValue ->
            if ('\u0000' in raw) "Parameter '$name' contains null byte" else null

        ParameterType.IntValue ->
            if (raw.toLongOrNull() == null) "Parameter '$name' expects integer, got '$raw'" else null

        ParameterType.BooleanValue ->
            if (raw != "true" && raw != "false") "Parameter '$name' expects boolean, got '$raw'" else null

        ParameterType.PathValue -> checkRelativePath(raw)
    }

    private fun checkRelativePath(raw: String): String? {
        val invalid = raw.isBlank() ||
            raw.startsWith("/") ||
            raw.startsWith("~") ||
            '\\' in raw ||
            '\u0000' in raw ||
            raw.split('/').any { segment -> segment == ".." }
        return if (invalid) "Parameter '$name' must be a safe workspace-relative path: '$raw'" else null
    }

    companion object {
        private val NameRegex = Regex("[a-zA-Z][a-zA-Z0-9_]{0,63}")
    }
}

@Serializable
data class ObservedStep(
    val stepId: String,
    val command: String,
    val argumentTemplates: List<String> = emptyList(),
    val exitCode: Int,
    val receiptDigest: String,
) {
    init {
        require(stepId.matches(StepIdRegex)) { "Invalid stepId '$stepId'" }
        require(command.isNotBlank() && '\u0000' !in command) { "Step command must be non-blank" }
        require(receiptDigest.matches(DigestRegex)) { "receiptDigest must be 64-hex or sha256:<64-hex>" }
    }

    companion object {
        private val StepIdRegex = Regex("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}")
        private val DigestRegex = Regex("^(?:sha256:)?[a-f0-9]{64}$")
    }
}

@Serializable
data class WorkflowObservation(
    val workflowKey: String,
    val runId: String,
    val steps: List<ObservedStep>,
    val parameters: List<ParameterSchema> = emptyList(),
    val observedAtEpochMillis: Long,
) {
    init {
        require(workflowKey.matches(KeyRegex)) { "Invalid workflowKey '$workflowKey'" }
        require(runId.isNotBlank() && runId.length <= 128) { "runId must be non-blank" }
        require(parameters.map(ParameterSchema::name).distinct().size == parameters.size) {
            "Duplicate parameter names in workflow observation"
        }
        require(steps.map(ObservedStep::stepId).distinct().size == steps.size) {
            "Duplicate stepIds in workflow observation"
        }
        require(observedAtEpochMillis > 0L) { "observedAtEpochMillis must be positive" }
    }

    val allExitZero: Boolean
        get() = steps.isNotEmpty() && steps.all { step -> step.exitCode == 0 }

    fun schemaFingerprint(): String {
        val canonical = buildString {
            append("reaktor.conductor.promotion.v1|").append(workflowKey).append('\n')
            parameters.sortedBy(ParameterSchema::name).forEach { param ->
                append("p:").append(param.name).append('|')
                    .append(param.type.name).append('|')
                    .append(param.required).append('|')
                    .append(param.pattern.orEmpty()).append('\n')
            }
            steps.forEach { step ->
                append("s:").append(step.stepId).append('|')
                    .append(step.command).append('|')
                    .append(step.argumentTemplates.joinToString("\u001F")).append('\n')
            }
        }
        return sha256Hex(canonical)
    }

    companion object {
        private val KeyRegex = Regex("[a-z0-9][a-z0-9._:-]{0,79}")
    }
}

@Serializable
data class DeterministicStep(
    val stepId: String,
    val command: String,
    val argumentTemplates: List<String>,
    val dependsOn: List<String> = emptyList(),
)

@Serializable
data class StepExecutionReceipt(
    val stepId: String,
    val command: String,
    val resolvedArgs: List<String>,
    val exitCode: Int,
    val stdoutDigest: String,
)

sealed interface WorkflowExecutionOutcome {
    data class Completed(
        val receipts: List<StepExecutionReceipt>,
        val tokensUsed: Int = 0,
    ) : WorkflowExecutionOutcome

    data class SchemaDrift(
        val violations: List<String>,
        val tokensUsed: Int = 0,
    ) : WorkflowExecutionOutcome

    data class StepFailed(
        val failedStepId: String,
        val exitCode: Int,
        val completedReceipts: List<StepExecutionReceipt>,
        val tokensUsed: Int = 0,
    ) : WorkflowExecutionOutcome
}

/**
 * Pure deterministic workflow promoted from verified agent runs. Executes locally with zero LLM
 * tokens and exports cleanly to standalone shell or Kotlin scripts with zero runtime lock-in.
 */
@Serializable
data class PromotedWorkflow(
    val workflowKey: String,
    val version: Int,
    val phase: PromotionPhase,
    val schemaFingerprint: String,
    val parameters: List<ParameterSchema>,
    val steps: List<DeterministicStep>,
    val verifiedObservationCount: Int,
    val tokensPerExecution: Int = 0,
) {
    init {
        require(version >= 1) { "PromotedWorkflow version must be >= 1" }
        require(steps.isNotEmpty()) { "PromotedWorkflow requires at least one deterministic step" }
        require(tokensPerExecution == 0) { "PromotedWorkflow must execute with zero LLM tokens" }
    }

    fun execute(
        inputs: Map<String, String>,
        runner: (stepId: String, command: String, args: List<String>) -> StepExecutionReceipt,
    ): WorkflowExecutionOutcome {
        val violations = validateInputs(inputs)
        if (violations.isNotEmpty()) {
            return WorkflowExecutionOutcome.SchemaDrift(violations = violations, tokensUsed = 0)
        }
        val receipts = mutableListOf<StepExecutionReceipt>()
        for (step in steps) {
            val resolvedArgs = step.argumentTemplates.map { template -> interpolate(template, inputs) }
            val receipt = runner(step.stepId, step.command, resolvedArgs)
            receipts += receipt
            if (receipt.exitCode != 0) {
                return WorkflowExecutionOutcome.StepFailed(
                    failedStepId = step.stepId,
                    exitCode = receipt.exitCode,
                    completedReceipts = receipts.toList(),
                    tokensUsed = 0,
                )
            }
        }
        return WorkflowExecutionOutcome.Completed(receipts = receipts.toList(), tokensUsed = 0)
    }

    fun exportAsShellScript(): String = buildString {
        appendLine("#!/usr/bin/env sh")
        appendLine("set -eu")
        appendLine("# Standalone promoted workflow: $workflowKey (v$version, 0 LLM tokens)")
        parameters.filter(ParameterSchema::required).forEach { param ->
            appendLine(": \"\${${param.name}:?Missing required parameter ${param.name}}\"")
        }
        steps.forEach { step ->
            val args = step.argumentTemplates.joinToString(" ", transform = ::shellQuoteTemplate)
            val line = if (args.isEmpty()) shellSingleQuote(step.command) else "${shellSingleQuote(step.command)} $args"
            appendLine(line)
        }
    }

    fun exportAsKotlinScript(): String = buildString {
        appendLine("// Standalone promoted workflow: $workflowKey (v$version, 0 LLM tokens)")
        appendLine("fun runPromotedWorkflow(inputs: Map<String, String>) {")
        parameters.filter(ParameterSchema::required).forEach { param ->
            appendLine("    require(\"${param.name}\" in inputs) { \"Missing required parameter ${param.name}\" }")
        }
        steps.forEach { step ->
            val safeId = step.stepId.replace(NonIdentRegex, "_")
            val cmdList = (listOf(step.command) + step.argumentTemplates)
                .joinToString(", ", transform = ::kotlinStringExpr)
            appendLine("    val rc_$safeId = ProcessBuilder(listOf($cmdList))")
            appendLine("        .inheritIO().start().waitFor()")
            appendLine("    check(rc_$safeId == 0) { \"Step ${step.stepId} failed\" }")
        }
        appendLine("}")
    }

    private fun validateInputs(inputs: Map<String, String>): List<String> = buildList {
        val knownNames = parameters.mapTo(HashSet(), ParameterSchema::name)
        inputs.keys.filterNot { it in knownNames }.sorted().forEach { extra ->
            add("Unexpected input parameter '$extra'")
        }
        parameters.forEach { schema ->
            schema.validateValue(inputs[schema.name])?.let(::add)
        }
    }

    private fun interpolate(template: String, inputs: Map<String, String>): String =
        PlaceholderRegex.replace(template) { match ->
            val name = match.groupValues[1]
            inputs[name] ?: ""
        }

    private fun shellSingleQuote(value: String): String =
        "'${value.replace("'", "'\"'\"'")}'"

    private fun shellQuoteTemplate(template: String): String {
        if (!PlaceholderRegex.containsMatchIn(template)) return shellSingleQuote(template)
        val expanded = PlaceholderRegex.replace(template) { match -> "\${${match.groupValues[1]}}" }
        return "\"${expanded.replace("\"", "\\\"")}\""
    }

    private fun kotlinStringExpr(template: String): String {
        val escaped = template.replace("\\", "\\\\").replace("\"", "\\\"")
        val interpolated = PlaceholderRegex.replace(escaped) { match ->
            "\${inputs[\"${match.groupValues[1]}\"].orEmpty()}"
        }
        return "\"$interpolated\""
    }

    companion object {
        private val PlaceholderRegex = Regex("""\{\{([a-zA-Z][a-zA-Z0-9_]{0,63})\}\}""")
        private val NonIdentRegex = Regex("[^a-zA-Z0-9_]")
    }
}
