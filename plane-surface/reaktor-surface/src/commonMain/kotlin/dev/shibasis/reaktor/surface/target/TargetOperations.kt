package dev.shibasis.reaktor.surface.target

import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard

enum class TargetCapability {
    InspectTree,
    ElementDeltas,
    SourceAnchors,
    SemanticActions,
    FieldEditing,
    ViewportControl,
    HotReload,
    ContractVerification,
}

enum class OperationSafety {
    Read,
    ReversibleWrite,
    Perturbing,
}

data class SnapshotQuery(
    val rootId: String? = null,
    val maxDepth: Int = 64,
    val maxNodes: Int = 4096,
    val kindFilter: String? = null,
) {
    init {
        require(maxDepth >= 0) { "SnapshotQuery maxDepth must be non-negative" }
        require(maxNodes > 0) { "SnapshotQuery maxNodes must be positive" }
    }
}

sealed interface TargetOperation {
    val safety: OperationSafety
    val requiredCapability: TargetCapability

    data class Inspect(val query: SnapshotQuery = SnapshotQuery()) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.Read
        override val requiredCapability: TargetCapability get() = TargetCapability.InspectTree
    }

    data class HitTest(val x: Float, val y: Float) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.Read
        override val requiredCapability: TargetCapability get() = TargetCapability.InspectTree
    }

    data class ResolveAnchor(val elementId: String) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.Read
        override val requiredCapability: TargetCapability get() = TargetCapability.SourceAnchors
    }

    data class Activate(val elementId: String, val action: String = "click") : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.ReversibleWrite
        override val requiredCapability: TargetCapability get() = TargetCapability.SemanticActions
    }

    data class SetText(val elementId: String, val text: String) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.ReversibleWrite
        override val requiredCapability: TargetCapability get() = TargetCapability.SemanticActions
    }

    data class SetField(val elementId: String, val field: String, val value: String?) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.ReversibleWrite
        override val requiredCapability: TargetCapability get() = TargetCapability.FieldEditing
    }

    data class ApplyVariant(val elementId: String, val variantName: String) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.ReversibleWrite
        override val requiredCapability: TargetCapability get() = TargetCapability.FieldEditing
    }

    data class SetViewport(val viewport: ViewportMetrics) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.Perturbing
        override val requiredCapability: TargetCapability get() = TargetCapability.ViewportControl
    }

    data class VerifyContracts(val standard: TargetSizeStandard? = null) : TargetOperation {
        override val safety: OperationSafety get() = OperationSafety.Read
        override val requiredCapability: TargetCapability get() = TargetCapability.ContractVerification
    }
}

enum class OperationRejectionCode {
    ElementNotFound,
    UnknownContract,
    UnknownField,
    InvalidFieldValue,
    UnknownVariant,
    ActionNotAllowed,
    DisabledElement,
    StaleRevision,
    BudgetExceeded,
}

sealed interface OperationOutcome {
    data class SnapshotResult(val snapshot: InspectionSnapshot) : OperationOutcome

    data class HitResult(val node: ElementNode?) : OperationOutcome

    data class AnchorResult(val anchor: SourceAnchor?) : OperationOutcome

    data class Applied(val revision: Long, val delta: ElementTreeDelta) : OperationOutcome

    data class Verified(val report: VerificationReport) : OperationOutcome

    data class Unsupported(
        val targetKind: SurfaceTargetKind,
        val required: TargetCapability,
        val reason: String,
    ) : OperationOutcome

    data class Rejected(
        val code: OperationRejectionCode,
        val detail: String,
    ) : OperationOutcome
}

fun validateFieldValue(schema: FieldSchema, value: String?): String? {
    if (value == null) return null
    val trimmed = value.trim()
    return when (schema.type) {
        FieldType.Flag -> validateFlag(schema.name, trimmed)
        FieldType.Count -> validateCount(schema.name, trimmed)
        FieldType.Fraction -> validateFraction(schema.name, trimmed)
        FieldType.Number -> validateNumber(schema.name, trimmed)
        FieldType.Choice -> validateChoice(schema, value)
        FieldType.Text,
        FieldType.Role,
        FieldType.Ink,
        FieldType.Size,
        FieldType.Color,
        FieldType.Style,
        FieldType.Shape,
        FieldType.Picture,
        -> null
    }
}

fun validateTargetOperation(
    operation: TargetOperation,
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
): OperationOutcome.Rejected? = when (operation) {
    is TargetOperation.Inspect,
    is TargetOperation.HitTest,
    is TargetOperation.SetViewport,
    is TargetOperation.VerifyContracts,
    -> null
    is TargetOperation.ResolveAnchor -> validateElementExists(snapshot, operation.elementId)
    is TargetOperation.Activate -> validateActivate(operation, snapshot, contracts)
    is TargetOperation.SetText -> validateSetText(operation, snapshot, contracts)
    is TargetOperation.SetField -> validateSetField(operation, snapshot, contracts)
    is TargetOperation.ApplyVariant -> validateApplyVariant(operation, snapshot, contracts)
}

