package dev.shibasis.reaktor.surface.target

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.SurfaceTargetKind
import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import dev.shibasis.reaktor.surface.audit.auditContractInventory
import dev.shibasis.reaktor.surface.audit.auditRenderedTarget
import dev.shibasis.reaktor.surface.audit.rolesMatch
import dev.shibasis.reaktor.surface.defaultTargetSizeStandard
import kotlin.math.max
import kotlin.math.min

enum class VerificationSeverity {
    Info,
    Warning,
    Error,
}

enum class VerificationCode {
    UnknownContract,
    MissingAccessibleName,
    RoleMismatch,
    MissingSemanticAction,
    TargetTooSmall,
    ViewportOverflow,
    InteractiveOverlap,
    DuplicateElementId,
    UnresolvedSourceAnchor,
    InvalidFieldValue,
    ContractInventoryDefect,
}

data class VerificationIssue(
    val code: VerificationCode,
    val severity: VerificationSeverity,
    val elementId: String?,
    val kind: String?,
    val detail: String,
)

data class VerificationReport(
    val targetId: String,
    val targetKind: SurfaceTargetKind,
    val revision: Long,
    val inspectedElements: Int,
    val contractCoveragePercent: Int,
    val issues: List<VerificationIssue>,
) {
    val errorCount: Int get() = issues.count { it.severity == VerificationSeverity.Error }
    val warningCount: Int get() = issues.count { it.severity == VerificationSeverity.Warning }
    val healthy: Boolean get() = errorCount == 0
}

enum class ParityCategory {
    MissingInCandidate,
    ExtraInCandidate,
    KindMismatch,
    ContractMismatch,
    RoleMismatch,
    AnchorMismatch,
    HealthDivergence,
}

data class ParityMismatch(
    val elementId: String,
    val category: ParityCategory,
    val detail: String,
)

data class TargetParityReport(
    val baselineKind: SurfaceTargetKind,
    val candidateKind: SurfaceTargetKind,
    val matchedElements: Int,
    val mismatches: List<ParityMismatch>,
    val baselineReport: VerificationReport,
    val candidateReport: VerificationReport,
) {
    val consistent: Boolean
        get() = mismatches.isEmpty() && baselineReport.healthy && candidateReport.healthy
}

/**
 * Shared contract, accessibility, geometry, source-anchor, and field verification executed identically
 * over snapshots captured from Studio, Device, Self, and Web targets.
 */
fun verifyInspectionSnapshot(
    snapshot: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
    standard: TargetSizeStandard = defaultTargetSizeStandard(snapshot.targetKind),
    requireSourceAnchors: Boolean = false,
    overflowToleranceDp: Float = 2f,
): VerificationReport {
    val issues = ArrayList<VerificationIssue>()
    auditRegisteredInventory(contracts, issues)
    auditDuplicateElementIds(snapshot.nodes, issues)

    val children = snapshot.nodes.groupBy(ElementNode::parentId)
    var matchedContracts = 0

    for (node in snapshot.nodes) {
        val contract = contracts[node.kind]
        if (contract == null) {
            issues += VerificationIssue(
                code = VerificationCode.UnknownContract,
                severity = VerificationSeverity.Warning,
                elementId = node.stableElementId,
                kind = node.kind,
                detail = "No ComponentContract registered for kind '${node.kind}'",
            )
        } else {
            matchedContracts++
            verifyContractObligations(node, contract, children, standard, issues)
            verifyFieldSchemas(node, contract, issues)
        }
        verifyAnchorIfRequired(node, requireSourceAnchors, issues)
        verifyViewportOverflow(node, snapshot.viewport, overflowToleranceDp, issues)
    }

    verifyInteractiveOverlaps(snapshot.nodes, issues)

    val coverage = if (snapshot.nodes.isEmpty()) 100 else (matchedContracts * 100) / snapshot.nodes.size
    return VerificationReport(
        targetId = snapshot.targetId,
        targetKind = snapshot.targetKind,
        revision = snapshot.revision,
        inspectedElements = snapshot.nodes.size,
        contractCoveragePercent = coverage,
        issues = issues,
    )
}

