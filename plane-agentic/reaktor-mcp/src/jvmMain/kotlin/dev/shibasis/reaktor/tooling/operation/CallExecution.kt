package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.tooling.ProcessPreflightFailure
import dev.shibasis.reaktor.tooling.RunFailure
import dev.shibasis.reaktor.tooling.RunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

internal class CallExecution(
    private val entry: OperationGate.Entry,
    private val receipts: CallReceipts,
) {
    suspend fun run(invocation: Invocation, admission: Admission.Allowed): Outcome {
        val call = OperationCall(invocation, admission.approval, receipts.runId, admission.superadmin, admission.proof)
        val result = try {
            runCatchingCancellable { Result(Outcome.Completed(entry.execute(call, invocation.arguments))) }
                .getOrElse { (it as? Exception ?: throw it).result() }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { receipts.finish(RunStatus.Cancelled) }
            throw cancelled
        }
        return finish(result)
    }

    private suspend fun finish(result: Result): Outcome =
        runCatchingCancellable {
            val status = if (result.outcome is Outcome.Completed) RunStatus.Succeeded else RunStatus.Failed
            receipts.finish(status, result.preflight)
            result.outcome
        }.getOrElse {
            if (it !is Exception) throw it
            Outcome.Failed(
                "${entry.catalog.id} executed, but saving its final receipt failed. " +
                    "Inspect the run before retrying.",
                "outcome-unknown",
            )
        }

    private fun Exception.result(): Result {
        if (this is ProcessPreflightFailure) {
            return Result(Outcome.Failed(message ?: receiptMessage), RunFailure("process-preflight", receiptMessage))
        }
        return Result(toOutcome())
    }

    private fun Exception.toOutcome(): Outcome = when (this) {
        is InvalidArguments -> invalidArguments(entry.catalog.id, message)
        is SerializationException ->
            formatPlanOpError(message)?.let { Outcome.Failed(it, "invalid-arguments") }
                ?: incompatibleData(sanitizeSerializationMessage(message))
        is Rejected -> problemAs<Outcome>() ?: Outcome.Failed(contractMessage(), "unavailable")
        is CallFailure -> Outcome.Failed(contractMessage(), failureCode())
        is IllegalArgumentException ->
            formatPlanOpError(message)?.let { Outcome.Failed(it, "invalid-arguments") }
                ?: formatEnumError(message)?.let { Outcome.Failed(it, "invalid-arguments") }
                ?: Outcome.Failed(message ?: "Invalid arguments", "invalid-arguments")
        else ->
            formatPlanOpError(message)?.let { Outcome.Failed(it, "invalid-arguments") }
                ?: Outcome.Failed(message ?: this::class.simpleName.orEmpty())
    }

    private fun Exception.contractMessage() = message ?: "Contract call failed"

    private fun incompatibleData(message: String?) = Outcome.Failed(
        "${entry.catalog.id} read its arguments but could not decode other data it depends on: $message. " +
            "The program that wrote that data is likely newer or older than this ${entry.catalog.provider} build",
    )

    private fun CallFailure.failureCode(): String = when (this) {
        is OutcomeUnknown -> "outcome-unknown"
        is ContractDrift -> "contract-drift"
        else -> "unavailable"
    }

    private data class Result(val outcome: Outcome, val preflight: RunFailure? = null)
}

internal const val PLAN_OP_ALLOWED_TYPES =
    "add|update|status|connect|disconnect|relate|unrelate|remove|retire-seat"

internal const val PLAN_OP_HINT =
    "Invalid PlanOp: use lowercase 'type' ($PLAN_OP_ALLOWED_TYPES), not 'op'."