private fun validateElementExists(
    snapshot: InspectionSnapshot,
    elementId: String,
): OperationOutcome.Rejected? = if (snapshot.node(elementId) == null) {
    OperationOutcome.Rejected(OperationRejectionCode.ElementNotFound, "No element '$elementId' in snapshot")
} else {
    null
}

private fun validateActivate(
    operation: TargetOperation.Activate,
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
): OperationOutcome.Rejected? {
    val node = snapshot.node(operation.elementId)
        ?: return missingElement(operation.elementId)
    if (!node.semantics.enabled) {
        return OperationOutcome.Rejected(
            OperationRejectionCode.DisabledElement,
            "Element '${operation.elementId}' is disabled",
        )
    }
    val allowed = node.semantics.actions + contracts[node.kind]?.semantics?.actions.orEmpty()
    if (allowed.isNotEmpty() && operation.action !in allowed && "click" !in allowed) {
        return OperationOutcome.Rejected(
            OperationRejectionCode.ActionNotAllowed,
            "Action '${operation.action}' is not declared on '${node.kind}' ($allowed)",
        )
    }
    return null
}

private fun validateSetText(
    operation: TargetOperation.SetText,
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
): OperationOutcome.Rejected? {
    val node = snapshot.node(operation.elementId)
        ?: return missingElement(operation.elementId)
    if (!node.semantics.enabled) {
        return OperationOutcome.Rejected(
            OperationRejectionCode.DisabledElement,
            "Element '${operation.elementId}' is disabled",
        )
    }
    val actions = node.semantics.actions + contracts[node.kind]?.semantics?.actions.orEmpty()
    if ("setText" !in actions && "text" !in node.fields && "value" !in node.fields) {
        return OperationOutcome.Rejected(
            OperationRejectionCode.ActionNotAllowed,
            "Element '${node.kind}' does not accept text input",
        )
    }
    return null
}

private fun validateSetField(
    operation: TargetOperation.SetField,
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
): OperationOutcome.Rejected? {
    val node = snapshot.node(operation.elementId)
        ?: return missingElement(operation.elementId)
    val contract = contracts[node.kind]
        ?: return OperationOutcome.Rejected(
            OperationRejectionCode.UnknownContract,
            "No ComponentContract registered for kind '${node.kind}'",
        )
    val schema = contract.field(operation.field)
        ?: return OperationOutcome.Rejected(
            OperationRejectionCode.UnknownField,
            "Contract '${contract.id}' declares no field '${operation.field}'",
        )
    val error = validateFieldValue(schema, operation.value)
    return error?.let { OperationOutcome.Rejected(OperationRejectionCode.InvalidFieldValue, it) }
}

private fun validateApplyVariant(
    operation: TargetOperation.ApplyVariant,
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
): OperationOutcome.Rejected? {
    val node = snapshot.node(operation.elementId)
        ?: return missingElement(operation.elementId)
    val contract = contracts[node.kind]
        ?: return OperationOutcome.Rejected(
            OperationRejectionCode.UnknownContract,
            "No ComponentContract registered for kind '${node.kind}'",
        )
    val variant = contract.variants.firstOrNull { it.name == operation.variantName }
        ?: return OperationOutcome.Rejected(
            OperationRejectionCode.UnknownVariant,
            "Contract '${contract.id}' declares no variant '${operation.variantName}'",
        )
    for ((fieldName, fieldValue) in variant.values) {
        val schema = contract.field(fieldName)
            ?: return OperationOutcome.Rejected(
                OperationRejectionCode.UnknownField,
                "Variant '${variant.name}' references undeclared field '$fieldName'",
            )
        val error = validateFieldValue(schema, fieldValue)
        if (error != null) {
            return OperationOutcome.Rejected(OperationRejectionCode.InvalidFieldValue, error)
        }
    }
    return null
}

private fun missingElement(elementId: String): OperationOutcome.Rejected =
    OperationOutcome.Rejected(OperationRejectionCode.ElementNotFound, "No element '$elementId' in snapshot")

private fun validateFlag(name: String, trimmed: String): String? =
    if (trimmed.toBooleanStrictOrNull() == null) "Field '$name' expects 'true' or 'false', got '$trimmed'" else null

private fun validateCount(name: String, trimmed: String): String? =
    if (trimmed == "unbounded" || trimmed.toIntOrNull()?.let { it >= 0 } == true) {
        null
    } else {
        "Field '$name' expects non-negative count or 'unbounded', got '$trimmed'"
    }

private fun validateFraction(name: String, trimmed: String): String? {
    if (trimmed.isEmpty()) return null
    val parsed = trimmed.toFloatOrNull()
    return if (parsed != null && parsed.isFinite() && parsed in 0f..1f) {
        null
    } else {
        "Field '$name' expects fraction in 0..1, got '$trimmed'"
    }
}

private fun validateNumber(name: String, trimmed: String): String? {
    val parsed = trimmed.toFloatOrNull()
    return if (parsed != null && parsed.isFinite()) null else "Field '$name' expects finite number, got '$trimmed'"
}

private fun validateChoice(schema: FieldSchema, value: String): String? =
    if (schema.choices.isNotEmpty() && value !in schema.choices) {
        "Field '${schema.name}' value '$value' is not in ${schema.choices}"
    } else {
        null
    }