fun compareTargetInspections(
    baseline: InspectionSnapshot,
    candidate: InspectionSnapshot,
    contracts: Map<String, ComponentContract>,
    authoredOnly: Boolean = baseline.hasExplicitElementIds() && candidate.hasExplicitElementIds(),
): TargetParityReport {
    val baselineReport = verifyInspectionSnapshot(baseline, contracts)
    val candidateReport = verifyInspectionSnapshot(candidate, contracts)
    val baseNodes = if (authoredOnly) baseline.authoredNodes() else baseline.nodes
    val candNodes = if (authoredOnly) candidate.authoredNodes() else candidate.nodes
    val baseByKey = baseNodes.associateBy(ElementNode::stableElementId)
    val candByKey = candNodes.associateBy(ElementNode::stableElementId)
    val mismatches = ArrayList<ParityMismatch>()
    var matched = 0

    for ((key, baseNode) in baseByKey) {
        val candNode = candByKey[key]
        if (candNode == null) {
            mismatches += ParityMismatch(
                elementId = key,
                category = ParityCategory.MissingInCandidate,
                detail = "Present in ${baseline.targetKind} (${baseNode.kind}) but missing in ${candidate.targetKind}",
            )
            continue
        }
        matched++
        compareElementPair(key, baseNode, candNode, mismatches)
    }

    for ((key, candNode) in candByKey) {
        if (key !in baseByKey) {
            mismatches += ParityMismatch(
                elementId = key,
                category = ParityCategory.ExtraInCandidate,
                detail = "Present in ${candidate.targetKind} (${candNode.kind}) but missing in ${baseline.targetKind}",
            )
        }
    }

    if (baselineReport.healthy != candidateReport.healthy) {
        mismatches += ParityMismatch(
            elementId = "*",
            category = ParityCategory.HealthDivergence,
            detail = "${baseline.targetKind} healthy=${baselineReport.healthy} vs " +
                "${candidate.targetKind} healthy=${candidateReport.healthy}",
        )
    }

    return TargetParityReport(
        baselineKind = baseline.targetKind,
        candidateKind = candidate.targetKind,
        matchedElements = matched,
        mismatches = mismatches,
        baselineReport = baselineReport,
        candidateReport = candidateReport,
    )
}

private fun InspectionSnapshot.hasExplicitElementIds(): Boolean =
    nodes.any { !it.provenance.elementId.isNullOrBlank() }

private fun InspectionSnapshot.authoredNodes(): List<ElementNode> =
    nodes.filter { !it.provenance.elementId.isNullOrBlank() }

private fun auditRegisteredInventory(
    contracts: Map<String, ComponentContract>,
    issues: MutableList<VerificationIssue>,
) {
    val audit = auditContractInventory(contracts.values)
    for (finding in audit.findings) {
        issues += VerificationIssue(
            code = VerificationCode.ContractInventoryDefect,
            severity = VerificationSeverity.Error,
            elementId = null,
            kind = finding.kind,
            detail = "${finding.code}: ${finding.detail}",
        )
    }
}

private fun auditDuplicateElementIds(
    nodes: List<ElementNode>,
    issues: MutableList<VerificationIssue>,
) {
    val seen = HashSet<String>()
    for (node in nodes) {
        val explicit = node.provenance.elementId?.takeIf(String::isNotBlank) ?: continue
        if (!seen.add(explicit)) {
            issues += VerificationIssue(
                code = VerificationCode.DuplicateElementId,
                severity = VerificationSeverity.Error,
                elementId = explicit,
                kind = node.kind,
                detail = "Duplicate ReaktorElementId '$explicit'",
            )
        }
    }
}

