package dev.shibasis.reaktor.surface.audit

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.target.AnchorResolution

enum class ContractAuditCode {
    DuplicateId,
    DuplicateKind,
    BlankIdentifier,
    InvalidVersion,
    DuplicateField,
    InvalidFieldDefault,
    DuplicateSlot,
    InvalidSlotCap,
    UnknownVariantField,
    InvalidVariantValue,
    MissingActionObligation,
    InteractiveWithoutName,
    MissingSourceAnchor,
}

data class ContractFinding(
    val contractId: String,
    val kind: String,
    val code: ContractAuditCode,
    val detail: String,
)

data class ContractInventoryReport(
    val totalContracts: Int,
    val interactiveContracts: Int,
    val findings: List<ContractFinding>,
) {
    val healthy: Boolean get() = findings.isEmpty()
}

enum class TargetSizeStandard(val minDp: Float) {
    Touch(48f),
    Pointer(24f),
}

data class TargetSizeFinding(
    val widthDp: Float,
    val heightDp: Float,
    val requiredDp: Float,
    val standard: TargetSizeStandard,
)

data class ContractReconciliationReport(
    val audit: ContractInventoryReport,
    val missingKinds: Set<String>,
    val extraKinds: Set<String>,
    val anchoredContracts: Int,
) {
    val reconciled: Boolean
        get() = audit.healthy && missingKinds.isEmpty() && extraKinds.isEmpty()
}

fun auditContractInventory(
    contracts: Iterable<ComponentContract>,
    requireSourceAnchors: Boolean = false,
): ContractInventoryReport {
    val list = contracts.toList()
    val findings = mutableListOf<ContractFinding>()
    val seenIds = hashSetOf<String>()
    val seenKinds = hashSetOf<String>()
    var interactiveCount = 0

    for (contract in list) {
        if (isInteractive(contract)) interactiveCount++
        auditIdentity(contract, seenIds, seenKinds, findings)
        auditFields(contract, findings)
        auditSlots(contract, findings)
        auditVariants(contract, findings)
        auditSemantics(contract, findings)
        if (requireSourceAnchors) auditAnchor(contract, findings)
    }
    return ContractInventoryReport(
        totalContracts = list.size,
        interactiveContracts = interactiveCount,
        findings = findings,
    )
}

fun reconcileContractInventory(
    contracts: Iterable<ComponentContract>,
    expectedKinds: Set<String> = emptySet(),
    requireSourceAnchors: Boolean = false,
): ContractReconciliationReport {
    val list = contracts.toList()
    val audit = auditContractInventory(list, requireSourceAnchors = requireSourceAnchors)
    val presentKinds = list.map(ComponentContract::kind).toSet()
    val missing = if (expectedKinds.isEmpty()) emptySet() else expectedKinds - presentKinds
    val extra = if (expectedKinds.isEmpty()) emptySet() else presentKinds - expectedKinds
    val anchored = list.count {
        val anchor = it.anchor
        anchor != null && anchor.resolution != AnchorResolution.Unresolved
    }
    return ContractReconciliationReport(
        audit = audit,
        missingKinds = missing,
        extraKinds = extra,
        anchoredContracts = anchored,
    )
}

fun auditRenderedTarget(
    widthDp: Float,
    heightDp: Float,
    standard: TargetSizeStandard = TargetSizeStandard.Touch,
): TargetSizeFinding? {
    if (widthDp >= standard.minDp && heightDp >= standard.minDp) return null
    return TargetSizeFinding(
        widthDp = widthDp,
        heightDp = heightDp,
        requiredDp = standard.minDp,
        standard = standard,
    )
}

fun rolesMatch(actualRole: String?, expectedRole: String?): Boolean {
    if (expectedRole.isNullOrBlank()) return true
    if (actualRole.isNullOrBlank()) return false
    return canonicalRole(actualRole) == canonicalRole(expectedRole)
}

private fun canonicalRole(raw: String): String {
    val normalized = raw.trim().lowercase().replace(Regex("[^a-z0-9]"), "")
    return RoleAliases[normalized] ?: normalized
}

private fun isInteractive(contract: ComponentContract): Boolean =
    contract.events.isNotEmpty() || contract.semantics.actions.isNotEmpty()

private fun auditIdentity(
    contract: ComponentContract,
    seenIds: MutableSet<String>,
    seenKinds: MutableSet<String>,
    findings: MutableList<ContractFinding>,
) {
    if (contract.id.isBlank() || contract.kind.isBlank()) {
        findings += ContractFinding(contract.id, contract.kind, ContractAuditCode.BlankIdentifier, "blank id or kind")
    }
    if (!seenIds.add(contract.id)) {
        findings += ContractFinding(contract.id, contract.kind, ContractAuditCode.DuplicateId, "duplicate id")
    }
    if (!seenKinds.add(contract.kind)) {
        findings += ContractFinding(contract.id, contract.kind, ContractAuditCode.DuplicateKind, "duplicate kind")
    }
    if (contract.version < 1 || contract.behavior < 1) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.InvalidVersion,
            "version (${contract.version}) and behavior (${contract.behavior}) must be >= 1",
        )
    }
}