private val PLAN_OP_SCOPE_REGEX = Regex("polymorphic scope of '([^']*PlanOp)'", RegexOption.IGNORE_CASE)
private val POLYMORPHIC_SUBCLASS_REGEX = Regex("Serializer for subclass '([^']+)' is not found in the polymorphic scope of '([^']+)'")
private val POLYMORPHIC_MISSING_REGEX = Regex("Class discriminator was missing.*polymorphic scope of '([^']+)'")
private val ENUM_ELEMENT_REGEX = Regex(
    "(?:Enum\\s+)?'?([A-Za-z0-9_.$]+)'?\\s+does not contain element with name\\s+'([^']*)'(?:\\s+at path\\s+(\\S+))?",
)
private val QUOTED_FQCN_REGEX = Regex("'(?:[a-z][a-z0-9_]*\\.){2,}([A-Z][A-Za-z0-9_$]*)'")
private val PACKAGE_PREFIX_FQCN_REGEX = Regex("\\b(?:[a-z][a-z0-9_]*\\.){2,}([A-Z][A-Za-z0-9_]*)")

internal fun isPlanOpPolymorphicError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    return PLAN_OP_SCOPE_REGEX.containsMatchIn(message)
}

internal fun formatPlanOpError(message: String?): String? {
    if (message.isNullOrBlank() || !isPlanOpPolymorphicError(message)) return null
    POLYMORPHIC_SUBCLASS_REGEX.find(message)?.let { match ->
        val sub = match.groupValues[1]
        return "Unknown PlanOp type '$sub'; expected one of: $PLAN_OP_ALLOWED_TYPES."
    }
    return PLAN_OP_HINT
}

internal fun formatEnumError(message: String?): String? {
    if (message.isNullOrBlank()) return null
    val match = ENUM_ELEMENT_REGEX.find(message) ?: return null
    val simpleType = match.groupValues[1].substringAfterLast('.').substringAfterLast('$')
    val badValue = match.groupValues[2]
    val path = match.groupValues[3].trimEnd('.', ',', ';').takeIf(String::isNotBlank)
    return if (path != null) {
        "Invalid value '$badValue' for $simpleType at $path; check allowed values with operation.describe."
    } else {
        "Invalid value '$badValue' for $simpleType; check allowed values with operation.describe."
    }
}

internal fun sanitizeSerializationMessage(raw: String?): String {
    if (raw.isNullOrBlank()) return "Invalid input"
    formatPlanOpError(raw)?.let { return it }
    formatEnumError(raw)?.let { return it }
    POLYMORPHIC_SUBCLASS_REGEX.find(raw)?.let { match ->
        val sub = match.groupValues[1]
        val scope = match.groupValues[2].substringAfterLast('.').substringAfterLast('$')
        return "Unknown 'type' value '$sub' for $scope; use a valid lowercase variant name."
    }
    POLYMORPHIC_MISSING_REGEX.find(raw)?.let { match ->
        val scope = match.groupValues[1].substringAfterLast('.').substringAfterLast('$')
        return "Missing required 'type' discriminator field for $scope."
    }
    val cleanedLines = raw.lineSequence()
        .map { it.trim() }
        .filter { line ->
            line.isNotEmpty() &&
                !line.startsWith("Use 'ignoreUnknownKeys = true'") &&
                !line.contains("@JsonIgnoreUnknownKeys") &&
                !line.contains("SerializersModule") &&
                !line.startsWith("Check if class with serial name") &&
                !line.startsWith("To be registered automatically") &&
                !line.startsWith("Mark '") &&
                !line.startsWith("JSON input:")
        }
        .map { line ->
            line.replace(QUOTED_FQCN_REGEX, "'$1'")
                .replace(PACKAGE_PREFIX_FQCN_REGEX, "$1")
        }
        .toList()
    return cleanedLines.joinToString(" ").ifBlank { "Invalid input payload" }
}

internal fun invalidArguments(id: OperationId, message: String?): Outcome.Failed {
    val clean = sanitizeSerializationMessage(message)
    return Outcome.Failed(
        "Invalid arguments for $id: $clean. operation.describe {operation: $id} shows what it takes",
        "invalid-arguments",
    )
}