private fun verifyContractObligations(
    node: ElementNode,
    contract: ComponentContract,
    children: Map<String?, List<ElementNode>>,
    standard: TargetSizeStandard,
    issues: MutableList<VerificationIssue>,
) {
    val obligations = contract.semantics
    val named = hasAccessibleNameInSubtree(node, children, depth = 0)
    if (obligations.name == AccessibleName.Content && !named) {
        issues += VerificationIssue(
            code = VerificationCode.MissingAccessibleName,
            severity = VerificationSeverity.Error,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Contract '${contract.id}' requires an accessible name from content",
        )
    }
    if (obligations.name == AccessibleName.Label && !node.semantics.hasLabel && !named) {
        issues += VerificationIssue(
            code = VerificationCode.MissingAccessibleName,
            severity = VerificationSeverity.Error,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Contract '${contract.id}' requires an accessible label",
        )
    }
    if (!rolesMatch(node.semantics.role, obligations.role)) {
        issues += VerificationIssue(
            code = VerificationCode.RoleMismatch,
            severity = VerificationSeverity.Error,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Expected role '${obligations.role}', observed '${node.semantics.role}'",
        )
    }
    verifyInteractiveActionsAndTarget(node, contract, standard, issues)
}

private fun verifyInteractiveActionsAndTarget(
    node: ElementNode,
    contract: ComponentContract,
    standard: TargetSizeStandard,
    issues: MutableList<VerificationIssue>,
) {
    val requiredActions = contract.semantics.actions
    if (requiredActions.isNotEmpty() && node.semantics.actions.isEmpty()) {
        issues += VerificationIssue(
            code = VerificationCode.MissingSemanticAction,
            severity = VerificationSeverity.Error,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Expected semantic actions $requiredActions on '${node.kind}'",
        )
    }
    if ((requiredActions.isNotEmpty() || node.semantics.isInteractive) && !node.bounds.isEmpty) {
        val finding = auditRenderedTarget(node.bounds.width, node.bounds.height, standard)
        if (finding != null) {
            issues += VerificationIssue(
                code = VerificationCode.TargetTooSmall,
                severity = VerificationSeverity.Error,
                elementId = node.stableElementId,
                kind = node.kind,
                detail = "Interactive target ${finding.widthDp}x${finding.heightDp}dp " +
                    "below ${finding.standard.name} minimum ${finding.requiredDp}dp",
            )
        }
    }
}

private fun verifyFieldSchemas(
    node: ElementNode,
    contract: ComponentContract,
    issues: MutableList<VerificationIssue>,
) {
    for ((fieldName, fieldValue) in node.fields) {
        val schema = contract.field(fieldName) ?: continue
        val problem = validateFieldValue(schema, fieldValue)
        if (problem != null) {
            issues += VerificationIssue(
                code = VerificationCode.InvalidFieldValue,
                severity = VerificationSeverity.Error,
                elementId = node.stableElementId,
                kind = node.kind,
                detail = problem,
            )
        }
    }
}

private fun verifyAnchorIfRequired(
    node: ElementNode,
    requireSourceAnchors: Boolean,
    issues: MutableList<VerificationIssue>,
) {
    if (!requireSourceAnchors) return
    val anchor = node.provenance.anchor
    if (anchor == null || anchor.resolution == AnchorResolution.Unresolved) {
        issues += VerificationIssue(
            code = VerificationCode.UnresolvedSourceAnchor,
            severity = VerificationSeverity.Warning,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Element '${node.stableElementId}' is missing a resolved SourceAnchor",
        )
    }
}

private fun verifyViewportOverflow(
    node: ElementNode,
    viewport: ViewportMetrics,
    toleranceDp: Float,
    issues: MutableList<VerificationIssue>,
) {
    if (viewport.widthDp <= 0f || viewport.heightDp <= 0f || node.bounds.isEmpty) return
    if (node.bounds.bottom <= 0f || node.bounds.top >= viewport.heightDp) return
    val leftOverflow = -node.bounds.left
    val rightOverflow = node.bounds.right - viewport.widthDp
    val overflow = max(leftOverflow, rightOverflow)
    if (overflow > toleranceDp) {
        val edge = if (rightOverflow >= leftOverflow) "right" else "left"
        issues += VerificationIssue(
            code = VerificationCode.ViewportOverflow,
            severity = VerificationSeverity.Error,
            elementId = node.stableElementId,
            kind = node.kind,
            detail = "Overflows $edge viewport edge by ${overflow}dp",
        )
    }
}