private fun auditFields(contract: ComponentContract, findings: MutableList<ContractFinding>) {
    val seen = hashSetOf<String>()
    for (field in contract.fields) {
        if (!seen.add(field.name)) {
            findings += ContractFinding(
                contract.id,
                contract.kind,
                ContractAuditCode.DuplicateField,
                "duplicate field '${field.name}'",
            )
        }
        auditChoiceDefault(contract, field, findings)
    }
}

private fun auditChoiceDefault(
    contract: ComponentContract,
    field: FieldSchema,
    findings: MutableList<ContractFinding>,
) {
    if (field.type != FieldType.Choice) return
    val default = field.default ?: return
    if (field.choices.isNotEmpty() && default !in field.choices) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.InvalidFieldDefault,
            "field '${field.name}' default '$default' is not in choices ${field.choices}",
        )
    }
}

private fun auditSlots(contract: ComponentContract, findings: MutableList<ContractFinding>) {
    val seen = hashSetOf<String>()
    for (slot in contract.slots) {
        auditSlot(contract, slot, seen, findings)
    }
}

private fun auditSlot(
    contract: ComponentContract,
    slot: SlotSchema,
    seen: MutableSet<String>,
    findings: MutableList<ContractFinding>,
) {
    if (!seen.add(slot.name)) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.DuplicateSlot,
            "duplicate slot '${slot.name}'",
        )
    }
    if (slot.max <= 0) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.InvalidSlotCap,
            "slot '${slot.name}' max must be positive",
        )
    }
}

private fun auditVariants(contract: ComponentContract, findings: MutableList<ContractFinding>) {
    val fieldsByName = contract.fields.groupBy(FieldSchema::name)
    for (variant in contract.variants) {
        for ((fieldName, value) in variant.values) {
            val schemas = fieldsByName[fieldName].orEmpty()
            if (schemas.isEmpty()) {
                findings += ContractFinding(
                    contract.id,
                    contract.kind,
                    ContractAuditCode.UnknownVariantField,
                    "variant '${variant.name}' sets unknown field '$fieldName'",
                )
            } else {
                schemas.filter { it.type == FieldType.Choice && it.choices.isNotEmpty() && value !in it.choices }
                    .forEach { schema ->
                        findings += ContractFinding(
                            contract.id,
                            contract.kind,
                            ContractAuditCode.InvalidVariantValue,
                            "variant '${variant.name}' sets '$fieldName' to '$value' outside ${schema.choices}",
                        )
                    }
            }
        }
    }
}

private fun auditAnchor(contract: ComponentContract, findings: MutableList<ContractFinding>) {
    val anchor = contract.anchor
    if (anchor == null || anchor.resolution == AnchorResolution.Unresolved) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.MissingSourceAnchor,
            "contract '${contract.id}' does not declare a resolved SourceAnchor",
        )
    }
}

private fun auditSemantics(contract: ComponentContract, findings: MutableList<ContractFinding>) {
    val hasActionableEvent = contract.events.any { canonicalEventName(it) in ActionableEvents }
    if (hasActionableEvent && contract.semantics.actions.isEmpty()) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.MissingActionObligation,
            "events ${contract.events} declared without semantic action obligations",
        )
    }
    if (isInteractive(contract) && contract.semantics.name == AccessibleName.None) {
        findings += ContractFinding(
            contract.id,
            contract.kind,
            ContractAuditCode.InteractiveWithoutName,
            "interactive component declares AccessibleName.None",
        )
    }
}

private fun canonicalEventName(raw: String): String {
    val trimmed = raw.trim()
    val stripped = if (trimmed.length > 2 && trimmed.startsWith("on", ignoreCase = true) && trimmed[2].isUpperCase()) {
        trimmed.substring(2)
    } else {
        trimmed
    }
    return stripped.lowercase()
}

private val ActionableEvents = setOf(
    "click",
    "activate",
    "change",
    "checkedchange",
    "selectedchange",
    "selectionchange",
    "valuechange",
    "toggle",
    "select",
    "submit",
    "commit",
    "press",
    "confirm",
    "dismiss",
    "refresh",
    "dateselected",
)

private val RoleAliases = mapOf(
    "radio" to "radiobutton",
    "radiobutton" to "radiobutton",
    "select" to "dropdownlist",
    "combobox" to "dropdownlist",
    "dropdownlist" to "dropdownlist",
    "img" to "image",
    "image" to "image",
    "valuepicker" to "slider",
    "slider" to "slider",
    "textfield" to "textbox",
    "input" to "textbox",
    "textbox" to "textbox",
    "divider" to "separator",
    "separator" to "separator",
    "progress" to "progressbar",
    "progressbar" to "progressbar",
    "statictext" to "text",
    "text" to "text",
    "nav" to "navigation",
    "navigation" to "navigation",
    "list" to "listbox",
    "listbox" to "listbox",
    "option" to "listitem",
    "listitem" to "listitem",
    "grid" to "table",
    "table" to "table",
)