private fun verifyInteractiveOverlaps(
    nodes: List<ElementNode>,
    issues: MutableList<VerificationIssue>,
) {
    val interactive = nodes.filter { it.semantics.isInteractive && !it.bounds.isEmpty }
    val parents = nodes.associate { it.id to it.parentId }
    for (i in interactive.indices) {
        for (j in i + 1 until interactive.size) {
            checkOverlapPair(interactive[i], interactive[j], parents, issues)
        }
    }
}

private fun checkOverlapPair(
    first: ElementNode,
    second: ElementNode,
    parents: Map<String, String?>,
    issues: MutableList<VerificationIssue>,
) {
    if (areRelated(first.id, second.id, parents)) return
    if (first.bounds.containsBounds(second.bounds) || second.bounds.containsBounds(first.bounds)) return
    val intersection = first.bounds.intersection(second.bounds) ?: return
    if (intersection.width < 4f || intersection.height < 4f) return
    val minArea = min(first.bounds.area, second.bounds.area).coerceAtLeast(1f)
    val ratio = intersection.area / minArea
    if (ratio >= 0.25f) {
        issues += VerificationIssue(
            code = VerificationCode.InteractiveOverlap,
            severity = VerificationSeverity.Error,
            elementId = first.stableElementId,
            kind = first.kind,
            detail = "Overlaps interactive sibling '${second.stableElementId}' (${(ratio * 100).toInt()}%)",
        )
    }
}

private fun compareElementPair(
    key: String,
    baseNode: ElementNode,
    candNode: ElementNode,
    mismatches: MutableList<ParityMismatch>,
) {
    if (baseNode.kind != candNode.kind) {
        mismatches += ParityMismatch(key, ParityCategory.KindMismatch, "${baseNode.kind} vs ${candNode.kind}")
    }
    if (baseNode.contractId != null && candNode.contractId != null && baseNode.contractId != candNode.contractId) {
        mismatches += ParityMismatch(
            key,
            ParityCategory.ContractMismatch,
            "${baseNode.contractId} vs ${candNode.contractId}",
        )
    }
    if (!rolesMatch(candNode.semantics.role, baseNode.semantics.role)) {
        mismatches += ParityMismatch(
            key,
            ParityCategory.RoleMismatch,
            "role '${baseNode.semantics.role}' vs '${candNode.semantics.role}'",
        )
    }
    val baseAnchor = baseNode.provenance.anchor
    val candAnchor = candNode.provenance.anchor
    if (baseAnchor != null && candAnchor != null && !baseAnchor.matchesLocation(candAnchor)) {
        mismatches += ParityMismatch(
            key,
            ParityCategory.AnchorMismatch,
            "anchor '${baseAnchor.canonicalId}' vs '${candAnchor.canonicalId}'",
        )
    }
}

private fun hasAccessibleNameInSubtree(
    node: ElementNode,
    children: Map<String?, List<ElementNode>>,
    depth: Int,
): Boolean = node.semantics.hasAccessibleName ||
    (depth < 6 && children[node.id].orEmpty().any { hasAccessibleNameInSubtree(it, children, depth + 1) })

private fun areRelated(firstId: String, secondId: String, parents: Map<String, String?>): Boolean =
    isAncestor(firstId, secondId, parents) || isAncestor(secondId, firstId, parents)

private fun isAncestor(candidate: String, start: String, parents: Map<String, String?>): Boolean {
    var cursor = parents[start]
    val seen = hashSetOf(start)
    while (cursor != null && seen.add(cursor)) {
        if (cursor == candidate) return true
        cursor = parents[cursor]
    }
    return false
}
